package org.schabi.newpipe.contentfilter;

import android.util.Log;

import androidx.annotation.NonNull;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import okhttp3.Dns;
import okhttp3.OkHttpClient;
import okhttp3.Response;

/**
 * Uses the phone's normal DNS first. If that cannot find the host (some carriers' or routers'
 * DNS servers don't return an address for the Gemini API), asks Cloudflare's and then Google's
 * DNS-over-HTTPS service instead. Those are contacted by IP address, so they need no DNS.
 */
final class FallbackDns implements Dns {
    private static final String TAG = "FallbackDns";
    private static final int DNS_TYPE_A = 1;
    private static final String[] RESOLVERS = {
            "https://1.1.1.1/dns-query?type=A&name=",
            "https://8.8.8.8/resolve?type=A&name=",
    };

    @NonNull
    private final OkHttpClient resolverClient;

    FallbackDns(@NonNull final OkHttpClient baseClient) {
        this.resolverClient = baseClient.newBuilder()
                .dns(Dns.SYSTEM)
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .callTimeout(15, TimeUnit.SECONDS)
                .build();
    }

    @NonNull
    @Override
    public List<InetAddress> lookup(@NonNull final String hostname) throws UnknownHostException {
        try {
            return Dns.SYSTEM.lookup(hostname);
        } catch (final UnknownHostException systemError) {
            Log.w(TAG, "System DNS could not resolve " + hostname + ", trying DNS over HTTPS");
            for (final String resolver : RESOLVERS) {
                try {
                    final List<InetAddress> addresses = resolve(resolver, hostname);
                    if (!addresses.isEmpty()) {
                        Log.i(TAG, "Resolved " + hostname + " with " + resolver + ": "
                                + addresses);
                        return addresses;
                    }
                } catch (final IOException | JSONException e) {
                    Log.w(TAG, "DNS over HTTPS failed with " + resolver, e);
                }
            }
            throw systemError;
        }
    }

    @NonNull
    private List<InetAddress> resolve(@NonNull final String resolver,
                                      @NonNull final String hostname)
            throws IOException, JSONException {
        // fully qualified: inside a Dns implementation, "Request" means okhttp3.Dns.Request
        final okhttp3.Request request = new okhttp3.Request.Builder()
                .url(resolver + hostname)
                .header("Accept", "application/dns-json")
                .build();
        final String body;
        try (Response response = resolverClient.newCall(request).execute()) {
            if (!response.isSuccessful()) {
                throw new IOException("HTTP " + response.code());
            }
            body = response.body().string();
        }

        final List<InetAddress> addresses = new ArrayList<>();
        final JSONArray answers = new JSONObject(body).optJSONArray("Answer");
        if (answers == null) {
            return addresses;
        }
        for (int i = 0; i < answers.length(); i++) {
            final JSONObject answer = answers.getJSONObject(i);
            if (answer.optInt("type") == DNS_TYPE_A) {
                // the data is an IP address literal, so this does not do a DNS lookup
                addresses.add(InetAddress.getByName(answer.getString("data")));
            }
        }
        return addresses;
    }
}
