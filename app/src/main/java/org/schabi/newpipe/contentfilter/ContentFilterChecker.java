package org.schabi.newpipe.contentfilter;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.schabi.newpipe.DownloaderImpl;
import org.schabi.newpipe.R;
import org.schabi.newpipe.extractor.Image;
import org.schabi.newpipe.extractor.stream.Frameset;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.util.Localization;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/**
 * Does the actual work of checking one video: picks one frame per minute from the storyboard,
 * downloads and crops the frames and asks Gemini about them in batches.
 */
final class ContentFilterChecker {
    private static final String TAG = "ContentFilterChecker";

    /** One frame per minute, as requested. */
    private static final long FRAME_INTERVAL_MILLIS = 60_000L;
    /** Videos shorter than this get {@link #SHORT_VIDEO_FRAMES} evenly spread frames. */
    private static final long SHORT_VIDEO_MILLIS = 180_000L;
    private static final int SHORT_VIDEO_FRAMES = 3;
    /** Very long videos are capped, the interval grows instead. */
    private static final int MAX_FRAMES = 240;
    /** Frames sent to Gemini in one request. */
    private static final int BATCH_SIZE = 20;
    private static final int MAX_IMAGE_EDGE = 640;
    private static final int JPEG_QUALITY = 85;

    interface ProgressListener {
        void onProgress(@NonNull FilterProgress progress);
    }

    /**
     * A frame that should be checked: either the thumbnail or a part of a storyboard sheet.
     */
    private static final class FrameRef {
        @NonNull
        private final String url;
        private final boolean storyboard;
        private final int left;
        private final int top;
        private final int width;
        private final int height;
        private final long timeMillis;

        private FrameRef(@NonNull final String url, final boolean storyboard, final int left,
                         final int top, final int width, final int height,
                         final long timeMillis) {
            this.url = url;
            this.storyboard = storyboard;
            this.left = left;
            this.top = top;
            this.width = width;
            this.height = height;
            this.timeMillis = timeMillis;
        }

        @NonNull
        String describe(@NonNull final Context ctx) {
            if (!storyboard) {
                return ctx.getString(R.string.content_filter_reason_found_thumbnail);
            }
            return ctx.getString(R.string.content_filter_reason_found_at,
                    Localization.getDurationString(timeMillis / 1000));
        }
    }

    @NonNull
    private final Context context;
    @NonNull
    private final StreamInfo info;
    @NonNull
    private final ProgressListener listener;
    @NonNull
    private final OkHttpClient client;

    @Nullable
    private String loadedSheetUrl;
    @Nullable
    private Bitmap loadedSheet;

    ContentFilterChecker(@NonNull final Context context,
                         @NonNull final StreamInfo info,
                         @NonNull final ProgressListener listener) {
        this.context = context;
        this.info = info;
        this.listener = listener;
        this.client = DownloaderImpl.getInstance().getClient();
    }

    @NonNull
    FilterResult check() throws IOException {
        final SharedPreferences prefs = ContentFilter.prefs(context);
        final String apiKey = prefs.getString(
                context.getString(R.string.content_filter_api_key_key), "").trim();
        if (apiKey.isEmpty()) {
            return FilterResult.error(context.getString(R.string.content_filter_error_no_key));
        }
        final String model = prefs.getString(
                context.getString(R.string.content_filter_model_key), GeminiClient.DEFAULT_MODEL);
        final boolean strict = prefs.getBoolean(
                context.getString(R.string.content_filter_strict_key), false);
        final boolean blockUnverifiable = prefs.getBoolean(
                context.getString(R.string.content_filter_block_unverifiable_key), true);

        final List<FrameRef> frames = planFrames();
        final boolean hasStoryboard = frames.stream().anyMatch(frame -> frame.storyboard);
        if (frames.isEmpty() || (!hasStoryboard && blockUnverifiable)) {
            return FilterResult.blocked(
                    context.getString(R.string.content_filter_reason_unverifiable));
        }

        Log.i(TAG, "Checking [" + info.getName() + "] " + info.getUrl() + ": duration="
                + info.getDuration() + "s, frames=" + frames.size() + ", storyboard="
                + hasStoryboard + ", model=" + model + ", strict=" + strict);
        final long startMillis = System.currentTimeMillis();
        final GeminiClient gemini = new GeminiClient(context, client, apiKey, model);
        int checked = 0;
        int loaded = 0;
        listener.onProgress(new FilterProgress(0, frames.size()));
        try {
            for (int start = 0; start < frames.size(); start += BATCH_SIZE) {
                final List<FrameRef> batch =
                        frames.subList(start, Math.min(start + BATCH_SIZE, frames.size()));
                final List<FrameRef> sentFrames = new ArrayList<>();
                final List<byte[]> images = new ArrayList<>();
                for (final FrameRef frame : batch) {
                    final byte[] jpeg = load(frame);
                    if (jpeg != null) {
                        sentFrames.add(frame);
                        images.add(jpeg);
                    }
                }

                Log.i(TAG, "Loaded " + images.size() + " of " + batch.size() + " frames after "
                        + (System.currentTimeMillis() - startMillis) + " ms");
                if (!images.isEmpty()) {
                    loaded += images.size();
                    final GeminiClient.Verdict verdict = gemini.findWomen(images, strict);
                    Log.i(TAG, "Gemini answered after " + (System.currentTimeMillis()
                            - startMillis) + " ms: unsafe=" + verdict.isUnsafe()
                            + ", women in images " + verdict.getHits());
                    if (verdict.isUnsafe()) {
                        return FilterResult.blocked(
                                context.getString(R.string.content_filter_reason_unsafe));
                    }
                    if (!verdict.getHits().isEmpty()) {
                        final int hit = verdict.getHits().get(0) - 1; // Gemini counts from 1
                        Log.i(TAG, "Hit index " + hit + " of " + sentFrames.size()
                                + " sent frames in this batch");
                        if (hit < 0 || hit >= sentFrames.size()) {
                            // Gemini's numbering is not trustworthy here, so do not guess
                            return FilterResult.blocked(context.getString(
                                    R.string.content_filter_reason_found_generic));
                        }
                        return FilterResult.blocked(sentFrames.get(hit).describe(context));
                    }
                }

                checked += batch.size();
                listener.onProgress(new FilterProgress(checked, frames.size()));
            }
        } finally {
            releaseSheet();
        }

        if (loaded == 0) {
            throw new IOException(context.getString(R.string.content_filter_error_download));
        }
        return FilterResult.allowed();
    }

    /*//////////////////////////////////////////////////////////////////////////
    // Choosing frames
    //////////////////////////////////////////////////////////////////////////*/

    @NonNull
    private List<FrameRef> planFrames() {
        final List<FrameRef> frames = new ArrayList<>();
        final String thumbnailUrl = bestThumbnailUrl(info.getThumbnails());
        if (thumbnailUrl != null) {
            frames.add(new FrameRef(thumbnailUrl, false, 0, 0, 0, 0, 0));
        }

        final Frameset frameset = bestFrameset(info.getPreviewFrames());
        if (frameset == null) {
            return frames;
        }
        final int columns = frameset.getFramesPerPageX();
        final int rows = frameset.getFramesPerPageY();
        final int total = frameset.getTotalCount();
        final List<String> sheets = frameset.getUrls();
        if (columns <= 0 || rows <= 0 || total <= 0 || sheets.isEmpty()) {
            return frames;
        }

        long perFrame = frameset.getDurationPerFrame();
        long durationMillis = info.getDuration() * 1000L;
        if (durationMillis <= 0 && perFrame > 0) {
            durationMillis = perFrame * total;
        }
        if (durationMillis <= 0) {
            return frames;
        }
        if (perFrame <= 0) {
            perFrame = Math.max(1L, durationMillis / total);
        }

        long interval = durationMillis >= SHORT_VIDEO_MILLIS
                ? FRAME_INTERVAL_MILLIS
                : Math.max(1000L, durationMillis / SHORT_VIDEO_FRAMES);
        if (durationMillis / interval > MAX_FRAMES) {
            interval = durationMillis / MAX_FRAMES;
        }

        final int framesPerSheet = columns * rows;
        int lastIndex = -1;
        // take the frame in the middle of every interval (the very first frame is often black)
        for (long time = interval / 2; time < durationMillis; time += interval) {
            final int index = (int) Math.min(time / perFrame, total - 1);
            if (index == lastIndex) {
                continue;
            }
            lastIndex = index;

            final int sheet = index / framesPerSheet;
            if (sheet >= sheets.size()) {
                break;
            }
            final int relative = index % framesPerSheet;
            final int left = (relative % columns) * frameset.getFrameWidth();
            final int top = (relative / columns) * frameset.getFrameHeight();
            frames.add(new FrameRef(sheets.get(sheet), true, left, top,
                    frameset.getFrameWidth(), frameset.getFrameHeight(), time));
        }
        return frames;
    }

    @Nullable
    private static String bestThumbnailUrl(@Nullable final List<Image> thumbnails) {
        if (thumbnails == null) {
            return null;
        }
        Image best = null;
        for (final Image image : thumbnails) {
            if (image.getUrl() == null || image.getUrl().isEmpty()) {
                continue;
            }
            if (best == null || image.getHeight() > best.getHeight()) {
                best = image;
            }
        }
        return best == null ? null : best.getUrl();
    }

    @Nullable
    private static Frameset bestFrameset(@Nullable final List<Frameset> framesets) {
        if (framesets == null) {
            return null;
        }
        Frameset best = null;
        for (final Frameset frameset : framesets) {
            if (frameset.getUrls() == null || frameset.getUrls().isEmpty()
                    || frameset.getTotalCount() <= 0) {
                continue;
            }
            if (best == null || frameset.getFrameWidth() * frameset.getFrameHeight()
                    > best.getFrameWidth() * best.getFrameHeight()) {
                best = frameset;
            }
        }
        return best;
    }

    /*//////////////////////////////////////////////////////////////////////////
    // Loading frames
    //////////////////////////////////////////////////////////////////////////*/

    @Nullable
    private byte[] load(@NonNull final FrameRef frame) {
        try {
            if (!frame.storyboard) {
                final Bitmap thumbnail = download(frame.url);
                try {
                    return toJpeg(thumbnail);
                } finally {
                    thumbnail.recycle();
                }
            }

            final Bitmap sheet = sheet(frame.url);
            if (frame.left >= sheet.getWidth() || frame.top >= sheet.getHeight()) {
                return null;
            }
            final int width = Math.min(frame.width, sheet.getWidth() - frame.left);
            final int height = Math.min(frame.height, sheet.getHeight() - frame.top);
            if (width <= 0 || height <= 0) {
                return null;
            }
            final Bitmap cropped = Bitmap.createBitmap(sheet, frame.left, frame.top,
                    width, height);
            try {
                return toJpeg(cropped);
            } finally {
                if (cropped != sheet) {
                    cropped.recycle();
                }
            }
        } catch (final IOException | RuntimeException e) {
            Log.w(TAG, "Could not load frame from " + frame.url, e);
            return null;
        }
    }

    @NonNull
    private Bitmap sheet(@NonNull final String url) throws IOException {
        if (loadedSheet != null && url.equals(loadedSheetUrl)) {
            return loadedSheet;
        }
        releaseSheet();
        loadedSheet = download(url);
        loadedSheetUrl = url;
        return loadedSheet;
    }

    private void releaseSheet() {
        if (loadedSheet != null) {
            loadedSheet.recycle();
        }
        loadedSheet = null;
        loadedSheetUrl = null;
    }

    @NonNull
    private Bitmap download(@NonNull final String url) throws IOException {
        final Request request = new Request.Builder()
                .url(url)
                .header("User-Agent", DownloaderImpl.USER_AGENT)
                .build();
        try (Response response = client.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("HTTP " + response.code() + " for " + url);
            }
            final byte[] bytes = response.body().bytes();
            final Bitmap bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (bitmap == null) {
                throw new IOException("Could not decode image " + url);
            }
            return bitmap;
        }
    }

    @NonNull
    private static byte[] toJpeg(@NonNull final Bitmap source) {
        Bitmap scaled = source;
        final int longestEdge = Math.max(source.getWidth(), source.getHeight());
        if (longestEdge > MAX_IMAGE_EDGE) {
            final float factor = (float) MAX_IMAGE_EDGE / longestEdge;
            scaled = Bitmap.createScaledBitmap(source,
                    Math.max(1, Math.round(source.getWidth() * factor)),
                    Math.max(1, Math.round(source.getHeight() * factor)), true);
        }
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out);
        if (scaled != source) {
            scaled.recycle();
        }
        return out.toByteArray();
    }
}
