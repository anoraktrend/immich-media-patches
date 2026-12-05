package dev.immich.bridge;

import android.content.Context;
import android.database.Cursor;
import android.os.Bundle;
import android.util.Log;

import java.io.File;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import io.requery.android.database.DatabaseErrorHandler;
import io.requery.android.database.sqlite.SQLiteDatabase;

/**
 * Read-only view of the Immich app's own drift database.
 *
 * Immich creates its tables as SQLite STRICT tables (`WITHOUT ROWID, STRICT`).
 * Android 13's framework SQLite is 3.32, which predates STRICT (3.37), so the
 * platform engine cannot even parse the schema. The bridge therefore uses the
 * Requery engine carried by this patch (SQLite 3.49), the same engine the
 * previous fork build used successfully.
 *
 * The SQL below is the app's `mergedAsset` query (mobile/lib/data/db/main/query/
 * merged_asset.drift) with drift parameters replaced by bound ones.
 */
final class BridgeDatabase {

    private static final String TAG = "ImmichBridgeDb";
    private static final String DB_NAME = "immich.sqlite";
    private static String databasePath;

    /**
     * Never delete or quarantine the app's database. A false corruption report
     * must not cost the user their library; the failed read falls back instead.
     */
    private static final DatabaseErrorHandler ERROR_HANDLER = new DatabaseErrorHandler() {
        @Override
        public void onCorruption(SQLiteDatabase dbObj) {
            Log.e(TAG, "SQLite reported corruption: " + dbObj.getPath());
        }
    };

    // Output columns: 0 remote_id, 1 local_id, 2 name, 3 type, 4 created_at,
    // 5 updated_at, 6 width, 7 height, 8 duration_ms, 9 is_favorite, 10 thumb_hash,
    // 11 checksum, 12 owner_id, 13 live_photo_video_id, 14 orientation,
    // 15 playback_style, 16 group_date (order key only).
    private static final String MERGED_ASSET_SQL =
            "SELECT\n" +
            "  rae.id as remote_id,\n" +
            "  (SELECT lae.id FROM local_asset_entity lae WHERE lae.checksum = rae.checksum LIMIT 1) as local_id,\n" +
            "  rae.name, rae.\"type\", rae.created_at, rae.updated_at, rae.width, rae.height,\n" +
            "  rae.duration_ms, rae.is_favorite, rae.thumb_hash, rae.checksum, rae.owner_id,\n" +
            "  rae.live_photo_video_id, 0 as orientation, 0 as playback_style, rae.group_date\n" +
            "FROM remote_asset_entity rae\n" +
            "LEFT JOIN stack_entity se ON rae.stack_id = se.id\n" +
            "WHERE rae.deleted_at IS NULL\n" +
            "  AND rae.visibility = 0\n" +
            "  AND rae.owner_id IN (%s)\n" +
            "  AND rae.group_date IS NOT NULL\n" +
            "  AND (rae.stack_id IS NULL OR rae.id = se.primary_asset_id)\n" +
            "UNION ALL\n" +
            "SELECT\n" +
            "  NULL as remote_id, lae.id as local_id, lae.name, lae.\"type\", lae.created_at,\n" +
            "  lae.updated_at, lae.width, lae.height, lae.duration_ms, lae.is_favorite,\n" +
            "  NULL as thumb_hash, lae.checksum, NULL as owner_id, NULL as live_photo_video_id,\n" +
            "  lae.orientation, lae.playback_style, lae.group_date\n" +
            "FROM local_asset_entity lae\n" +
            "WHERE NOT EXISTS (\n" +
            "  SELECT 1 FROM remote_asset_entity rae WHERE rae.checksum = lae.checksum AND rae.owner_id IN (%s)\n" +
            ")\n" +
            "AND EXISTS (\n" +
            "  SELECT 1 FROM local_album_asset_entity laa\n" +
            "  INNER JOIN local_album_entity la on laa.album_id = la.id\n" +
            "  WHERE laa.asset_id = lae.id AND la.backup_selection = 0\n" +
            ")\n" +
            "AND NOT EXISTS (\n" +
            "  SELECT 1 FROM local_album_asset_entity laa\n" +
            "  INNER JOIN local_album_entity la on laa.album_id = la.id\n" +
            "  WHERE laa.asset_id = lae.id AND la.backup_selection = 2\n" +
            ")\n" +
            "AND lae.group_date IS NOT NULL\n" +
            "ORDER BY group_date DESC, created_at DESC\n" +
            "LIMIT ? OFFSET ?";

    private BridgeDatabase() {
    }

    /** Returns the timeline page, or null when the database is unavailable. */
    static ArrayList<Bundle> timeline(Context context, int count, int offset) {
        SQLiteDatabase db = open(context);
        if (db == null) {
            return null;
        }
        Cursor cursor = null;
        try {
            List<String> userIds = timelineUserIds(db);
            if (userIds == null) {
                return null;
            }
            ArrayList<Bundle> rows = new ArrayList<>();
            if (userIds.isEmpty()) {
                return rows;
            }

            StringBuilder placeholders = new StringBuilder();
            for (int i = 0; i < userIds.size(); i++) {
                if (i > 0) {
                    placeholders.append(',');
                }
                placeholders.append('?');
            }
            String sql = String.format(MERGED_ASSET_SQL, placeholders, placeholders);

            String[] args = new String[userIds.size() * 2 + 2];
            int arg = 0;
            for (String id : userIds) {
                args[arg++] = id;
            }
            for (String id : userIds) {
                args[arg++] = id;
            }
            args[arg++] = Integer.toString(count);
            args[arg] = Integer.toString(offset);

            cursor = db.rawQuery(sql, args);
            while (cursor.moveToNext()) {
                rows.add(readAsset(cursor));
            }
            return rows;
        } catch (Throwable t) {
            Log.w(TAG, "timeline query failed", t);
            return null;
        } finally {
            if (cursor != null) {
                cursor.close();
            }
            db.close();
        }
    }

    private static SQLiteDatabase open(Context context) {
        try {
            File file = findDatabase(context);
            if (file == null) {
                Log.w(TAG, "database not found under " + context.getApplicationInfo().dataDir);
                return null;
            }
            SQLiteDatabase db;
            try {
                // Read-only first: the app keeps the database in WAL mode, where a
                // read-only open can fail when the -shm file is missing. The fallback
                // opens read/write and pins the connection to read-only.
                db = SQLiteDatabase.openDatabase(
                        file.getAbsolutePath(), null, SQLiteDatabase.OPEN_READONLY, ERROR_HANDLER);
            } catch (Throwable t) {
                db = SQLiteDatabase.openDatabase(
                        file.getAbsolutePath(), null, SQLiteDatabase.OPEN_READWRITE, ERROR_HANDLER);
                db.execSQL("PRAGMA query_only = ON");
            }
            try {
                db.rawQuery("PRAGMA busy_timeout = 2000", null).close();
            } catch (Throwable ignored) {
                // best effort; reads still work with the default timeout
            }
            return db;
        } catch (Throwable t) {
            Log.w(TAG, "database unavailable", t);
            return null;
        }
    }

    /**
     * Finds the app's drift database. Upstream has kept it in `app_flutter/` for years,
     * but the path is owned by path_provider and can move; check the known locations and
     * then fall back to a bounded search of the app's private directory.
     */
    private static File findDatabase(Context context) {
        if (databasePath != null) {
            File cached = new File(databasePath);
            if (cached.isFile()) {
                return cached;
            }
            databasePath = null;
        }
        File dataDir = new File(context.getApplicationInfo().dataDir);
        File[] candidates = {
                new File(dataDir, "app_flutter/" + DB_NAME),
                new File(dataDir, "files/" + DB_NAME),
                context.getDatabasePath(DB_NAME),
                new File(dataDir, DB_NAME),
                new File(context.getNoBackupFilesDir(), DB_NAME),
        };
        for (File candidate : candidates) {
            if (candidate.isFile()) {
                databasePath = candidate.getAbsolutePath();
                Log.i(TAG, "database: " + databasePath);
                return candidate;
            }
        }
        File found = search(dataDir, 0);
        if (found != null) {
            databasePath = found.getAbsolutePath();
            Log.i(TAG, "database (search): " + databasePath);
        } else {
            Log.w(TAG, "no " + DB_NAME + " under " + dataDir);
        }
        return found;
    }

    private static File search(File directory, int depth) {
        if (directory == null || depth > 4) {
            return null;
        }
        String name = directory.getName();
        if ("cache".equals(name) || "code_cache".equals(name) || "lib".equals(name)) {
            return null;
        }
        File[] children = directory.listFiles();
        if (children == null) {
            return null;
        }
        for (File child : children) {
            if (child.isFile() && DB_NAME.equals(child.getName())) {
                return child;
            }
        }
        for (File child : children) {
            if (child.isDirectory()) {
                File found = search(child, depth + 1);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private static List<String> timelineUserIds(SQLiteDatabase db) {
        try {
            ArrayList<String> ids = new ArrayList<>();
            Cursor cursor = db.rawQuery("SELECT id FROM auth_user_entity LIMIT 1", null);
            try {
                if (cursor.moveToFirst() && !cursor.isNull(0)) {
                    ids.add(cursor.getString(0));
                }
            } finally {
                cursor.close();
            }
            if (!ids.isEmpty()) {
                cursor = db.rawQuery(
                        "SELECT shared_by_id FROM partner_entity WHERE in_timeline = 1 AND shared_with_id = ?",
                        new String[]{ids.get(0)});
                try {
                    while (cursor.moveToNext()) {
                        if (!cursor.isNull(0)) {
                            ids.add(cursor.getString(0));
                        }
                    }
                } finally {
                    cursor.close();
                }
            }
            return ids;
        } catch (Throwable t) {
            Log.w(TAG, "user query failed", t);
            return null;
        }
    }

    private static Bundle readAsset(Cursor cursor) {
        String remoteId = cursor.getString(0);
        String localId = cursor.getString(1);
        Bundle asset = new Bundle();
        asset.putString("key", remoteId != null ? "r/" + remoteId : "l/" + localId);
        asset.putString("remoteId", remoteId);
        asset.putString("localId", localId);
        asset.putString("name", cursor.getString(2));
        asset.putInt("type", cursor.getInt(3));
        asset.putLong("createdAt", parseInstant(cursor.getString(4)));
        asset.putLong("updatedAt", parseInstant(cursor.getString(5)));
        asset.putInt("width", cursor.getInt(6));
        asset.putInt("height", cursor.getInt(7));
        asset.putInt("durationMs", cursor.getInt(8));
        asset.putBoolean("isFavorite", cursor.getInt(9) != 0);
        asset.putString("thumbHash", cursor.getString(10));
        asset.putString("checksum", cursor.getString(11));
        asset.putString("ownerId", cursor.getString(12));
        asset.putString("livePhotoVideoId", cursor.getString(13));
        asset.putInt("orientation", cursor.getInt(14));
        asset.putInt("playbackStyle", cursor.getInt(15));
        return asset;
    }

    private static long parseInstant(String value) {
        try {
            return value == null || value.isEmpty() ? 0L : Instant.parse(value).toEpochMilli();
        } catch (Exception ignored) {
            return 0L;
        }
    }
}
