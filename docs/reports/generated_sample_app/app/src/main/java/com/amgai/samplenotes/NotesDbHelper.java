package com.amgai.samplenotes;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import java.util.ArrayList;
import java.util.List;

public class NotesDbHelper extends SQLiteOpenHelper {
    private static final String DB_NAME = "amgai_notes.db";
    private static final int DB_VERSION = 1;

    public NotesDbHelper(Context context) {
        super(context, DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE notes (id INTEGER PRIMARY KEY AUTOINCREMENT, body TEXT NOT NULL)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        db.execSQL("DROP TABLE IF EXISTS notes");
        onCreate(db);
    }

    public void addNote(String body) {
        ContentValues cv = new ContentValues();
        cv.put("body", body);
        getWritableDatabase().insert("notes", null, cv);
    }

    public List<String> getAllNotes() {
        List<String> list = new ArrayList<>();
        Cursor c = getReadableDatabase().rawQuery("SELECT body FROM notes ORDER BY id DESC", null);
        try {
            while (c.moveToNext()) list.add(c.getString(0));
        } finally {
            c.close();
        }
        return list;
    }
}
