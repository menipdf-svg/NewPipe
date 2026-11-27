package org.schabi.newpipe.settings;

import android.os.Bundle;
import android.text.InputType;
import android.text.TextUtils;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.preference.EditTextPreference;
import androidx.preference.Preference;

import org.schabi.newpipe.R;
import org.schabi.newpipe.contentfilter.ContentFilter;
import org.schabi.newpipe.contentfilter.LogSharer;
import org.schabi.newpipe.util.external_communication.ShareUtils;

import io.reactivex.rxjava3.disposables.Disposable;

/**
 * Settings of the content filter, which blocks videos that show women.
 */
public class ContentFilterSettingsFragment extends BasePreferenceFragment {
    @Nullable
    private Disposable logSharing;

    @Override
    public void onCreatePreferences(final Bundle savedInstanceState, final String rootKey) {
        addPreferencesFromResourceRegistry();

        final EditTextPreference apiKeyPreference =
                requirePreference(R.string.content_filter_api_key_key);
        apiKeyPreference.setSummaryProvider(preference ->
                TextUtils.isEmpty(((EditTextPreference) preference).getText())
                        ? getString(R.string.content_filter_api_key_not_set)
                        : getString(R.string.content_filter_api_key_set));
        apiKeyPreference.setOnBindEditTextListener(editText -> {
            editText.setSingleLine(true);
            editText.setInputType(InputType.TYPE_CLASS_TEXT
                    | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        });
        apiKeyPreference.setOnPreferenceChangeListener((preference, newValue) -> {
            if (newValue instanceof String) {
                // keys are often pasted with spaces or line breaks around them
                final String trimmed = ((String) newValue).trim();
                if (!trimmed.equals(newValue)) {
                    apiKeyPreference.setText(trimmed);
                    return false;
                }
            }
            return true;
        });

        final Preference enabledPreference =
                requirePreference(R.string.content_filter_enabled_key);
        enabledPreference.setOnPreferenceChangeListener((preference, newValue) -> {
            if (Boolean.TRUE.equals(newValue)
                    && TextUtils.isEmpty(apiKeyPreference.getText())) {
                Toast.makeText(requireContext(), R.string.content_filter_enable_needs_key,
                        Toast.LENGTH_LONG).show();
            }
            return true;
        });

        requirePreference(R.string.content_filter_get_key_key)
                .setOnPreferenceClickListener(preference -> {
                    ShareUtils.openUrlInBrowser(requireContext(),
                            getString(R.string.content_filter_api_key_url));
                    return true;
                });

        requirePreference(R.string.content_filter_clear_cache_key)
                .setOnPreferenceClickListener(preference -> {
                    ContentFilter.clearCache(requireContext());
                    Toast.makeText(requireContext(), R.string.content_filter_cache_cleared,
                            Toast.LENGTH_SHORT).show();
                    return true;
                });

        requirePreference(R.string.content_filter_share_logs_key)
                .setOnPreferenceClickListener(preference -> {
                    disposeLogSharing();
                    logSharing = LogSharer.share(requireContext());
                    return true;
                });
    }

    @Override
    public void onDestroy() {
        disposeLogSharing();
        super.onDestroy();
    }

    private void disposeLogSharing() {
        if (logSharing != null) {
            logSharing.dispose();
            logSharing = null;
        }
    }
}
