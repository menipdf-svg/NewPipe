package org.schabi.newpipe.contentfilter;

import android.content.Context;
import android.util.Base64;
import android.util.Log;

import androidx.annotation.NonNull;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.schabi.newpipe.R;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;

/**
 * Minimal client for the Gemini REST API that asks which of the given images show a woman.
 */
final class GeminiClient {
    private static final String TAG = "GeminiClient";

    /** Always points to Google's newest Flash-Lite model: fast and with the most free quota. */
    static final String DEFAULT_MODEL = "gemini-flash-lite-latest";
    /** Used when the preferred model is unavailable or out of free quota. */
    private static final String FALLBACK_MODEL = "gemini-flash-latest";

    private static final String ENDPOINT =
            "https://generativelanguage.googleapis.com/v1beta/models/";
    private static final MediaType JSON_TYPE = MediaType.get("application/json; charset=utf-8");
    private static final long SERVER_ERROR_RETRY_DELAY_MILLIS = 2000L;

    private static final int HTTP_BAD_REQUEST = 400;
    private static final int HTTP_UNAUTHORIZED = 401;
    private static final int HTTP_FORBIDDEN = 403;
    private static final int HTTP_NOT_FOUND = 404;
    private static final int HTTP_TOO_MANY_REQUESTS = 429;
    private static final int HTTP_SERVER_ERROR = 500;

    /**
     * What Gemini answered for one batch of images.
     */
    static final class Verdict {
        private final boolean unsafe;
        @NonNull
        private final List<Integer> hits;

        Verdict(final boolean unsafe, @NonNull final List<Integer> hits) {
            this.unsafe = unsafe;
            this.hits = hits;
        }

        /**
         * Whether Gemini refused to look at the images because of their content.
         *
         * @return {@code true} if the images were refused
         */
        boolean isUnsafe() {
            return unsafe;
        }

        /**
         * The numbers (starting at 1) of the images that show a woman.
         *
         * @return the image numbers, empty if no woman was found
         */
        @NonNull
        List<Integer> getHits() {
            return hits;
        }
    }

    /**
     * Thrown when a model cannot be used right now, so the next model should be tried.
     */
    private static class ModelUnavailableException extends IOException {
        ModelUnavailableException(final String message) {
            super(message);
        }
    }

    /**
     * Thrown when a model rejected the request (HTTP 400), e.g. because it does not support
     * the thinking level option, so the request should be sent again without it.
     */
    private static final class BadRequestException extends ModelUnavailableException {
        BadRequestException(final String message) {
            super(message);
        }
    }

    @NonNull
    private final Context context;
    @NonNull
    private final OkHttpClient client;
    @NonNull
    private final String apiKey;
    @NonNull
    private final List<String> models;

    GeminiClient(@NonNull final Context context,
                 @NonNull final OkHttpClient baseClient,
                 @NonNull final String apiKey,
                 @NonNull final String preferredModel) {
        this.context = context;
        this.apiKey = apiKey;
        this.client = baseClient.newBuilder()
                .dns(new FallbackDns(baseClient))
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(45, TimeUnit.SECONDS)
                .callTimeout(60, TimeUnit.SECONDS)
                .build();

        final Set<String> modelSet = new LinkedHashSet<>();
        if (!preferredModel.trim().isEmpty()) {
            modelSet.add(preferredModel.trim());
        }
        modelSet.add(DEFAULT_MODEL);
        modelSet.add(FALLBACK_MODEL);
        this.models = new ArrayList<>(modelSet);
    }

    /**
     * Asks Gemini which of the images show a woman or a girl.
     *
     * @param jpegs  the images, JPEG encoded
     * @param strict whether doubtful cases should count as a woman
     * @return the verdict
     * @throws IOException if no model could answer
     */
    @NonNull
    Verdict findWomen(@NonNull final List<byte[]> jpegs, final boolean strict)
            throws IOException {
        // minimal thinking makes the answer much faster; models that don't support the option
        // reject it, and then get the same request without it
        final String fastBody = buildRequest(jpegs, strict, true);
        final String plainBody = buildRequest(jpegs, strict, false);
        IOException lastError = null;
        for (final String model : models) {
            try {
                try {
                    return send(model, fastBody, jpegs.size());
                } catch (final BadRequestException e) {
                    Log.w(TAG, "Model " + model + " rejected thinking config, retrying without");
                    return send(model, plainBody, jpegs.size());
                }
            } catch (final ModelUnavailableException e) {
                Log.w(TAG, "Model " + model + " unavailable: " + e.getMessage());
                lastError = e;
            } catch (final UnknownHostException | ConnectException
                           | SocketTimeoutException e) {
                // no point in trying other models: the server itself cannot be reached
                throw new IOException(
                        context.getString(R.string.content_filter_error_network), e);
            }
        }
        throw lastError != null
                ? lastError
                : new IOException(context.getString(R.string.content_filter_error_generic));
    }

    @NonNull
    private Verdict send(@NonNull final String model,
                         @NonNull final String body,
                         final int imageCount) throws IOException {
        final Request request = new Request.Builder()
                .url(ENDPOINT + model + ":generateContent")
                .header("x-goog-api-key", apiKey)
                .post(RequestBody.create(body.getBytes(StandardCharsets.UTF_8), JSON_TYPE))
                .build();

        for (int attempt = 0; attempt < 2; attempt++) {
            final long startMillis = System.currentTimeMillis();
            final int code;
            final String text;
            try (Response response = client.newCall(request).execute()) {
                code = response.code();
                text = response.body().string();
            }
            Log.i(TAG, "Gemini " + model + " -> HTTP " + code + " in "
                    + (System.currentTimeMillis() - startMillis) + " ms");

            if (code >= 200 && code < 300) {
                return parse(text, imageCount);
            }
            Log.w(TAG, "Gemini " + model + " answered " + code + ": " + text);

            if (text.contains("API_KEY_INVALID") || text.contains("API key not valid")
                    || code == HTTP_UNAUTHORIZED || code == HTTP_FORBIDDEN) {
                throw new IOException(context.getString(R.string.content_filter_error_bad_key));
            }
            if (code == HTTP_BAD_REQUEST) {
                throw new BadRequestException(
                        context.getString(R.string.content_filter_error_model, model));
            }
            if (code == HTTP_NOT_FOUND) {
                throw new ModelUnavailableException(
                        context.getString(R.string.content_filter_error_model, model));
            }
            if (code == HTTP_TOO_MANY_REQUESTS) {
                throw new ModelUnavailableException(
                        context.getString(R.string.content_filter_error_quota));
            }
            if (code >= HTTP_SERVER_ERROR && attempt == 0) {
                sleep(SERVER_ERROR_RETRY_DELAY_MILLIS);
                continue;
            }
            throw new ModelUnavailableException(
                    context.getString(R.string.content_filter_error_server, code));
        }
        throw new ModelUnavailableException(
                context.getString(R.string.content_filter_error_generic));
    }

    private static void sleep(final long millis) throws IOException {
        try {
            Thread.sleep(millis);
        } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while waiting for Gemini");
        }
    }

    @NonNull
    private static String prompt(final int imageCount, final boolean strict) {
        return "You are a strict modesty content filter for a religious family. You will get "
                + imageCount + " numbered images; each one is a frame or the thumbnail of a "
                + "video. Decide for EACH image whether it shows a woman or a girl of any age: "
                + "fully or partly visible, in the foreground or in the background, real or "
                + "drawn or animated, including women shown on screens, posters or pictures "
                + "inside the image. Men and boys are fine. "
                + (strict
                    ? "If you are not sure whether a person is a woman, count it as a woman. "
                    : "Ignore figures that are too small or too blurry to be recognized. ")
                + "Reply only with JSON in exactly this form: "
                + "{\"women_images\": [numbers of the images that show a woman or a girl]}. "
                + "Use an empty list when no image shows a woman or a girl.";
    }

    @NonNull
    private String buildRequest(@NonNull final List<byte[]> jpegs, final boolean strict,
                                final boolean minimalThinking) throws IOException {
        try {
            final JSONArray parts = new JSONArray();
            parts.put(new JSONObject().put("text", prompt(jpegs.size(), strict)));
            for (int i = 0; i < jpegs.size(); i++) {
                parts.put(new JSONObject().put("text", "Image " + (i + 1) + ":"));
                parts.put(new JSONObject().put("inlineData", new JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", Base64.encodeToString(jpegs.get(i), Base64.NO_WRAP))));
            }
            final JSONObject content = new JSONObject()
                    .put("role", "user")
                    .put("parts", parts);
            final JSONObject config = new JSONObject()
                    .put("temperature", 0)
                    .put("responseMimeType", "application/json");
            if (minimalThinking) {
                config.put("thinkingConfig", new JSONObject().put("thinkingLevel", "minimal"));
            }
            return new JSONObject()
                    .put("contents", new JSONArray().put(content))
                    .put("generationConfig", config)
                    .toString();
        } catch (final JSONException e) {
            throw new IOException(context.getString(R.string.content_filter_error_generic), e);
        }
    }

    @NonNull
    private Verdict parse(@NonNull final String text, final int imageCount) throws IOException {
        try {
            final JSONObject root = new JSONObject(text);
            final JSONObject feedback = root.optJSONObject("promptFeedback");
            if (feedback != null && feedback.has("blockReason")) {
                return new Verdict(true, Collections.emptyList());
            }

            final JSONArray candidates = root.optJSONArray("candidates");
            if (candidates == null || candidates.length() == 0) {
                throw new IOException(
                        context.getString(R.string.content_filter_error_bad_answer));
            }
            final JSONObject candidate = candidates.getJSONObject(0);
            final String finishReason = candidate.optString("finishReason", "");
            if ("SAFETY".equals(finishReason) || "PROHIBITED_CONTENT".equals(finishReason)
                    || "IMAGE_SAFETY".equals(finishReason)) {
                return new Verdict(true, Collections.emptyList());
            }

            final StringBuilder answer = new StringBuilder();
            final JSONObject content = candidate.optJSONObject("content");
            final JSONArray parts = content == null ? null : content.optJSONArray("parts");
            if (parts != null) {
                for (int i = 0; i < parts.length(); i++) {
                    final JSONObject part = parts.getJSONObject(i);
                    if (!part.optBoolean("thought", false)) {
                        answer.append(part.optString("text", ""));
                    }
                }
            }

            final int start = answer.indexOf("{");
            final int end = answer.lastIndexOf("}");
            if (start < 0 || end <= start) {
                throw new IOException(
                        context.getString(R.string.content_filter_error_bad_answer));
            }
            final JSONObject json = new JSONObject(answer.substring(start, end + 1));
            final JSONArray women = json.optJSONArray("women_images");
            if (women == null) {
                throw new IOException(
                        context.getString(R.string.content_filter_error_bad_answer));
            }

            final List<Integer> hits = new ArrayList<>();
            for (int i = 0; i < women.length(); i++) {
                final int number = women.optInt(i, -1);
                if (number >= 1 && number <= imageCount) {
                    hits.add(number);
                }
            }
            if (hits.isEmpty() && women.length() > 0) {
                hits.add(1); // a woman was reported, but with an unexpected number
            }
            return new Verdict(false, hits);
        } catch (final JSONException e) {
            throw new IOException(context.getString(R.string.content_filter_error_bad_answer), e);
        }
    }
}
