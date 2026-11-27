package org.schabi.newpipe.contentfilter;

/**
 * How many of the sampled frames of a video were already checked.
 */
public final class FilterProgress {
    private final int checked;
    private final int total;

    public FilterProgress(final int checked, final int total) {
        this.checked = checked;
        this.total = total;
    }

    public int getChecked() {
        return checked;
    }

    public int getTotal() {
        return total;
    }
}
