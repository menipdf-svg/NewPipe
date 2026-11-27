package org.schabi.newpipe.contentfilter;

import androidx.annotation.NonNull;

/**
 * The outcome of checking a single video with the content filter.
 */
public final class FilterResult {

    /**
     * What the filter decided about a video.
     */
    public enum Status {
        /** The video was checked and no woman was found, so it may be watched. */
        ALLOWED,
        /** A woman was found (or the video cannot be checked), so it must not be watched. */
        BLOCKED,
        /** The check could not be completed (no network, bad API key, quota...). */
        ERROR
    }

    @NonNull
    private final Status status;
    @NonNull
    private final String message;

    private FilterResult(@NonNull final Status status, @NonNull final String message) {
        this.status = status;
        this.message = message;
    }

    @NonNull
    public static FilterResult allowed() {
        return new FilterResult(Status.ALLOWED, "");
    }

    @NonNull
    public static FilterResult blocked(@NonNull final String reason) {
        return new FilterResult(Status.BLOCKED, reason);
    }

    @NonNull
    public static FilterResult error(@NonNull final String reason) {
        return new FilterResult(Status.ERROR, reason);
    }

    @NonNull
    public Status getStatus() {
        return status;
    }

    @NonNull
    public String getMessage() {
        return message;
    }

    public boolean isAllowed() {
        return status == Status.ALLOWED;
    }
}
