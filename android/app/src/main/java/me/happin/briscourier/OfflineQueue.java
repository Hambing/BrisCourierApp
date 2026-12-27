package me.happin.briscourier;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;

/**
 * P5 弱网写操作可靠队列：H5 的幂等写请求（未送达上报 / 到站上报 / 心跳 / 轨迹）在网络异常或 5xx 时镜像入队，
 * 由后台服务用 WebView 会话 Cookie 重放；App 重启/进程回收后队列仍在 SQLite 中。
 */
public class OfflineQueue extends SQLiteOpenHelper {

    private static final String DB_NAME = "bris_offline.db";
    private static final int DB_VERSION = 1;
    private static final int MAX_ROWS = 300;
    private static volatile OfflineQueue instance;

    public static class Entry {
        public long id;
        public String origin;
        public String path;
        public String body;
        public int attempts;
    }

    public static OfflineQueue get(Context ctx) {
        if (instance == null) {
            synchronized (OfflineQueue.class) {
                if (instance == null) instance = new OfflineQueue(ctx.getApplicationContext());
            }
        }
        return instance;
    }

    private OfflineQueue(Context ctx) {
        super(ctx, DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS queue(" +
            "id INTEGER PRIMARY KEY AUTOINCREMENT," +
            "origin TEXT NOT NULL," +
            "path TEXT NOT NULL," +
            "body TEXT NOT NULL," +
            "created_at INTEGER NOT NULL," +
            "attempts INTEGER NOT NULL DEFAULT 0)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
    }

    public synchronized void enqueue(String origin, String path, String body) {
        if (origin == null || path == null || body == null) return;
        try {
            SQLiteDatabase db = getWritableDatabase();
            // 去重：同 origin + path + body 的请求只留一条
            Cursor c = db.rawQuery("SELECT id FROM queue WHERE origin=? AND path=? AND body=? LIMIT 1",
                new String[]{ origin, path, body });
            boolean exists = c != null && c.moveToFirst();
            if (c != null) c.close();
            if (exists) return;
            ContentValues v = new ContentValues();
            v.put("origin", origin);
            v.put("path", path);
            v.put("body", body);
            v.put("created_at", System.currentTimeMillis());
            db.insert("queue", null, v);
            db.execSQL("DELETE FROM queue WHERE id NOT IN (SELECT id FROM queue ORDER BY id DESC LIMIT " + MAX_ROWS + ")");
        } catch (Exception ignored) {
        }
    }

    public synchronized List<Entry> list(int limit) {
        List<Entry> out = new ArrayList<>();
        try {
            SQLiteDatabase db = getReadableDatabase();
            Cursor c = db.rawQuery("SELECT id, origin, path, body, attempts FROM queue ORDER BY id ASC LIMIT ?",
                new String[]{ String.valueOf(limit) });
            if (c != null) {
                while (c.moveToNext()) {
                    Entry e = new Entry();
                    e.id = c.getLong(0);
                    e.origin = c.getString(1);
                    e.path = c.getString(2);
                    e.body = c.getString(3);
                    e.attempts = c.getInt(4);
                    out.add(e);
                }
                c.close();
            }
        } catch (Exception ignored) {
        }
        return out;
    }

    public synchronized void remove(long id) {
        try {
            getWritableDatabase().delete("queue", "id=?", new String[]{ String.valueOf(id) });
        } catch (Exception ignored) {
        }
    }

    public synchronized void bumpAttempt(long id) {
        try {
            SQLiteDatabase db = getWritableDatabase();
            db.execSQL("UPDATE queue SET attempts = attempts + 1 WHERE id=?", new Object[]{ id });
            // 重试次数过多（约 30 次 × 8 秒 ≈ 4 分钟以上仍失败且服务一直运行）才丢弃，避免无限膨胀
            db.execSQL("DELETE FROM queue WHERE attempts > 60");
        } catch (Exception ignored) {
        }
    }

    public synchronized int count() {
        try {
            SQLiteDatabase db = getReadableDatabase();
            Cursor c = db.rawQuery("SELECT COUNT(*) FROM queue", null);
            int n = 0;
            if (c != null) {
                if (c.moveToFirst()) n = c.getInt(0);
                c.close();
            }
            return n;
        } catch (Exception e) {
            return 0;
        }
    }
}