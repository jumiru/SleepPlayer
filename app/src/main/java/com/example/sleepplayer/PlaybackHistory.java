package com.example.sleepplayer;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Dauerhafte Wiedergabe-Historie (SQLite, ohne Löschfrist).
 *
 * Gespeichert wird pro durchgehend gespieltem Stück ein "Segment" mit Start, Ende,
 * Titel und Grund des Endes. Alles Weitere (Nächte, Starts, Einschlafphase) leitet
 * {@link NightAnalyzer} beim Anzeigen daraus ab.
 *
 * start/end-Methoden nur vom Main-Thread aufrufen; die Datenbankzugriffe laufen
 * nacheinander auf einem eigenen Thread.
 */
public class PlaybackHistory {

    private static final String TAG = "PlaybackHistory";

    /** So oft wird das Ende eines laufenden Segments fortgeschrieben (Schutz bei Prozess-Tod). */
    private static final long TOUCH_INTERVAL_MS = 60_000L;

    /** Grund, warum ein Segment endete. Namen stehen in der Datenbank – nicht umbenennen. */
    public enum EndReason {
        /** Läuft noch. */
        OPEN,
        TRACK_END, TRACK_CHANGE, PAUSE, TIMER, STOP, OUTPUT_REMOVED, FOCUS_LOSS,
        MEDITATION, COMPLETED, ERROR,
        /** App/Service wurde beendet, ohne dass ein reguläres Ende gemeldet wurde. */
        ABORTED
    }

    public static class Segment {
        public final boolean meditation;
        public final long start;
        public final long end;
        public final String title;
        public final String artist;
        public final EndReason endReason;

        public Segment(boolean meditation, long start, long end,
                       String title, String artist, EndReason endReason) {
            this.meditation = meditation;
            this.start = start;
            this.end = end;
            this.title = title;
            this.artist = artist;
            this.endReason = endReason;
        }
    }

    public interface LoadCallback {
        void onLoaded(List<Segment> segments);
    }

    private static volatile PlaybackHistory instance;

    private final DbHelper dbHelper;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    // Nur auf dem Main-Thread verwendet
    private long openId = 0;
    private long openStart = 0;
    private boolean openIsMeditation = false;

    private final Runnable touchRunnable = new Runnable() {
        @Override
        public void run() {
            if (openId == 0) return;
            writeEnd(openId, openStart, EndReason.OPEN);
            mainHandler.postDelayed(this, TOUCH_INTERVAL_MS);
        }
    };

    public static PlaybackHistory getInstance(Context context) {
        if (instance == null) {
            synchronized (PlaybackHistory.class) {
                if (instance == null) {
                    instance = new PlaybackHistory(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private PlaybackHistory(Context context) {
        dbHelper = new DbHelper(context);
        // Offene Segmente stammen hier immer aus einem früheren, abgebrochenen Prozess.
        // Ihr letztes fortgeschriebenes Ende bleibt stehen.
        execute(() -> {
            ContentValues v = new ContentValues();
            v.put("end_reason", EndReason.ABORTED.name());
            dbHelper.getWritableDatabase().update("segments", v, "end_reason = ?",
                    new String[]{EndReason.OPEN.name()});
        });
    }

    public void startMusic(TrackSelector.TrackInfo track) {
        start(false, track != null ? track.title : null,
                track != null ? track.artist : null,
                track != null && track.uri != null ? track.uri.toString() : null);
    }

    public void startMeditation() {
        start(true, null, null, null);
    }

    /** Beendet das laufende Musik-Segment; ohne Wirkung, wenn keines läuft. */
    public void endMusic(EndReason reason) {
        if (openId != 0 && !openIsMeditation) end(reason);
    }

    /** Beendet das laufende Meditations-Segment; ohne Wirkung, wenn keines läuft. */
    public void endMeditation(EndReason reason) {
        if (openId != 0 && openIsMeditation) end(reason);
    }

    /** Lädt alle Segmente chronologisch; der Callback kommt auf dem Main-Thread. */
    public void load(LoadCallback callback) {
        execute(() -> {
            List<Segment> result = new ArrayList<>();
            try (Cursor c = dbHelper.getReadableDatabase().query("segments",
                    new String[]{"meditation", "start_ms", "end_ms", "title", "artist", "end_reason"},
                    null, null, null, null, "start_ms, id")) {
                while (c.moveToNext()) {
                    EndReason reason = parseReason(c.getString(5));
                    long start = c.getLong(1);
                    long end = reason == EndReason.OPEN
                            ? Math.max(start, System.currentTimeMillis()) : c.getLong(2);
                    result.add(new Segment(c.getInt(0) != 0, start, end,
                            c.getString(3), c.getString(4), reason));
                }
            }
            mainHandler.post(() -> callback.onLoaded(result));
        });
    }

    // ===== intern =====

    private void start(boolean meditation, String title, String artist, String uri) {
        if (openId != 0) end(EndReason.TRACK_CHANGE);
        long now = System.currentTimeMillis();
        openId = System.nanoTime() ^ (now << 20);
        if (openId == 0) openId = 1;
        openStart = now;
        openIsMeditation = meditation;

        ContentValues v = new ContentValues();
        v.put("id", openId);
        v.put("meditation", meditation ? 1 : 0);
        v.put("start_ms", now);
        v.put("end_ms", now);
        v.put("title", title);
        v.put("artist", artist);
        v.put("uri", uri);
        v.put("end_reason", EndReason.OPEN.name());
        execute(() -> dbHelper.getWritableDatabase().insertOrThrow("segments", null, v));
        mainHandler.postDelayed(touchRunnable, TOUCH_INTERVAL_MS);
    }

    private void end(EndReason reason) {
        mainHandler.removeCallbacks(touchRunnable);
        writeEnd(openId, openStart, reason);
        openId = 0;
    }

    private void writeEnd(long id, long start, EndReason reason) {
        ContentValues v = new ContentValues();
        // max(): die Systemuhr kann während der Wiedergabe zurückgestellt werden
        v.put("end_ms", Math.max(start, System.currentTimeMillis()));
        v.put("end_reason", reason.name());
        execute(() -> dbHelper.getWritableDatabase().update("segments", v, "id = ?",
                new String[]{String.valueOf(id)}));
    }

    /** Ein Datenbankfehler darf niemals die Wiedergabe abbrechen – nur protokollieren. */
    private void execute(Runnable action) {
        executor.execute(() -> {
            try {
                action.run();
            } catch (RuntimeException e) {
                Log.e(TAG, "Historie: Datenbankfehler", e);
            }
        });
    }

    private static EndReason parseReason(String name) {
        try {
            return EndReason.valueOf(name);
        } catch (IllegalArgumentException | NullPointerException e) {
            return EndReason.ABORTED;
        }
    }

    private static class DbHelper extends SQLiteOpenHelper {
        DbHelper(Context context) {
            super(context, "playback_history.db", null, 1);
        }

        @Override
        public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE segments ("
                    + "id INTEGER PRIMARY KEY, "
                    + "meditation INTEGER NOT NULL, "
                    + "start_ms INTEGER NOT NULL, "
                    + "end_ms INTEGER NOT NULL, "
                    + "title TEXT, artist TEXT, uri TEXT, "
                    + "end_reason TEXT NOT NULL)");
            db.execSQL("CREATE INDEX idx_segments_start ON segments(start_ms)");
        }

        @Override
        public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
            // Version 1 – bei Schema-Änderungen hier migrieren, niemals die Tabelle verwerfen.
        }
    }
}
