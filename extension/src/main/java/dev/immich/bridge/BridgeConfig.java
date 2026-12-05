package dev.immich.bridge;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Reads the credentials the Immich app writes for its home-screen widget.
 *
 * home_widget stores them in the private "HomeWidgetPreferences" file; the same
 * values back the app's own widget requests, so they track login/logout without
 * any bridge state.
 */
final class BridgeConfig {

    final String serverUrl;
    final String sessionKey;
    final Map<String, String> customHeaders;

    private BridgeConfig(String serverUrl, String sessionKey, Map<String, String> customHeaders) {
        this.serverUrl = serverUrl;
        this.sessionKey = sessionKey;
        this.customHeaders = customHeaders;
    }

    static BridgeConfig get(Context context) {
        SharedPreferences prefs = context.getSharedPreferences("HomeWidgetPreferences", Context.MODE_PRIVATE);
        String url = prefs.getString("widget_server_url", "");
        String token = prefs.getString("widget_auth_token", "");
        if (url == null || url.trim().isEmpty() || token == null || token.trim().isEmpty()) {
            return null;
        }
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }

        Map<String, String> headers = new HashMap<>();
        String json = prefs.getString("widget_custom_headers", "");
        if (json != null && !json.trim().isEmpty()) {
            try {
                JSONObject object = new JSONObject(json);
                Iterator<String> keys = object.keys();
                while (keys.hasNext()) {
                    String key = keys.next();
                    headers.put(key, object.optString(key, ""));
                }
            } catch (Throwable ignored) {
                // A malformed header map must not take the bridge down.
            }
        }
        return new BridgeConfig(url, token, Collections.unmodifiableMap(headers));
    }
}
