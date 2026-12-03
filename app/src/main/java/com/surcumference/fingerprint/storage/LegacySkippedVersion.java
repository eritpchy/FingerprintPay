package com.surcumference.fingerprint.storage;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import com.surcumference.fingerprint.util.StringUtils;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

public final class LegacySkippedVersion {
    private LegacySkippedVersion() {}

    public static String read(Context context) throws Exception {
        String document = readDocument(context);
        String version = document == null
                ? context.getSharedPreferences("main_prefs", Context.MODE_PRIVATE).getString("skip_version", "")
                : new JSONObject(document).getJSONObject("globals").optString("skip_xposed");
        return StringUtils.releaseVersion(version);
    }

    private static String readDocument(Context context) throws Exception {
        File databaseFile = context.getDatabasePath("unified_config.db");
        if (databaseFile.isFile()) {
            try (SQLiteDatabase database = SQLiteDatabase.openDatabase(databaseFile.getPath(), null,
                    SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS,
                    corrupt -> { throw new IllegalStateException("Legacy configuration database is corrupt"); });
                 Cursor cursor = database.rawQuery("SELECT document FROM configuration WHERE id = 1", null)) {
                if (cursor.moveToFirst()) return cursor.getString(0);
            }
        }
        File file = new File(context.getFilesDir(), "unified_config_v1.json");
        File backup = new File(file.getPath() + ".bak");
        File previous = backup.isFile() ? backup : file;
        if (previous.isFile()) {
            long length = previous.length();
            if (length > 65536) throw new IllegalStateException("Legacy configuration exceeds limit");
            try (DataInputStream input = new DataInputStream(new FileInputStream(previous))) {
                byte[] bytes = new byte[(int) length];
                input.readFully(bytes);
                return new String(bytes, StandardCharsets.UTF_8);
            }
        }
        return context.getSharedPreferences("unified_config_v1", Context.MODE_PRIVATE).getString("document", null);
    }
}
