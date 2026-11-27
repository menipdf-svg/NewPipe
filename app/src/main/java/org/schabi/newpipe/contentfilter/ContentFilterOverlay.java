package org.schabi.newpipe.contentfilter;

import android.content.Context;
import android.graphics.Color;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.schabi.newpipe.R;

/**
 * A full-size text shown on top of the video thumbnail while a video is being checked, or when
 * it was blocked.
 */
public final class ContentFilterOverlay {
    private static final int BACKGROUND_COLOR = 0xF2000000;
    private static final float TEXT_SIZE_SP = 17f;
    private static final int PADDING_DP = 24;

    @NonNull
    private final FrameLayout parent;
    @Nullable
    private TextView textView;

    public ContentFilterOverlay(@NonNull final FrameLayout parent) {
        this.parent = parent;
    }

    @NonNull
    private TextView getTextView() {
        if (textView == null) {
            final Context context = parent.getContext();
            final int padding = (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
                    PADDING_DP, context.getResources().getDisplayMetrics());
            final TextView view = new TextView(context);
            view.setBackgroundColor(BACKGROUND_COLOR);
            view.setTextColor(Color.WHITE);
            view.setTextSize(TypedValue.COMPLEX_UNIT_SP, TEXT_SIZE_SP);
            view.setGravity(Gravity.CENTER);
            view.setPadding(padding, padding, padding, padding);
            // let clicks go through to the thumbnail, which retries the check when needed
            view.setClickable(false);
            view.setFocusable(false);
            parent.addView(view, new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            textView = view;
        }
        return textView;
    }

    private void show(@NonNull final String text) {
        final TextView view = getTextView();
        view.setText(text);
        view.setVisibility(View.VISIBLE);
        view.bringToFront();
    }

    public void showChecking(@Nullable final FilterProgress progress) {
        final Context context = parent.getContext();
        if (progress == null || progress.getTotal() <= 0) {
            show(context.getString(R.string.content_filter_checking));
        } else {
            show(context.getString(R.string.content_filter_checking_progress,
                    progress.getChecked(), progress.getTotal()));
        }
    }

    public void showBlocked(@NonNull final String reason) {
        show(parent.getContext().getString(R.string.content_filter_blocked, reason));
    }

    public void showError(@NonNull final String reason) {
        show(parent.getContext().getString(R.string.content_filter_error, reason));
    }

    public void hide() {
        if (textView != null) {
            textView.setVisibility(View.GONE);
        }
    }
}
