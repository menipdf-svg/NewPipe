package org.schabi.newpipe.contentfilter;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.preference.PreferenceManager;

import org.schabi.newpipe.App;
import org.schabi.newpipe.R;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.player.mediasource.FailedMediaSource.ContentBlockedException;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import io.reactivex.rxjava3.core.Observable;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.schedulers.Schedulers;
import io.reactivex.rxjava3.subjects.BehaviorSubject;

/**
 * Content filter that checks every video before it may be played.
 * <p>
 * One frame per minute is taken from the video's storyboard (the small preview images YouTube
 * provides for the seekbar) together with the video thumbnail, and the frames are sent to Gemini,
 * which tells whether any of them shows a woman. A video is only allowed to play after it was
 * checked and nothing was found. Results are cached, so every video is checked only once.
 * </p>
 */
public final class ContentFilter {
    private static final String TAG = "ContentFilter";

    private static final String PREF_ALLOWED_IDS = "content_filter_allowed_ids";
    private static final String PREF_BLOCKED_IDS = "content_filter_blocked_ids";
    private static final int MAX_ALLOWED_CACHE_SIZE = 3000;
    private static final Object CACHE_LOCK = new Object();

    private static final Map<String, Single<FilterResult>> IN_FLIGHT = new ConcurrentHashMap<>();
    private static final Map<String, BehaviorSubject<FilterProgress>> PROGRESS =
            new ConcurrentHashMap<>();

    private ContentFilter() {
    }

    /*//////////////////////////////////////////////////////////////////////////
    // Settings
    //////////////////////////////////////////////////////////////////////////*/

    @NonNull
    static SharedPreferences prefs(@NonNull final Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context);
    }

    public static boolean isEnabled(@NonNull final Context context) {
        return prefs(context).getBoolean(
                context.getString(R.string.content_filter_enabled_key), false);
    }

    /*//////////////////////////////////////////////////////////////////////////
    // Cache
    //////////////////////////////////////////////////////////////////////////*/

    @NonNull
    private static String keyOf(@NonNull final StreamInfo info) {
        return info.getServiceId() + ":" + info.getId();
    }

    /**
     * Returns the cached verdict of a video, or {@code null} if it was never checked.
     *
     * @param context any context
     * @param info    the video
     * @return the cached result or {@code null}
     */
    @Nullable
    public static FilterResult getCachedResult(@NonNull final Context context,
                                               @NonNull final StreamInfo info) {
        final String key = keyOf(info);
        final SharedPreferences preferences = prefs(context);
        synchronized (CACHE_LOCK) {
            if (preferences.getStringSet(PREF_BLOCKED_IDS, Set.of()).contains(key)) {
                return FilterResult.blocked(
                        context.getString(R.string.content_filter_reason_blocked_before));
            }
            if (preferences.getStringSet(PREF_ALLOWED_IDS, Set.of()).contains(key)) {
                return FilterResult.allowed();
            }
        }
        return null;
    }

    /**
     * Whether the video may be shown and played right now without checking it first.
     *
     * @param context any context
     * @param info    the video
     * @return {@code true} if the filter is off or the video was already approved
     */
    public static boolean isAllowed(@NonNull final Context context,
                                    @NonNull final StreamInfo info) {
        if (!isEnabled(context)) {
            return true;
        }
        final FilterResult cached = getCachedResult(context, info);
        return cached != null && cached.isAllowed();
    }

    private static void store(@NonNull final Context context,
                              @NonNull final String key,
                              @NonNull final FilterResult result) {
        final String prefKey;
        if (result.getStatus() == FilterResult.Status.ALLOWED) {
            prefKey = PREF_ALLOWED_IDS;
        } else if (result.getStatus() == FilterResult.Status.BLOCKED) {
            prefKey = PREF_BLOCKED_IDS;
        } else {
            return; // errors are never cached, the video will be checked again next time
        }

        final SharedPreferences preferences = prefs(context);
        synchronized (CACHE_LOCK) {
            final Set<String> ids = new HashSet<>(preferences.getStringSet(prefKey, Set.of()));
            if (prefKey.equals(PREF_ALLOWED_IDS) && ids.size() >= MAX_ALLOWED_CACHE_SIZE) {
                ids.clear(); // keep the preferences small, approved videos get re-checked
            }
            ids.add(key);
            preferences.edit().putStringSet(prefKey, ids).apply();
        }
    }

    public static void clearCache(@NonNull final Context context) {
        synchronized (CACHE_LOCK) {
            prefs(context).edit()
                    .remove(PREF_ALLOWED_IDS)
                    .remove(PREF_BLOCKED_IDS)
                    .apply();
        }
        ImageFilter.clear(context);
    }

    /*//////////////////////////////////////////////////////////////////////////
    // Checking
    //////////////////////////////////////////////////////////////////////////*/

    /**
     * Checks a video. Concurrent calls for the same video share a single check, and finished
     * checks are cached. The returned {@link Single} never fails: problems are reported as a
     * {@link FilterResult} with status {@link FilterResult.Status#ERROR}.
     *
     * @param context any context
     * @param info    the video to check
     * @return the verdict
     */
    @NonNull
    public static Single<FilterResult> verify(@NonNull final Context context,
                                              @NonNull final StreamInfo info) {
        final Context appContext = context.getApplicationContext();
        if (!isEnabled(appContext)) {
            return Single.just(FilterResult.allowed());
        }
        final FilterResult cached = getCachedResult(appContext, info);
        if (cached != null) {
            return Single.just(cached);
        }

        final String key = keyOf(info);
        return IN_FLIGHT.computeIfAbsent(key, k -> Single
                .fromCallable(() -> runCheck(appContext, info, k))
                .subscribeOn(Schedulers.io())
                .doFinally(() -> IN_FLIGHT.remove(k))
                .cache());
    }

    /**
     * Progress of the check of a video. Subscribe before calling
     * {@link #verify(Context, StreamInfo)}; completes when the check ends.
     *
     * @param info the video
     * @return progress updates
     */
    @NonNull
    public static Observable<FilterProgress> observeProgress(@NonNull final StreamInfo info) {
        return progressSubject(keyOf(info)).hide();
    }

    @NonNull
    private static BehaviorSubject<FilterProgress> progressSubject(@NonNull final String key) {
        return PROGRESS.computeIfAbsent(key,
                k -> BehaviorSubject.createDefault(new FilterProgress(0, 0)));
    }

    @NonNull
    private static FilterResult runCheck(@NonNull final Context context,
                                         @NonNull final StreamInfo info,
                                         @NonNull final String key) {
        final BehaviorSubject<FilterProgress> progress = progressSubject(key);
        try {
            final FilterResult result =
                    new ContentFilterChecker(context, info, progress::onNext).check();
            store(context, key, result);
            Log.i(TAG, "Checked [" + info.getName() + "]: " + result.getStatus()
                    + " " + result.getMessage());
            return result;
        } catch (final Exception e) {
            Log.e(TAG, "Could not check [" + info.getUrl() + "]", e);
            final String message = e.getMessage() == null
                    ? context.getString(R.string.content_filter_error_generic)
                    : e.getMessage();
            return FilterResult.error(message);
        } finally {
            PROGRESS.remove(key);
            progress.onComplete();
        }
    }

    /*//////////////////////////////////////////////////////////////////////////
    // Player integration
    //////////////////////////////////////////////////////////////////////////*/

    /**
     * Used by the player before a media source is created: lets the video through only if the
     * filter approved it, otherwise fails with a {@link ContentBlockedException}.
     *
     * @param info the video that is about to be played
     * @return the same info, once it was approved
     */
    @NonNull
    public static Single<StreamInfo> gate(@NonNull final StreamInfo info) {
        final Context context = App.getInstance();
        if (!isEnabled(context)) {
            return Single.just(info);
        }
        return verify(context, info).flatMap(result -> {
            if (result.isAllowed()) {
                return Single.just(info);
            }
            final boolean retryable = result.getStatus() == FilterResult.Status.ERROR;
            return Single.<StreamInfo>error(
                    new ContentBlockedException(result.getMessage(), retryable));
        });
    }

    /**
     * Finds out whether the errors of a player item come from the content filter.
     *
     * @param errors the errors attached to a player item
     * @return the blocking reason, or {@code null} if the item was not blocked by the filter
     */
    @Nullable
    public static String getBlockedReason(@NonNull final List<Exception> errors) {
        for (final Exception error : errors) {
            if (error instanceof ContentBlockedException) {
                return error.getMessage();
            }
        }
        return null;
    }
}
