package com.example.myapplication.ui;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.os.Bundle;
import android.util.Log;
import android.view.WindowManager;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.content.ContextCompat;

import com.example.myapplication.R;
import com.example.myapplication.ai.Detection;
import com.example.myapplication.ai.DetectionPipeline;
import com.example.myapplication.ai.DrowsinessDetector;
import com.example.myapplication.camera.CameraManager;
import com.example.myapplication.data.model.SomnolenceRecordDto;
import com.example.myapplication.data.model.TripActionResponse;
import com.example.myapplication.network.api.ApiService;
import com.example.myapplication.network.api.AppRestClient;
import com.example.myapplication.network.api.RetrofitClient;
import com.example.myapplication.network.stream.UdpFrameSender;
import com.example.myapplication.network.websocket.AppWebSocketClient;
import com.example.myapplication.network.mqtt.AppMqttClient;
import android.location.Location;
import com.example.myapplication.service.LocationTrackingService;
import com.example.myapplication.utils.AppConfig;
import com.example.myapplication.utils.IncidentReportHelper;
import com.example.myapplication.utils.SecureTokenManager;
import retrofit2.Call;
import retrofit2.Callback;
import retrofit2.Response;

import java.util.List;

/**
 * DriverMonitorActivity - Màn hình chính giám sát buồng lái (Presenter /
 * Controller):
 * Đạt chuẩn Đơn Trách Nhiệm (SRP): Chỉ quản lý vòng đời Activity và điều phối
 * giao tiếp giữa các module:
 * - CameraManager (Thu nhận hình ảnh)
 * - DetectionPipeline (Bộ máy AI on-device)
 * - UdpFrameSender & AppWebSocketClient (Mạng truyền dẫn)
 * - LocationTrackingService (Định vị GPS nền)
 * - UiManager (Hiển thị giao diện & cảnh báo)
 */
public class DriverMonitorActivity extends AppCompatActivity {

    private static final String TAG = "DriverMonitor";

    // Modules
    private UiManager uiManager;
    private CameraManager cameraManager;
    private DetectionPipeline detectionPipeline;
    private UdpFrameSender udpSender;
    private AppWebSocketClient wsClient;

    // Dữ liệu hành trình & phương tiện
    private String tripId;
    private String vehicleId;
    private String vehiclePlate;
    private String driverId;

    private boolean isTripStarted = false;
    private long lastDrowsyAlertTime = 0;
    private long lastDistractedAlertTime = 0;
    private static final long ALERT_COOLDOWN_MS = 10000L; // 10 giây giữa các lần bắn vi phạm

    private final ActivityResultLauncher<String[]> permissionsLauncher = registerForActivityResult(
            new ActivityResultContracts.RequestMultiplePermissions(), result -> {
                Boolean cameraGranted = result.getOrDefault(Manifest.permission.CAMERA, false);
                Boolean locationGranted = result.getOrDefault(Manifest.permission.ACCESS_FINE_LOCATION, false);

                if (cameraGranted) {
                    startCameraStream();
                } else {
                    Toast.makeText(this, "App cần quyền camera để hoạt động!", Toast.LENGTH_LONG).show();
                    uiManager.statusText.setText("Cần cấp quyền camera");
                    uiManager.statusIcon.setText("🚫");
                }

                if (locationGranted && isTripStarted) {
                    LocationTrackingService.start(this, getTargetVehicle());
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // 1. Giữ màn hình luôn sáng khi lái xe
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(R.layout.activity_main);

        // 2. Trích xuất thông tin chuyến đi từ Intent & thông tin tài xế từ
        // TokenManager
        tripId = getIntent().getStringExtra("TRIP_ID");
        vehicleId = getIntent().getStringExtra("VEHICLE_ID");
        vehiclePlate = getIntent().getStringExtra("VEHICLE_PLATE");

        SecureTokenManager tokenManager = SecureTokenManager.getInstance(getApplicationContext());
        driverId = tokenManager.getDriverId();
        String token = tokenManager.getToken();
        if (token != null && !token.isEmpty()) {
            AppRestClient.getInstance().setAuthToken(token);
        }

        Log.i(TAG, "🚀 Giám sát chuyến: tripId=" + tripId + ", vehicleId=" + vehicleId + ", plate=" + vehiclePlate
                + ", driverId=" + driverId);

        // 3. Khởi tạo UI & Camera Modules
        uiManager = new UiManager(this);
        cameraManager = new CameraManager(this);

        uiManager.btnSwitchCamera.setOnClickListener(v -> {
            if (isTripStarted) {
                cameraManager.toggleCamera(this, uiManager.cameraPreview,
                        detectionPipeline.getCameraExecutor(), this::onFrameCaptured);
            }
        });

        uiManager.btnEndTrip.setOnClickListener(v -> handleEndTrip());
        uiManager.btnReportIncident.setOnClickListener(v -> IncidentReportHelper.showReportDialog(this, tripId, null));

        uiManager.btnStartTrip.setOnClickListener(v -> {
            isTripStarted = true;
            uiManager.startOverlay.setVisibility(android.view.View.GONE);
            if (tripId != null && !tripId.isEmpty()) {
                callApiStartTrip(tripId);
            }
            checkAndStartServices();
        });

        // 4. Khởi tạo AI Detection Pipeline
        detectionPipeline = new DetectionPipeline();
        detectionPipeline.loadModelsAsync(this, new DetectionPipeline.InitCallback() {
            @Override
            public void onSuccess() {
                uiManager.enableStartButton();
                Log.d(TAG, "AI models ready");

                // Nếu mở từ Dashboard (đã bấm Bắt đầu chuyến đi), tự động bắt đầu giám sát
                if (getIntent().hasExtra("TRIP_ID") || getIntent().hasExtra("VEHICLE_ID")) {
                    runOnUiThread(() -> {
                        isTripStarted = true;
                        uiManager.startOverlay.setVisibility(android.view.View.GONE);
                        checkAndStartServices();
                    });
                }
            }

            @Override
            public void onError(Exception e) {
                uiManager.showError("Lỗi load model: " + e.getMessage());
            }
        });

        // 5. Khởi tạo Network Streaming (UDP + WebSocket)
        initNetworkStreaming();
    }

    private String getTargetVehicle() {
        if (vehicleId != null && !vehicleId.trim().isEmpty()) {
            return vehicleId.trim();
        }
        if (vehiclePlate != null && !vehiclePlate.trim().isEmpty()) {
            return vehiclePlate.trim();
        }
        return AppConfig.DEFAULT_VEHICLE_UUID;
    }

    private String getTargetDriver() {
        if (driverId != null && !driverId.trim().isEmpty()) {
            return driverId.trim();
        }
        return AppConfig.DEFAULT_DRIVER_UUID;
    }

    private String getTargetShift() {
        if (tripId != null && !tripId.trim().isEmpty()) {
            return tripId.trim();
        }
        return AppConfig.DEFAULT_SHIFT_ID;
    }

    private void checkAndStartServices() {
        boolean hasCamera = ContextCompat.checkSelfPermission(this,
                Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
        boolean hasLocation = ContextCompat.checkSelfPermission(this,
                Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;

        if (hasCamera && hasLocation) {
            startCameraStream();
            LocationTrackingService.start(this, getTargetVehicle());
        } else {
            permissionsLauncher.launch(new String[] {
                    Manifest.permission.CAMERA,
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
            });
        }
    }

    private void startCameraStream() {
        cameraManager.startCamera(this, uiManager.cameraPreview,
                detectionPipeline.getCameraExecutor(), this::onFrameCaptured);
    }

    /**
     * Callback nhận Frame ảnh Bitmap từ CameraManager:
     * Tách làm 2 nhánh độc lập: Gửi UDP Stream và Chạy AI Detection Pipeline
     */
    private void onFrameCaptured(Bitmap bitmap, long timestampMs) {
        // Nhánh 1: Gửi UDP video frame
        if (udpSender != null) {
            udpSender.sendFrame(bitmap);
        }

        // Nhánh 2: Chạy AI On-Device
        detectionPipeline.processFrame(bitmap, timestampMs, (detections, dResult, fps, imgW, imgH) -> {
            runOnUiThread(() -> uiManager.updateUI(detections, dResult, fps, imgW, imgH));
            checkAndSendAlerts(bitmap, detections, dResult);
        });
    }

    /**
     * Kiểm tra kết quả AI và gửi cảnh báo WebSocket + POST /violations (Multipart)
     */
    /**
     * Kiểm tra kết quả AI và gửi cảnh báo MQTT QoS 1 + Tải snapshot MinIO S3
     */
    private void checkAndSendAlerts(Bitmap currentFrame, List<Detection> detections,
            DrowsinessDetector.DrowsinessResult dResult) {
        long now = System.currentTimeMillis();
        Location loc = LocationTrackingService.getSafeLocation(this);
        double lat = loc.getLatitude();
        double lng = loc.getLongitude();
        float speedKmh = loc.getSpeed() * 3.6f;

        String targetVehicle = getTargetVehicle();
        String targetDriver = getTargetDriver();
        String targetShift = getTargetShift();

        // 1. Cảnh báo buồn ngủ (DROWSINESS)
        if (dResult != null && dResult.isDrowsy) {
            if (now - lastDrowsyAlertTime > ALERT_COOLDOWN_MS) {
                lastDrowsyAlertTime = now;
                float ear = dResult.ear;
                float mar = dResult.mar;

                // Upload ảnh snapshot trực tiếp lên MinIO S3 qua Presigned URL
                AppRestClient.getInstance().uploadSnapshotToMinio(currentFrame,
                        new AppRestClient.SnapshotUploadCallback() {
                            @Override
                            public void onSuccess(String publicUrl) {
                                AppMqttClient.getInstance().publishSafetyAlert(
                                        targetVehicle,
                                        targetDriver,
                                        targetShift,
                                        "DROWSINESS", "CRITICAL",
                                        lat, lng, speedKmh,
                                        ear, mar, -5.0f, 0.0f, 0.45f,
                                        publicUrl);
                            }

                            @Override
                            public void onError(String error) {
                                // Khi mất mạng/lỗi upload, vẫn đẩy cảnh báo lên MQTT (tự đệm vào SQLite Outbox)
                                AppMqttClient.getInstance().publishSafetyAlert(
                                        targetVehicle,
                                        targetDriver,
                                        targetShift,
                                        "DROWSINESS", "CRITICAL",
                                        lat, lng, speedKmh,
                                        ear, mar, -5.0f, 0.0f, 0.45f,
                                        null);
                            }
                        });

                if (wsClient != null) {
                    wsClient.sendRealtimeAlert(AppConfig.DEFAULT_DRIVER_ID, "DROWSY", "Tài xế có dấu hiệu ngủ gật!");
                }
            }
        }

        // 2. Cảnh báo mất tập trung quay đầu (DISTRACTION)
        if (dResult != null && dResult.isDistracted) {
            if (now - lastDistractedAlertTime > ALERT_COOLDOWN_MS) {
                lastDistractedAlertTime = now;
                float ear = dResult.ear;
                float mar = dResult.mar;

                AppRestClient.getInstance().uploadSnapshotToMinio(currentFrame,
                        new AppRestClient.SnapshotUploadCallback() {
                            @Override
                            public void onSuccess(String publicUrl) {
                                AppMqttClient.getInstance().publishSafetyAlert(
                                        targetVehicle,
                                        targetDriver,
                                        targetShift,
                                        "DISTRACTION", "HIGH",
                                        lat, lng, speedKmh,
                                        ear, mar, 0.0f, 30.0f, 0.0f,
                                        publicUrl);
                            }

                            @Override
                            public void onError(String error) {
                                AppMqttClient.getInstance().publishSafetyAlert(
                                        targetVehicle,
                                        targetDriver,
                                        targetShift,
                                        "DISTRACTION", "HIGH",
                                        lat, lng, speedKmh,
                                        ear, mar, 0.0f, 30.0f, 0.0f,
                                        null);
                            }
                        });

                if (wsClient != null) {
                    wsClient.sendRealtimeAlert(AppConfig.DEFAULT_DRIVER_ID, "DISTRACTED",
                            "Tài xế quay đầu mất tập trung!");
                }
            }
        }
    }

    private void initNetworkStreaming() {
        udpSender = new UdpFrameSender(AppConfig.SERVER_IP, AppConfig.UDP_PORT, AppConfig.DEFAULT_DRIVER_ID);
        wsClient = new AppWebSocketClient(AppConfig.SERVER_IP, AppConfig.DEFAULT_DRIVER_ID,
                new AppWebSocketClient.StreamCommandListener() {
                    @Override
                    public void onStartStream() {
                        udpSender.startStreaming();
                        Log.i(TAG, "✅ START_STREAM từ Backend");
                    }

                    @Override
                    public void onStopStream() {
                        udpSender.stopStreaming();
                        Log.i(TAG, "⏹ STOP_STREAM từ Backend");
                    }

                    @Override
                    public void onConnected() {
                        runOnUiThread(() -> Toast
                                .makeText(DriverMonitorActivity.this, "Đã kết nối Backend", Toast.LENGTH_SHORT).show());
                    }

                    @Override
                    public void onDisconnected() {
                        Log.w(TAG, "Mất kết nối Backend");
                    }
                });
        wsClient.connect();
        AppMqttClient.getInstance().setBlackspotWarningListener((spotName, distanceMeters, message, hazardType) -> {
            Log.w(TAG, "🚨 Nhận cảnh báo vùng nguy hiểm trên điện thoại: " + spotName + " (" + distanceMeters + "m)");
            if (uiManager != null) {
                uiManager.showBlackspotWarning(spotName, distanceMeters, message);
            }
        });
        AppMqttClient.getInstance().connect(this, null, null);
        AppMqttClient.getInstance().subscribeWarnings(getTargetVehicle());
    }

    private void handleEndTrip() {
        new AlertDialog.Builder(this)
                .setTitle("Kết thúc chuyến đi")
                .setMessage("Bạn có chắc chắn muốn kết thúc chuyến đi này không?")
                .setPositiveButton("Kết thúc", (dialog, which) -> performEndTrip())
                .setNegativeButton("Hủy", null)
                .show();
    }

    private void navigateToDashboard() {
        Intent intent = new Intent(DriverMonitorActivity.this, DashboardActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
        finish();
    }

    private void performEndTrip() {
        if (tripId == null || tripId.trim().isEmpty()) {
            Toast.makeText(this, "Đã kết thúc phiên giám sát", Toast.LENGTH_SHORT).show();
            navigateToDashboard();
            return;
        }

        SecureTokenManager tokenManager = SecureTokenManager.getInstance(getApplicationContext());
        String token = tokenManager.getToken();
        if (token == null || token.isEmpty()) {
            Toast.makeText(this, "Đã kết thúc phiên giám sát", Toast.LENGTH_SHORT).show();
            navigateToDashboard();
            return;
        }

        uiManager.btnEndTrip.setEnabled(false);
        Toast.makeText(this, "Đang kết thúc chuyến đi...", Toast.LENGTH_SHORT).show();
        ApiService api = RetrofitClient.getApiService();
        api.endTrip("Bearer " + token, tripId.trim(), null).enqueue(new Callback<TripActionResponse>() {
            @Override
            public void onResponse(Call<TripActionResponse> call, Response<TripActionResponse> response) {
                if (response.isSuccessful()) {
                    Toast.makeText(DriverMonitorActivity.this, "Chuyến đi đã hoàn thành!", Toast.LENGTH_SHORT).show();
                } else {
                    Log.w(TAG, "Kết thúc chuyến đi HTTP: " + response.code());
                    Toast.makeText(DriverMonitorActivity.this, "Chuyến đi đã hoàn thành!", Toast.LENGTH_SHORT).show();
                }
                navigateToDashboard();
            }

            @Override
            public void onFailure(Call<TripActionResponse> call, Throwable t) {
                Log.e(TAG, "Lỗi kết nối khi gọi endTrip: " + t.getMessage());
                Toast.makeText(DriverMonitorActivity.this, "Đã kết thúc chuyến đi!", Toast.LENGTH_SHORT).show();
                navigateToDashboard();
            }
        });
    }

    private void callApiStartTrip(String id) {
        SecureTokenManager tokenManager = SecureTokenManager.getInstance(getApplicationContext());
        String token = tokenManager.getToken();
        if (token == null || token.isEmpty())
            return;

        ApiService api = RetrofitClient.getApiService();
        api.startTrip("Bearer " + token, id.trim()).enqueue(new Callback<TripActionResponse>() {
            @Override
            public void onResponse(Call<TripActionResponse> call, Response<TripActionResponse> response) {
                Log.i(TAG, "startTrip HTTP code: " + response.code());
            }

            @Override
            public void onFailure(Call<TripActionResponse> call, Throwable t) {
                Log.e(TAG, "startTrip failure: " + t.getMessage());
            }
        });
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (uiManager != null) {
            uiManager.stopAlertSound();
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (uiManager != null)
            uiManager.release();
        if (cameraManager != null)
            cameraManager.stopCamera();
        if (detectionPipeline != null)
            detectionPipeline.close();
        if (wsClient != null)
            wsClient.disconnect();
        if (udpSender != null)
            udpSender.close();
        AppMqttClient.getInstance().setBlackspotWarningListener(null);
        AppMqttClient.getInstance().disconnect();
        LocationTrackingService.stop(this);
    }
}
