package com.example.myapplication.network.mqtt;

import android.content.Context;
import android.util.Log;

import com.example.myapplication.data.db.OfflineOutboxDbHelper;
import com.example.myapplication.utils.AppConfig;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import org.eclipse.paho.client.mqttv3.IMqttActionListener;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.IMqttToken;
import org.eclipse.paho.client.mqttv3.MqttAsyncClient;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;

import com.example.myapplication.network.api.AppRestClient;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * AppMqttClient - Client MQTT v3/v5 chuẩn cho DriverGuard Mobile Edge:
 * 1. Publish GPS Telemetry định kỳ lên driverguard/telemetry/{vehicle_id}/gps (QoS 0)
 * 2. Publish Safety Alerts tức thời lên driverguard/alerts/{vehicle_id}/{alert_type} (QoS 1)
 * 3. Lưu cảnh báo (kèm ảnh nếu chưa tải lên được) vào SQLite Outbox khi mất mạng
 * 4. Có mạng lại: chờ ngẫu nhiên 0-30 giây rồi gửi bù, chỉ xoá khỏi Outbox khi Broker xác nhận
 * 5. Nhận cảnh báo điểm đen trên topic riêng của xe: driverguard/warnings/{vehicle_id}
 */
public class AppMqttClient {

    private static final String TAG = "AppMqttClient";

    private static AppMqttClient instance;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService drainScheduler = Executors.newSingleThreadScheduledExecutor();
    private final AtomicBoolean draining = new AtomicBoolean(false);
    private static final long DRAIN_JITTER_MAX_MS = 30_000L;
    private static final int DRAIN_BATCH_SIZE = 50;
    private static final long PUBACK_TIMEOUT_MS = 10_000L;
    private final Gson gson = new Gson();

    private MqttAsyncClient mqttClient;
    private OfflineOutboxDbHelper outboxDb;
    private final AtomicBoolean isConnected = new AtomicBoolean(false);
    private String currentClientId;
    private String currentBrokerUrl;

    public interface MqttStatusListener {
        void onConnected();
        void onConnectionLost(Throwable cause);
    }

    public interface BlackspotWarningListener {
        void onBlackspotWarning(String spotName, long distanceMeters, String message, String hazardType);
    }

    private MqttStatusListener statusListener;
    private volatile BlackspotWarningListener blackspotWarningListener;
    private volatile String subscribedVehicleId;
    private volatile String lastWarningDedupKey = "";
    private volatile long lastWarningDedupTimeMs = 0L;

    public static synchronized AppMqttClient getInstance() {
        if (instance == null) {
            instance = new AppMqttClient();
        }
        return instance;
    }

    private AppMqttClient() {
    }

    public void init(Context context) {
        if (this.outboxDb == null) {
            this.outboxDb = OfflineOutboxDbHelper.getInstance(context);
        }
    }

    public void setStatusListener(MqttStatusListener listener) {
        this.statusListener = listener;
    }

    public void setBlackspotWarningListener(BlackspotWarningListener listener) {
        this.blackspotWarningListener = listener;
    }

    public void subscribeWarnings(String vehicleId) {
        if (vehicleId != null && !vehicleId.trim().isEmpty()) {
            this.subscribedVehicleId = vehicleId.trim();
        }
        if (isConnected()) {
            executor.execute(this::subscribeToWarningTopics);
        }
    }

    private void subscribeToWarningTopics() {
        if (mqttClient == null || !mqttClient.isConnected()) return;
        try {
            // Chỉ nghe topic riêng của xe mình: không nhận cảnh báo điểm đen của xe khác
            if (subscribedVehicleId != null && !subscribedVehicleId.isEmpty()) {
                String vehicleTopic = "driverguard/warnings/" + subscribedVehicleId;
                mqttClient.subscribe(vehicleTopic, 1);
                Log.i(TAG, "🔔 Đã đăng ký nhận cảnh báo Geofence: " + vehicleTopic);
            }
        } catch (Exception e) {
            Log.e(TAG, "Lỗi subscribe topic cảnh báo Geofence: " + e.getMessage());
        }
    }

    public synchronized void connect(Context context, String brokerUrl, String clientId) {
        init(context);

        this.currentBrokerUrl = (brokerUrl != null && !brokerUrl.isBlank()) ? brokerUrl : AppConfig.getMqttBrokerUrl();
        this.currentClientId = (clientId != null && !clientId.isBlank())
                ? clientId
                : "DRIVERGUARD_veh_" + UUID.randomUUID().toString().substring(0, 6);

        if (mqttClient != null && isConnected.get()) {
            Log.i(TAG, "Mqtt Client đã kết nối sẵn");
            return;
        }

        executor.execute(() -> {
            try {
                if (mqttClient != null) {
                    try {
                        mqttClient.disconnect();
                    } catch (Exception ignored) {}
                }

                mqttClient = new MqttAsyncClient(currentBrokerUrl, currentClientId, new MemoryPersistence());

                MqttConnectOptions options = new MqttConnectOptions();
                options.setAutomaticReconnect(true);
                options.setCleanSession(false);
                options.setConnectionTimeout(10);
                options.setKeepAliveInterval(30);

                mqttClient.setCallback(new MqttCallbackExtended() {
                    @Override
                    public void connectComplete(boolean reconnect, String serverURI) {
                        isConnected.set(true);
                        Log.i(TAG, "🟢 [MQTT Connected] Kết nối thành công tới " + serverURI + " (reconnect=" + reconnect + ")");
                        if (statusListener != null) {
                            statusListener.onConnected();
                        }
                        // Gửi bù Outbox sau một khoảng chờ ngẫu nhiên 0-30 giây: khi cả vùng mất sóng rồi có lại,
                        // các máy không dồn cảnh báo + ảnh lên server cùng một lúc.
                        scheduleDrainWithJitter();
                        // Tự động đăng ký nhận cảnh báo điểm đen Geofence từ Backend
                        subscribeToWarningTopics();
                    }

                    @Override
                    public void connectionLost(Throwable cause) {
                        isConnected.set(false);
                        Log.w(TAG, "🔴 [MQTT Disconnected] Mất kết nối tới Broker: " + (cause != null ? cause.getMessage() : "Unknown"));
                        if (statusListener != null) {
                            statusListener.onConnectionLost(cause);
                        }
                    }

                    @Override
                    public void messageArrived(String topic, MqttMessage message) {
                        String payload = new String(message.getPayload());
                        Log.d(TAG, "📩 Nhận gói tin từ topic: " + topic + " | payload=" + payload);
                        if (topic != null && topic.startsWith("driverguard/warnings/")) {
                            handleBlackspotWarningPayload(payload);
                        }
                    }

                    @Override
                    public void deliveryComplete(IMqttDeliveryToken token) {
                        Log.d(TAG, "✅ Gửi gói tin MQTT thành công");
                    }
                });

                Log.i(TAG, "Đang kết nối MQTT tới: " + currentBrokerUrl + " với clientId=" + currentClientId);
                mqttClient.connect(options, null, new IMqttActionListener() {
                    @Override
                    public void onSuccess(IMqttToken asyncActionToken) {
                        isConnected.set(true);
                        Log.i(TAG, "✅ MQTT Handshake hoàn tất");
                        subscribeToWarningTopics();
                    }

                    @Override
                    public void onFailure(IMqttToken asyncActionToken, Throwable exception) {
                        isConnected.set(false);
                        Log.e(TAG, "❌ Kết nối MQTT thất bại: " + (exception != null ? exception.getMessage() : "null"));
                    }
                });

            } catch (Exception e) {
                Log.e(TAG, "Lỗi tạo MQTT Client: " + e.getMessage());
            }
        });
    }

    private void handleBlackspotWarningPayload(String payload) {
        try {
            JsonObject obj = JsonParser.parseString(payload).getAsJsonObject();
            String spotId = obj.has("blackspot_id") && !obj.get("blackspot_id").isJsonNull()
                    ? obj.get("blackspot_id").getAsString() : "";
            String spotName = obj.has("blackspot_name") && !obj.get("blackspot_name").isJsonNull()
                    ? obj.get("blackspot_name").getAsString() : "Điểm đen tai nạn";
            long distanceMeters = obj.has("distance_meters") && !obj.get("distance_meters").isJsonNull()
                    ? obj.get("distance_meters").getAsLong() : 0L;
            String hazardType = obj.has("hazard_type") && !obj.get("hazard_type").isJsonNull()
                    ? obj.get("hazard_type").getAsString() : "ACCIDENT_PRONE";
            String msg = obj.has("message") && !obj.get("message").isJsonNull()
                    ? obj.get("message").getAsString()
                    : ("CẢNH BÁO: Đang tiến vào vùng nguy hiểm " + spotName + " (cách " + distanceMeters + "m)!");

            // Khử trùng lặp: QoS 1 có thể giao lại cùng một cảnh báo trong thời gian ngắn
            String dedupKey = spotId + "_" + spotName;
            long now = System.currentTimeMillis();
            if (dedupKey.equals(lastWarningDedupKey) && (now - lastWarningDedupTimeMs) < 2000L) {
                return;
            }
            lastWarningDedupKey = dedupKey;
            lastWarningDedupTimeMs = now;

            Log.w(TAG, "🚨 [GEOFENCE WARNING RECEIVED] " + spotName + " (" + distanceMeters + "m)");
            BlackspotWarningListener listener = this.blackspotWarningListener;
            if (listener != null) {
                listener.onBlackspotWarning(spotName, distanceMeters, msg, hazardType);
            }
        } catch (Exception e) {
            Log.e(TAG, "Lỗi parse gói tin cảnh báo Geofence: " + e.getMessage());
        }
    }

    public boolean isConnected() {
        return isConnected.get() && mqttClient != null && mqttClient.isConnected();
    }

    /**
     * 1. Gửi GPS Telemetry lên topic driverguard/telemetry/{vehicle_id}/gps (QoS 0)
     */
    public void publishTelemetry(String vehicleId, double latitude, double longitude, float speedKmh) {
        if (!isConnected()) {
            // QoS 0: Không gửi nếu mất mạng để tránh nghẽn băng thông
            return;
        }

        executor.execute(() -> {
            try {
                String topic = "driverguard/telemetry/" + vehicleId + "/gps";

                JsonObject root = new JsonObject();
                root.addProperty("version", "1.0");
                root.addProperty("vehicle_id", vehicleId);
                root.addProperty("timestamp", System.currentTimeMillis() / 1000);

                JsonObject gps = new JsonObject();
                gps.addProperty("latitude", latitude);
                gps.addProperty("longitude", longitude);
                gps.addProperty("speed_kmh", speedKmh);
                gps.addProperty("heading", 0.0);
                gps.addProperty("altitude", 0.0);
                gps.addProperty("accuracy_m", 5.0);
                root.add("gps", gps);

                String payload = gson.toJson(root);
                MqttMessage message = new MqttMessage(payload.getBytes());
                message.setQos(0);

                mqttClient.publish(topic, message);
                Log.d(TAG, "📍 [MQTT Telemetry QoS 0] Lat=" + latitude + ", Lng=" + longitude);
            } catch (Exception e) {
                Log.w(TAG, "Lỗi publish telemetry: " + e.getMessage());
            }
        });
    }

    /**
     * Gửi heartbeat thiết bị lên topic driverguard/heartbeat/{vehicle_id} (QoS 0).
     * Backend lưu vào bảng device_heartbeat; mất mạng thì bỏ qua như GPS.
     */
    public void publishHeartbeat(String vehicleId, String deviceId, Integer batteryPct, float cameraFps) {
        if (!isConnected() || vehicleId == null || vehicleId.trim().isEmpty()) {
            return;
        }

        executor.execute(() -> {
            try {
                String topic = "driverguard/heartbeat/" + vehicleId;

                JsonObject root = new JsonObject();
                root.addProperty("version", "1.0");
                root.addProperty("device_id",
                        deviceId != null && !deviceId.isEmpty() ? deviceId : "android_unknown");
                root.addProperty("vehicle_id", vehicleId);
                root.addProperty("timestamp", System.currentTimeMillis() / 1000);

                JsonObject health = new JsonObject();
                if (batteryPct != null) health.addProperty("battery_pct", batteryPct);
                health.addProperty("camera_fps", Math.round(cameraFps * 10f) / 10f);
                root.add("health", health);

                MqttMessage message = new MqttMessage(gson.toJson(root).getBytes());
                message.setQos(0);
                mqttClient.publish(topic, message);
                Log.d(TAG, "💓 [MQTT Heartbeat QoS 0] pin=" + batteryPct + "%, fps=" + cameraFps);
            } catch (Exception e) {
                Log.w(TAG, "Lỗi publish heartbeat: " + e.getMessage());
            }
        });
    }

    /**
     * 2. Gửi Cảnh báo an toàn lên topic driverguard/alerts/{vehicle_id}/{alert_type} (QoS 1).
     * - pitch/yaw/perclos có thể null: chỉ gửi chỉ số đo được thật.
     * - pendingJpeg khác null nghĩa là ảnh chưa tải lên được (thường do mất mạng): cất cảnh báo
     *   CÙNG ảnh vào SQLite Outbox, gửi bù sau để không mất bằng chứng.
     */
    public void publishSafetyAlert(String vehicleId, String driverId, String shiftId,
                                   String alertType, String severity,
                                   double latitude, double longitude, float speedKmh,
                                   float ear, float mar, Float pitch, Float yaw, Float perclos,
                                   String snapshotUrl, byte[] pendingJpeg) {
        executor.execute(() -> {
            try {
                String topic = "driverguard/alerts/" + vehicleId + "/" + alertType;

                JsonObject root = new JsonObject();
                root.addProperty("event_id", UUID.randomUUID().toString());
                root.addProperty("version", "1.0");
                root.addProperty("vehicle_id", vehicleId);
                root.addProperty("shift_id", shiftId != null ? shiftId : AppConfig.DEFAULT_SHIFT_ID);
                root.addProperty("driver_id", driverId != null ? driverId : AppConfig.DEFAULT_DRIVER_UUID);
                root.addProperty("alert_type", alertType);
                root.addProperty("severity", severity != null ? severity : "HIGH");
                root.addProperty("timestamp", System.currentTimeMillis() / 1000);

                JsonObject telemetry = new JsonObject();
                telemetry.addProperty("latitude", latitude);
                telemetry.addProperty("longitude", longitude);
                telemetry.addProperty("speed_kmh", speedKmh);
                root.add("telemetry", telemetry);

                JsonObject biometrics = new JsonObject();
                biometrics.addProperty("ear", ear);
                biometrics.addProperty("mar", mar);
                if (pitch != null) biometrics.addProperty("pitch_deg", pitch);
                if (yaw != null) biometrics.addProperty("yaw_deg", yaw);
                if (perclos != null) biometrics.addProperty("perclos_60s", perclos);
                root.add("biometrics", biometrics);

                JsonObject evidence = new JsonObject();
                evidence.addProperty("snapshot_url", snapshotUrl != null ? snapshotUrl : "");
                evidence.addProperty("clip_duration_s", 0);
                root.add("evidence", evidence);

                String payload = gson.toJson(root);

                if (pendingJpeg != null) {
                    Log.w(TAG, "⚠️ Ảnh chưa tải lên được: cất cảnh báo kèm ảnh vào SQLite Outbox");
                    if (outboxDb != null) {
                        outboxDb.saveAlert(topic, payload, pendingJpeg);
                    }
                    // Vẫn đang có MQTT (lỗi do server/ảnh chứ không phải mất sóng): thử gửi bù ngay
                    drainOutbox();
                    return;
                }

                if (isConnected()) {
                    MqttMessage message = new MqttMessage(payload.getBytes());
                    message.setQos(1);
                    mqttClient.publish(topic, message, null, new IMqttActionListener() {
                        @Override
                        public void onSuccess(IMqttToken asyncActionToken) {
                            Log.i(TAG, "🚨 [MQTT Alert Sent QoS 1] " + alertType + " (" + severity + ")");
                        }

                        @Override
                        public void onFailure(IMqttToken asyncActionToken, Throwable exception) {
                            Log.w(TAG, "⚠️ Publish thất bại, lưu vào SQLite Outbox...");
                            if (outboxDb != null) {
                                outboxDb.saveAlert(topic, payload);
                            }
                        }
                    });
                } else {
                    Log.w(TAG, "⚠️ Mất mạng! Đang lưu vi phạm vào SQLite Outbox...");
                    if (outboxDb != null) {
                        outboxDb.saveAlert(topic, payload);
                    }
                }

            } catch (Exception e) {
                Log.e(TAG, "Lỗi khi xử lý gói tin cảnh báo: " + e.getMessage());
            }
        });
    }

    private void scheduleDrainWithJitter() {
        long delayMs = ThreadLocalRandom.current().nextLong(0, DRAIN_JITTER_MAX_MS + 1);
        Log.i(TAG, "⏳ Sẽ gửi bù Outbox sau " + delayMs + " ms");
        drainScheduler.schedule(this::drainOutbox, delayMs, TimeUnit.MILLISECONDS);
    }

    /**
     * 3. Gửi bù SQLite Outbox, theo thứ tự cũ trước mới sau, từng lô 50 tin cho tới khi hết:
     *    tải ảnh (nếu có) → gắn link vào payload → publish QoS 1 → CHỜ Broker xác nhận (PUBACK)
     *    → mới xoá dòng và file ảnh. Lỗi ở bước nào thì dừng, giữ nguyên phần còn lại cho lần sau.
     */
    public void drainOutbox() {
        if (!isConnected() || outboxDb == null) {
            return;
        }
        if (!draining.compareAndSet(false, true)) {
            return; // đang có một lượt gửi bù chạy
        }

        executor.execute(() -> {
            int sent = 0;
            try {
                List<OfflineOutboxDbHelper.OutboxItem> batch;
                outer:
                while (!(batch = outboxDb.getPendingAlerts(DRAIN_BATCH_SIZE)).isEmpty()) {
                    Log.i(TAG, "📦 Đang gửi bù " + batch.size() + " cảnh báo từ SQLite Outbox...");
                    for (OfflineOutboxDbHelper.OutboxItem item : batch) {
                        if (!isConnected()) break outer;

                        String payload = item.payload;
                        if (item.imagePath != null) {
                            File image = new File(item.imagePath);
                            if (image.exists()) {
                                String url = AppRestClient.getInstance().uploadJpegBlocking(readFile(image));
                                if (url == null) {
                                    Log.w(TAG, "Tải ảnh Outbox chưa được, để lần sau (id=" + item.id + ")");
                                    break outer;
                                }
                                payload = withSnapshotUrl(payload, url);
                            }
                        }

                        MqttMessage msg = new MqttMessage(payload.getBytes());
                        msg.setQos(1);
                        IMqttDeliveryToken token = mqttClient.publish(item.topic, msg);
                        token.waitForCompletion(PUBACK_TIMEOUT_MS); // chờ PUBACK từ Broker
                        outboxDb.deleteAlert(item);
                        sent++;
                        Thread.sleep(100); // giãn cách ngắn tránh nghẽn
                    }
                }
                Log.i(TAG, "✅ Gửi bù Outbox xong: " + sent + " cảnh báo");
            } catch (Exception e) {
                Log.e(TAG, "Dừng gửi bù Outbox (đã gửi " + sent + "): " + e.getMessage());
            } finally {
                draining.set(false);
            }
        });
    }

    private String withSnapshotUrl(String payload, String url) {
        JsonObject root = JsonParser.parseString(payload).getAsJsonObject();
        JsonObject evidence = root.has("evidence") ? root.getAsJsonObject("evidence") : new JsonObject();
        evidence.addProperty("snapshot_url", url);
        root.add("evidence", evidence);
        return gson.toJson(root);
    }

    private static byte[] readFile(File file) throws java.io.IOException {
        try (FileInputStream in = new FileInputStream(file);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    public void disconnect() {
        executor.execute(() -> {
            try {
                if (mqttClient != null && mqttClient.isConnected()) {
                    mqttClient.disconnect();
                }
                isConnected.set(false);
            } catch (Exception e) {
                Log.e(TAG, "Lỗi ngắt kết nối MQTT: " + e.getMessage());
            }
        });
    }
}
