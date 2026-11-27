package org.schabi.newpipe.contentfilter;

import android.content.ClipData;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.content.FileProvider;

import org.schabi.newpipe.BuildConfig;
import org.schabi.newpipe.R;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.Date;

import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers;
import io.reactivex.rxjava3.core.Single;
import io.reactivex.rxjava3.disposables.Disposable;
import io.reactivex.rxjava3.schedulers.Schedulers;

/**
 * Collects the app's own log (logcat) together with some device and filter information into a
 * text file and opens the Android share sheet for it. The Gemini API key is never included.
 */
public final class LogSharer {
    private static final String TAG = "LogSharer";
    private static final String MAX_LOG_LINES = "5000";
    private static final String FILE_NAME = "newpipe-logs.txt";
    private static final int MIN_KEY_LENGTH_TO_REDACT = 8;

    private LogSharer() {
    }

    /**
     * Collects the logs in the background and then shows the share sheet.
     *
     * @param context an activity context, used to show the share sheet
     * @return the running work, to be disposed when the screen is closed
     */
    @NonNull
    public static Disposable share(@NonNull final Context context) {
        final Context appContext = context.getApplicationContext();
        Toast.makeText(context, R.string.content_filter_logs_collecting, Toast.LENGTH_SHORT)
                .show();
        return Single.fromCallable(() -> writeLogFile(appContext))
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe(file -> startShare(context, file), error -> {
                    Log.e(TAG, "Could not collect logs", error);
                    Toast.makeText(context, context.getString(R.string.content_filter_logs_failed,
                            String.valueOf(error.getMessage())), Toast.LENGTH_LONG).show();
                });
    }

    @NonNull
    private static File writeLogFile(@NonNull final Context context) throws IOException {
        final String text = redact(context, header(context) + readLogcat());
        final File file = new File(context.getCacheDir(), FILE_NAME);
        try (Writer writer = new OutputStreamWriter(new FileOutputStream(file),
                StandardCharsets.UTF_8)) {
            writer.write(text);
        }
        return file;
    }

    @NonNull
    private static String header(@NonNull final Context context) {
        final SharedPreferences prefs = ContentFilter.prefs(context);
        final String apiKey = prefs.getString(
                context.getString(R.string.content_filter_api_key_key), "");
        return "NewPipe " + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ") "
                + BuildConfig.APPLICATION_ID + "\n"
                + "Android " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + "), "
                + Build.MANUFACTURER + " " + Build.MODEL + "\n"
                + "Content filter: enabled=" + ContentFilter.isEnabled(context)
                + ", model=" + prefs.getString(
                        context.getString(R.string.content_filter_model_key),
                        GeminiClient.DEFAULT_MODEL)
                + ", strict=" + prefs.getBoolean(
                        context.getString(R.string.content_filter_strict_key), false)
                + ", blockUnverifiable=" + prefs.getBoolean(
                        context.getString(R.string.content_filter_block_unverifiable_key), true)
                + ", apiKeySet=" + !apiKey.trim().isEmpty() + "\n"
                + "Time: " + new Date() + "\n\n";
    }

    @NonNull
    private static String readLogcat() throws IOException {
        // apps can always read their own log lines, no permission needed
        final Process process = new ProcessBuilder(
                "logcat", "-d", "-v", "threadtime", "-t", MAX_LOG_LINES)
                .redirectErrorStream(true)
                .start();
        final StringBuilder log = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line = reader.readLine();
            while (line != null) {
                log.append(line).append('\n');
                line = reader.readLine();
            }
        } finally {
            process.destroy();
        }
        return log.toString();
    }

    @NonNull
    private static String redact(@NonNull final Context context, @NonNull final String text) {
        final String apiKey = ContentFilter.prefs(context).getString(
                context.getString(R.string.content_filter_api_key_key), "").trim();
        if (apiKey.length() < MIN_KEY_LENGTH_TO_REDACT) {
            return text;
        }
        return text.replace(apiKey, "***API-KEY***");
    }

    private static void startShare(@NonNull final Context context, @NonNull final File file) {
        final Uri uri = FileProvider.getUriForFile(context,
                BuildConfig.APPLICATION_ID + ".provider", file);
        final Intent intent = new Intent(Intent.ACTION_SEND)
                .setType("text/plain")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .putExtra(Intent.EXTRA_SUBJECT, "NewPipe logs")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        intent.setClipData(ClipData.newRawUri(FILE_NAME, uri));
        context.startActivity(Intent.createChooser(intent,
                context.getString(R.string.content_filter_logs_share_title)));
    }
}
