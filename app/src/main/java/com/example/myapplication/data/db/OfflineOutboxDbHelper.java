package com.example.myapplication.data.db;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * OfflineOutboxDbHelper - SQLite Outbox lưu cảnh báo khi điện thoại mất mạng.
 * Mỗi dòng giữ topic + payload MQTT, và (nếu có) đường dẫn file ảnh bằng chứng chưa tải lên được.
 * Khi có mạng lại, AppMqttClient.drainOutbox() tải ảnh lên trước, gửi cảnh báo QoS 1,
 * chờ Broker xác nhận (PUBACK) rồi mới xoá dòng và file ảnh.
 */
public class OfflineOutboxDbHelper extends SQLiteOpenHelper {

    private static final String TAG = "OfflineOutboxDb";
    private static final String DATABASE_NAME = "driverguard_offline.db";
    // v2: thêm cột image_path để cất ảnh bằng chứng cùng cảnh báo
    private static final int DATABASE_VERSION = 2;
    private static final String IMAGE_DIR = "outbox_images";

    public static final String TABLE_OUTBOX = "offline_alerts_outbox";
    public static final String COLUMN_ID = "id";
    public static final String COLUMN_TOPIC = "topic";
    public static final String COLUMN_PAYLOAD = "payload";
    public static final String COLUMN_IMAGE_PATH = "image_path";
    public static final String COLUMN_CREATED_AT = "created_at";

    private static OfflineOutboxDbHelper instance;
    private final File imageDir;

    public static synchronized OfflineOutboxDbHelper getInstance(Context context) {
        if (instance == null) {
            instance = new OfflineOutboxDbHelper(context.getApplicationContext());
        }
        return instance;
    }

    public OfflineOutboxDbHelper(Context context) {
        super(context, DATABASE_NAME, null, DATABASE_VERSION);
        this.imageDir = new File(context.getFilesDir(), IMAGE_DIR);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        String createTableSql = "CREATE TABLE " + TABLE_OUTBOX + " ("
                + COLUMN_ID + " INTEGER PRIMARY KEY AUTOINCREMENT, "
                + COLUMN_TOPIC + " TEXT NOT NULL, "
                + COLUMN_PAYLOAD + " TEXT NOT NULL, "
                + COLUMN_IMAGE_PATH + " TEXT, "
                + COLUMN_CREATED_AT + " INTEGER NOT NULL"
                + ")";
        db.execSQL(createTableSql);
        Log.i(TAG, "Đã khởi tạo bảng SQLite Outbox: " + TABLE_OUTBOX);
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // Giữ lại các cảnh báo đang chờ gửi, chỉ thêm cột mới
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE " + TABLE_OUTBOX + " ADD COLUMN " + COLUMN_IMAGE_PATH + " TEXT");
        }
    }

    public static class OutboxItem {
        public final long id;
        public final String topic;
        public final String payload;
        public final String imagePath;
        public final long createdAt;

        public OutboxItem(long id, String topic, String payload, String imagePath, long createdAt) {
            this.id = id;
            this.topic = topic;
            this.payload = payload;
            this.imagePath = imagePath;
            this.createdAt = createdAt;
        }
    }

    public synchronized long saveAlert(String topic, String payload) {
        return saveAlert(topic, payload, null);
    }

    /**
     * Lưu cảnh báo vào Outbox. jpegBytes khác null thì ghi ảnh ra file riêng của App và giữ đường dẫn.
     */
    public synchronized long saveAlert(String topic, String payload, byte[] jpegBytes) {
        String imagePath = jpegBytes != null ? writeImage(jpegBytes) : null;
        try {
            SQLiteDatabase db = getWritableDatabase();
            ContentValues values = new ContentValues();
            values.put(COLUMN_TOPIC, topic);
            values.put(COLUMN_PAYLOAD, payload);
            values.put(COLUMN_IMAGE_PATH, imagePath);
            values.put(COLUMN_CREATED_AT, System.currentTimeMillis());
            long newId = db.insert(TABLE_OUTBOX, null, values);
            Log.i(TAG, "📦 [Outbox Saved] id=" + newId + ", topic=" + topic + (imagePath != null ? ", có ảnh" : ""));
            return newId;
        } catch (Exception e) {
            Log.e(TAG, "Lỗi lưu Outbox: " + e.getMessage());
            deleteImage(imagePath);
            return -1;
        }
    }

    public synchronized List<OutboxItem> getPendingAlerts(int limit) {
        List<OutboxItem> list = new ArrayList<>();
        SQLiteDatabase db = getReadableDatabase();
        Cursor cursor = null;
        try {
            cursor = db.query(
                    TABLE_OUTBOX,
                    null,
                    null,
                    null,
                    null,
                    null,
                    COLUMN_CREATED_AT + " ASC",
                    String.valueOf(limit)
            );
            if (cursor != null && cursor.moveToFirst()) {
                do {
                    long id = cursor.getLong(cursor.getColumnIndexOrThrow(COLUMN_ID));
                    String topic = cursor.getString(cursor.getColumnIndexOrThrow(COLUMN_TOPIC));
                    String payload = cursor.getString(cursor.getColumnIndexOrThrow(COLUMN_PAYLOAD));
                    String imagePath = cursor.getString(cursor.getColumnIndexOrThrow(COLUMN_IMAGE_PATH));
                    long createdAt = cursor.getLong(cursor.getColumnIndexOrThrow(COLUMN_CREATED_AT));
                    list.add(new OutboxItem(id, topic, payload, imagePath, createdAt));
                } while (cursor.moveToNext());
            }
        } catch (Exception e) {
            Log.e(TAG, "Lỗi đọc Outbox: " + e.getMessage());
        } finally {
            if (cursor != null) cursor.close();
        }
        return list;
    }

    /** Xoá dòng Outbox và file ảnh đi kèm (gọi sau khi Broker đã xác nhận nhận tin). */
    public synchronized void deleteAlert(OutboxItem item) {
        try {
            SQLiteDatabase db = getWritableDatabase();
            db.delete(TABLE_OUTBOX, COLUMN_ID + " = ?", new String[]{String.valueOf(item.id)});
            deleteImage(item.imagePath);
            Log.d(TAG, "🗑️ [Outbox Cleared] Đã xóa bản ghi id=" + item.id + " sau khi Broker xác nhận");
        } catch (Exception e) {
            Log.e(TAG, "Lỗi xóa Outbox bản ghi id=" + item.id + ": " + e.getMessage());
        }
    }

    public synchronized int getPendingCount() {
        SQLiteDatabase db = getReadableDatabase();
        Cursor cursor = null;
        try {
            cursor = db.rawQuery("SELECT COUNT(*) FROM " + TABLE_OUTBOX, null);
            if (cursor != null && cursor.moveToFirst()) {
                return cursor.getInt(0);
            }
        } catch (Exception e) {
            Log.e(TAG, "Lỗi đếm số lượng outbox: " + e.getMessage());
        } finally {
            if (cursor != null) cursor.close();
        }
        return 0;
    }

    private String writeImage(byte[] jpegBytes) {
        try {
            if (!imageDir.exists() && !imageDir.mkdirs()) {
                Log.w(TAG, "Không tạo được thư mục ảnh Outbox");
                return null;
            }
            File file = new File(imageDir, UUID.randomUUID() + ".jpg");
            try (FileOutputStream out = new FileOutputStream(file)) {
                out.write(jpegBytes);
            }
            return file.getAbsolutePath();
        } catch (Exception e) {
            Log.e(TAG, "Lỗi ghi ảnh Outbox: " + e.getMessage());
            return null;
        }
    }

    private void deleteImage(String imagePath) {
        if (imagePath == null) return;
        File file = new File(imagePath);
        if (file.exists() && !file.delete()) {
            Log.w(TAG, "Không xoá được ảnh Outbox: " + imagePath);
        }
    }
}
