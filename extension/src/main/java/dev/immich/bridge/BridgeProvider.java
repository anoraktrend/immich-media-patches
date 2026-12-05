package dev.immich.bridge;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Read-only bridge provider injected into the Immich app by the Morphe patch.
 *
 * Endpoints:
 *  - call("config")   -> server endpoint + live session key (read per call)
 *  - call("timeline", extras{count,offset}) -> page of the app's merged timeline
 *  - call("size", "r/<uuid>"|"l/<mediaId>") -> byte size of the original
 *  - openFile(content://app.impich.bridge/thumb/...) -> preview bytes
 *  - openFile(content://app.impich.bridge/original/...) -> original bytes
 *
 * The provider is guarded by a signature-level permission. The framework
 * enforces readPermission for openFile/query; call() is not gated by the
 * framework, so it re-checks explicitly.
 */
public final class BridgeProvider extends ContentProvider {

    static final String AUTHORITY = "app.impich.bridge";
    static final String PERMISSION = "app.impich.permission.BRIDGE";
    static final int PROTOCOL_VERSION = 1;

    private static final String TAG = "ImmichBridge";
    private static final String METHOD_CONFIG = "config";
    private static final String METHOD_TIMELINE = "timeline";
    private static final String METHOD_SIZE = "size";

    @Override
    public boolean onCreate() {
        return true;
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        requireBridgePermission();
        switch (method) {
            case METHOD_CONFIG:
                return config();
            case METHOD_TIMELINE:
                return timeline(extras);
            case METHOD_SIZE:
                return size(arg);
            default:
                throw new IllegalArgumentException("unknown bridge method: " + method);
        }
    }

    private Bundle config() {
        BridgeConfig config = BridgeConfig.get(getContext());
        Bundle result = new Bundle();
        result.putInt("protocol", PROTOCOL_VERSION);
        if (config == null) {
            result.putBoolean("configured", false);
            return result;
        }
        result.putBoolean("configured", true);
        result.putString("serverUrl", config.serverUrl);
        result.putString("sessionKey", config.sessionKey);
        Bundle headers = new Bundle();
        for (Map.Entry<String, String> header : config.customHeaders.entrySet()) {
            headers.putString(header.getKey(), header.getValue());
        }
        result.putBundle("customHeaders", headers);
        return result;
    }

    private Bundle timeline(Bundle extras) {
        int count = extras != null ? extras.getInt("count", 100) : 100;
        int offset = extras != null ? extras.getInt("offset", 0) : 0;
        count = Math.max(1, Math.min(1000, count));
        offset = Math.max(0, offset);

        Bundle result = new Bundle();
        result.putInt("protocol", PROTOCOL_VERSION);
        try {
            ArrayList<Bundle> rows = BridgeDatabase.timeline(getContext(), count, offset);
            if (rows == null) {
                result.putBoolean("available", false);
            } else {
                result.putBoolean("available", true);
                result.putParcelableArrayList("assets", rows);
            }
        } catch (Throwable t) {
            Log.w(TAG, "timeline failed", t);
            result.putBoolean("available", false);
        }
        return result;
    }

    private Bundle size(String key) {
        String[] parts = key != null ? key.split("/") : new String[0];
        long size = -1L;
        try {
            BridgeConfig config = BridgeConfig.get(getContext());
            if (config != null && parts.length >= 2) {
                if ("r".equals(parts[0])) {
                    size = BridgeMedia.remoteSize(config, parts[1]);
                } else if ("l".equals(parts[0])) {
                    try {
                        size = BridgeMedia.localSize(getContext(), Long.parseLong(parts[1]));
                    } catch (NumberFormatException ignored) {
                        size = -1L;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "size lookup failed for " + key, t);
            size = -1L;
        }
        Bundle result = new Bundle();
        result.putLong("size", size);
        return result;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        requireBridgePermission();
        if (mode != null && mode.contains("w")) {
            throw new SecurityException("bridge is read-only");
        }
        try {
            return openBridgeFile(uri);
        } catch (IOException e) {
            FileNotFoundException notFound = new FileNotFoundException(e.getMessage());
            notFound.initCause(e);
            throw notFound;
        }
    }

    private ParcelFileDescriptor openBridgeFile(Uri uri) throws IOException {
        List<String> segments = uri.getPathSegments();
        if (segments.size() != 3) {
            throw new IllegalArgumentException("bad bridge uri: " + uri);
        }
        BridgeConfig config = BridgeConfig.get(getContext());
        if (config == null) {
            throw new IOException("Immich is not signed in");
        }
        String kind = segments.get(0);
        String idKind = segments.get(1);
        String id = segments.get(2);
        if ("thumb".equals(kind)) {
            if ("r".equals(idKind)) {
                return BridgeMedia.openRemoteThumb(config, id);
            }
            if ("l".equals(idKind)) {
                return BridgeMedia.openLocalThumb(getContext(), Long.parseLong(id));
            }
        } else if ("original".equals(kind)) {
            if ("r".equals(idKind)) {
                return BridgeMedia.openRemoteOriginal(config, id);
            }
            if ("l".equals(idKind)) {
                return BridgeMedia.openLocalOriginal(getContext(), Long.parseLong(id));
            }
        }
        throw new IllegalArgumentException("bad bridge uri: " + uri);
    }

    private void requireBridgePermission() {
        if (getContext().checkCallingPermission(PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            throw new SecurityException("caller lacks " + PERMISSION);
        }
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        throw new UnsupportedOperationException("bridge has no query endpoints");
    }

    @Override
    public String getType(Uri uri) {
        return null;
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("bridge is read-only");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("bridge is read-only");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("bridge is read-only");
    }
}
