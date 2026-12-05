package dev.immich.bridge;

import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Log;
import android.util.LruCache;
import android.util.Size;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.Map;

/**
 * Serves media bytes to picker apps.
 *
 * Remote rows are fetched from the server with the app's live session key, the
 * same dialect the home-screen widget uses. Local rows come straight from
 * MediaStore; the app already holds the media permissions.
 */
final class BridgeMedia {

    private static final String TAG = "ImmichBridgeMedia";
    private static final LruCache<String, Long> SIZE_CACHE = new LruCache<>(256);

    private BridgeMedia() {
    }

    private interface Writer {
        void write(OutputStream out) throws Exception;
    }

    @SuppressWarnings("deprecation")
    private static Uri mediaStoreUri(long localId) {
        return ContentUris.withAppendedId(
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        ? MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL)
                        : MediaStore.Files.getContentUri("external"),
                localId);
    }

    static ParcelFileDescriptor openLocalOriginal(Context context, long localId) throws IOException {
        ParcelFileDescriptor descriptor =
                context.getContentResolver().openFileDescriptor(mediaStoreUri(localId), "r");
        if (descriptor == null) {
            throw new IOException("cannot open local asset " + localId);
        }
        return descriptor;
    }

    static ParcelFileDescriptor openLocalThumb(Context context, long localId) throws IOException {
        final Bitmap bitmap;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                bitmap = context.getContentResolver()
                        .loadThumbnail(mediaStoreUri(localId), new Size(512, 512), null);
            } catch (Throwable t) {
                throw new IOException("cannot load thumbnail for " + localId, t);
            }
        } else {
            int type = mediaType(context, localId);
            if (type == MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO) {
                bitmap = MediaStore.Video.Thumbnails.getThumbnail(
                        context.getContentResolver(), localId,
                        MediaStore.Video.Thumbnails.MINI_KIND, null);
            } else {
                bitmap = MediaStore.Images.Thumbnails.getThumbnail(
                        context.getContentResolver(), localId,
                        MediaStore.Images.Thumbnails.MINI_KIND, null);
            }
            if (bitmap == null) {
                throw new IOException("no thumbnail for local asset " + localId);
            }
        }
        return pipe(new Writer() {
            @Override
            public void write(OutputStream out) throws Exception {
                bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out);
                bitmap.recycle();
            }
        });
    }

    static ParcelFileDescriptor openRemoteThumb(final BridgeConfig config, final String assetId) {
        String url = buildUrl(config, "/assets/" + assetId + "/thumbnail", "size", "thumbnail");
        return pipe(new Writer() {
            @Override
            public void write(OutputStream out) throws Exception {
                stream(config, url, out);
            }
        });
    }

    static ParcelFileDescriptor openRemoteOriginal(final BridgeConfig config, final String assetId) {
        String url = buildUrl(config, "/assets/" + assetId + "/original");
        return pipe(new Writer() {
            @Override
            public void write(OutputStream out) throws Exception {
                stream(config, url, out);
            }
        });
    }

    /** Content-Length of the remote original, cached per asset. */
    static long remoteSize(BridgeConfig config, String assetId) {
        Long cached = SIZE_CACHE.get(assetId);
        if (cached != null) {
            return cached;
        }
        String url = buildUrl(config, "/assets/" + assetId + "/original");
        HttpURLConnection connection = null;
        try {
            connection = open(config, url, "HEAD");
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code + " for HEAD " + url);
            }
            long length = -1L;
            String header = connection.getHeaderField("Content-Length");
            if (header != null) {
                try {
                    length = Long.parseLong(header);
                } catch (NumberFormatException ignored) {
                    // fall through with -1
                }
            }
            if (length >= 0) {
                SIZE_CACHE.put(assetId, length);
            }
            return length;
        } catch (Throwable t) {
            Log.w(TAG, "size lookup failed for " + assetId, t);
            return -1L;
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    static long localSize(Context context, long localId) {
        Cursor cursor = context.getContentResolver().query(
                mediaStoreUri(localId), new String[]{MediaStore.MediaColumns.SIZE}, null, null, null);
        if (cursor != null) {
            try {
                if (cursor.moveToFirst() && !cursor.isNull(0)) {
                    return cursor.getLong(0);
                }
            } finally {
                cursor.close();
            }
        }
        return -1L;
    }

    private static int mediaType(Context context, long localId) {
        Cursor cursor = context.getContentResolver().query(
                mediaStoreUri(localId),
                new String[]{MediaStore.Files.FileColumns.MEDIA_TYPE},
                null, null, null);
        if (cursor != null) {
            try {
                if (cursor.moveToFirst() && !cursor.isNull(0)) {
                    return cursor.getInt(0);
                }
            } finally {
                cursor.close();
            }
        }
        return MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE;
    }

    private static String buildUrl(BridgeConfig config, String path, String... params) {
        StringBuilder builder = new StringBuilder(config.serverUrl)
                .append(path)
                .append("?sessionKey=")
                .append(encode(config.sessionKey));
        for (int i = 0; i + 1 < params.length; i += 2) {
            builder.append('&')
                    .append(encode(params[i]))
                    .append('=')
                    .append(encode(params[i + 1]));
        }
        return builder.toString();
    }

    private static String encode(String value) {
        try {
            return URLEncoder.encode(value, "UTF-8");
        } catch (Exception ignored) {
            return value;
        }
    }

    private static HttpURLConnection open(BridgeConfig config, String url, String method)
            throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(60000);
        for (Map.Entry<String, String> header : config.customHeaders.entrySet()) {
            connection.setRequestProperty(header.getKey(), header.getValue());
        }
        return connection;
    }

    private static void stream(BridgeConfig config, String url, OutputStream out) throws Exception {
        HttpURLConnection connection = open(config, url, "GET");
        try {
            int code = connection.getResponseCode();
            if (code < 200 || code >= 300) {
                throw new IOException("HTTP " + code + " for " + url);
            }
            try (InputStream in = connection.getInputStream()) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) >= 0) {
                    out.write(buffer, 0, read);
                }
            }
        } finally {
            connection.disconnect();
        }
    }

    /** Streams into a pipe on a background thread; the consumer reads the other end. */
    private static ParcelFileDescriptor pipe(final Writer writer) {
        try {
            final ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            final ParcelFileDescriptor read = pipe[0];
            final ParcelFileDescriptor write = pipe[1];
            Thread thread = new Thread(new Runnable() {
                @Override
                public void run() {
                    try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(write)) {
                        writer.write(out);
                    } catch (Throwable t) {
                        Log.w(TAG, "stream failed", t);
                        try {
                            write.close();
                        } catch (Throwable ignored) {
                            // nothing else to do
                        }
                    }
                }
            }, "ImmichBridgeStream");
            thread.start();
            return read;
        } catch (IOException t) {
            throw new RuntimeException(t);
        }
    }
}
