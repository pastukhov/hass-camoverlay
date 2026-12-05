package com.local.camoverlay;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.SQLException;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

/** Android app-private persistence. One row contains both the state and the replay ledger. */
final class SuiteStorage extends SQLiteOpenHelper implements SuiteState.Persistence {
    private final String device;

    SuiteStorage(Context context, String device) {
        super(context.getApplicationContext(), "camoverlay-v2.db", null, 1);
        this.device = device;
    }

    @Override public void onCreate(SQLiteDatabase database) {
        database.execSQL("CREATE TABLE suite (device TEXT PRIMARY KEY NOT NULL, document TEXT NOT NULL)");
    }

    @Override public void onUpgrade(SQLiteDatabase database, int oldVersion, int newVersion) {
        throw new IllegalStateException("Unsupported CamOverlay state version");
    }

    @Override public String load() {
        try (Cursor cursor = getReadableDatabase().query("suite", new String[]{"document"},
                "device = ?", new String[]{device}, null, null, null)) {
            return cursor.moveToFirst() ? cursor.getString(0) : null;
        } catch (SQLException failure) {
            throw new IllegalStateException("Unable to open CamOverlay state", failure);
        }
    }

    @Override public boolean save(String document) {
        ContentValues row = new ContentValues();
        row.put("device", device);
        row.put("document", document);
        try {
            return getWritableDatabase().insertWithOnConflict("suite", null, row, SQLiteDatabase.CONFLICT_REPLACE) != -1;
        } catch (SQLException failure) {
            return false;
        }
    }
}
