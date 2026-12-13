package com.example.myapplication.network.api;

import android.graphics.Bitmap;
import android.util.Log;

import com.example.myapplication.data.model.SomnolenceRecordDto;
import com.example.myapplication.data.model.VerifyResponseDto;
import com.example.myapplication.utils.AppConfig;
import com.google.gson.Gson;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.MediaType;
import okhttp3.MultipartBody;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.logging.HttpLoggingInterceptor;

/**
 * AppRestClient - REST API Client chuẩn Enterprise cho AppDetect:
 * Quản lý toàn bộ vòng đời và kết nối HTTP bất đồng bộ thông qua các DTO:
 * 1. POST /api/verify: Xác thực khuôn mặt tài xế
 * 2. POST /api/v1/media/upload: Gửi ảnh bằng chứng vi phạm (Multipart)
 * 3. POST /somnolence-records: Gửi nhật ký buồn ngủ (SomnolenceRecordDto)
 */
public class AppRestClient {

    private static final String TAG = "AppRestClient";
    private static final MediaType JSON_MEDIA_TYPE = MediaType.parse("application/json; charset=utf-8");
    private static final MediaType JPEG_MEDIA_TYPE = MediaType.parse("image/jpeg");

    private static volatile AppRestClient instance;
    private final OkHttpClient httpClient;
    private final Gson gson;
    private final ExecutorService networkExecutor;
    private volatile String authToken;

    public interface ApiCallback<T> {
        void onSuccess(T result);

        void onError(String errorMessage);
    }

    public void setAuthToken(String token) {
        this.authToken = token;
        Log.i(TAG, "🔑 Đã thiết lập Auth Token cho AppRestClient"
                + (token != null ? " (Độ dài: " + token.length() + ")" : " (null)"));
    }

    public String getAuthToken() {
        return authToken;
    }

    public static String buildUrl(String path) {
        String base = AppConfig.getBaseRestUrl();
        if (base == null)
            return path;
        if (base.endsWith("/") && path != null && path.startsWith("/")) {
            return base + path.substring(1);
        } else if (!base.endsWith("/") && path != null && !path.startsWith("/")) {
            return base + "/" + path;
        }
        return base + (path != null ? path : "");
    }

    private AppRestClient() {
        HttpLoggingInterceptor logging = new HttpLoggingInterceptor();
        logging.setLevel(HttpLoggingInterceptor.Level.BASIC);

        httpClient = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .addInterceptor(logging)
                .build();

        gson = new Gson();
        networkExecutor = Executors.newFixedThreadPool(3);
    }

    public static synchronized AppRestClient getInstance() {
        if (instance == null) {
            instance = new AppRestClient();
        }
        return instance;
    }

    // ── 1. Xác Thực Tài Xế (POST /api/verify) ─────────────────────────────────
    public void verifyDriver(Bitmap faceBitmap, ApiCallback<VerifyResponseDto> callback) {
        networkExecutor.execute(() -> {
            try {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                faceBitmap.compress(Bitmap.CompressFormat.JPEG, 85, baos);
                byte[] jpegBytes = baos.toByteArray();

                RequestBody fileBody = RequestBody.create(jpegBytes, JPEG_MEDIA_TYPE);
                MultipartBody requestBody = new MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("image", "driver_verify.jpg", fileBody)
                        .build();

                Request request = new Request.Builder()
                        .url(AppConfig.getFastApiVerifyUrl())
                        .post(requestBody)
                        .build();

                httpClient.newCall(request).enqueue(new Callback() {
                    @Override
                    public void onFailure(Call call, IOException e) {
                        Log.e(TAG, "Lỗi kết nối verify: " + e.getMessage());
                        if (callback != null)
                            callback.onError(e.getMessage());
                    }

                    @Override
                    public void onResponse(Call call, Response response) throws IOException {
                        try {
                            if (response.isSuccessful() && response.body() != null) {
                                String resJson = response.body().string();
                                VerifyResponseDto dto = gson.fromJson(resJson, VerifyResponseDto.class);
                                if (callback != null)
                                    callback.onSuccess(dto);
                            } else {
                                if (callback != null)
                                    callback.onError("Server trả mã lỗi: " + response.code());
                            }
                        } catch (Exception e) {
                            if (callback != null)
                                callback.onError("Lỗi parse phản hồi: " + e.getMessage());
                        } finally {
                            response.close();
                        }
                    }
                });
            } catch (Exception e) {
                Log.e(TAG, "Lỗi chuẩn bị ảnh verify: " + e.getMessage());
                if (callback != null)
                    callback.onError(e.getMessage());
            }
        });
    }

    // ── 2. Gửi Vi Phạm & Bằng Chứng Multipart (POST /violations) ─────────────
    public void sendViolation(long driverId, String violationType, Bitmap evidenceBitmap,
            double latitude, double longitude, Callback callback) {
        networkExecutor.execute(() -> {
            try {
                MultipartBody.Builder builder = new MultipartBody.Builder()
                        .setType(MultipartBody.FORM)
                        .addFormDataPart("driverId", String.valueOf(driverId))
                        .addFormDataPart("violationType", violationType)
                        .addFormDataPart("latitude", String.valueOf(latitude))
                        .addFormDataPart("longitude", String.valueOf(longitude))
                        .addFormDataPart("timestamp", String.valueOf(System.currentTimeMillis()));

                if (evidenceBitmap != null && !evidenceBitmap.isRecycled()) {
                    ByteArrayOutputStream baos = new ByteArrayOutputStream();
                    evidenceBitmap.compress(Bitmap.CompressFormat.JPEG, 70, baos);
                    byte[] jpegBytes = baos.toByteArray();

                    builder.addFormDataPart(
                            "image",
                            "evidence_" + driverId + "_" + System.currentTimeMillis() + ".jpg",
                            RequestBody.create(jpegBytes, JPEG_MEDIA_TYPE));
                }

                RequestBody requestBody = builder.build();
                Request.Builder reqBuilder = new Request.Builder()
                        .url(buildUrl("violations"))
                        .post(requestBody);

                if (authToken != null && !authToken.trim().isEmpty()) {
                    reqBuilder.header("Authorization", "Bearer " + authToken.trim());
                }

                Request request = reqBuilder.build();
                httpClient.newCall(request).enqueue(callback != null ? callback : new DefaultCallback("sendViolation"));
            } catch (Exception e) {
                Log.e(TAG, "Lỗi gửi violation multipart: " + e.getMessage());
            }
        });
    }

    // ── 3. Gửi Nhật Ký Buồn Ngủ (POST /somnolence-records) ─────────────────────
    public void sendSomnolenceRecord(SomnolenceRecordDto somnolenceDto, Callback callback) {
        networkExecutor.execute(() -> {
            try {
                String jsonStr = gson.toJson(somnolenceDto);
                RequestBody body = RequestBody.create(jsonStr, JSON_MEDIA_TYPE);
                Request.Builder reqBuilder = new Request.Builder()
                        .url(buildUrl("somnolence-records"))
                        .post(body);

                if (authToken != null && !authToken.trim().isEmpty()) {
                    reqBuilder.header("Authorization", "Bearer " + authToken.trim());
                }

                Request request = reqBuilder.build();
                httpClient.newCall(request)
                        .enqueue(callback != null ? callback : new DefaultCallback("sendSomnolenceRecord"));
            } catch (Exception e) {
                Log.e(TAG, "Lỗi gửi somnolence-record: " + e.getMessage());
            }
        });
    }

    public interface SnapshotUploadCallback {
        void onSuccess(String publicUrl);

        /** jpegBytes: ảnh đã nén (null nếu chưa nén được) để App cất vào Outbox và gửi bù sau. */
        void onError(String error, byte[] jpegBytes);
    }

    /**
     * Nén khung hình thành JPEG rồi gửi lên Backend /api/v1/media/upload (multipart, kèm JWT).
     * Backend tự cất ảnh vào MinIO bằng khoá của mình (không dùng presigned URL: chữ ký
     * presigned gắn với tên máy nội bộ minio:9000 nên điện thoại ngoài Internet không dùng được).
     */
    public void uploadSnapshotToMinio(Bitmap bitmap, SnapshotUploadCallback callback) {
        if (bitmap == null || bitmap.isRecycled()) {
            if (callback != null)
                callback.onError("Bitmap null hoặc đã bị recycled", null);
            return;
        }

        networkExecutor.execute(() -> {
            byte[] jpegBytes = null;
            try {
                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                bitmap.compress(Bitmap.CompressFormat.JPEG, 75, baos);
                jpegBytes = baos.toByteArray();
            } catch (Exception e) {
                Log.e(TAG, "❌ Lỗi nén ảnh snapshot: " + e.getMessage());
            }
            if (jpegBytes == null) {
                if (callback != null)
                    callback.onError("Không nén được ảnh", null);
                return;
            }

            String publicUrl = uploadJpegBlocking(jpegBytes);
            if (callback == null)
                return;
            if (publicUrl != null) {
                callback.onSuccess(publicUrl);
            } else {
                callback.onError("Upload thất bại", jpegBytes);
            }
        });
    }

    /**
     * Gửi ảnh JPEG lên Backend và CHỜ kết quả (chạy trên luồng nền, không gọi từ UI thread).
     * Dùng chung cho lần gửi đầu và lúc gửi bù từ Outbox.
     *
     * @return public_url của ảnh, hoặc null nếu lỗi (mất mạng, hết hạn token...)
     */
    public String uploadJpegBlocking(byte[] jpegBytes) {
        try {
            RequestBody fileBody = RequestBody.create(jpegBytes, JPEG_MEDIA_TYPE);
            MultipartBody multipartBody = new MultipartBody.Builder()
                    .setType(MultipartBody.FORM)
                    .addFormDataPart("file", "snapshot_" + System.currentTimeMillis() + ".jpg", fileBody)
                    .addFormDataPart("folder", "snapshots")
                    .build();

            Request.Builder reqBuilder = new Request.Builder()
                    .url(buildUrl("api/v1/media/upload"))
                    .post(multipartBody);

            if (authToken != null && !authToken.trim().isEmpty()) {
                reqBuilder.header("Authorization", "Bearer " + authToken.trim());
            }

            try (Response uploadRes = httpClient.newCall(reqBuilder.build()).execute()) {
                if (uploadRes.isSuccessful() && uploadRes.body() != null) {
                    String resJson = uploadRes.body().string();
                    com.google.gson.JsonObject json = gson.fromJson(resJson, com.google.gson.JsonObject.class);
                    com.google.gson.JsonObject data = json.has("data") ? json.getAsJsonObject("data") : json;
                    String publicUrl = data.has("public_url") ? data.get("public_url").getAsString() : null;
                    Log.i(TAG, "📸 [Upload Snapshot Thành công] URL: " + publicUrl);
                    return (publicUrl != null && !publicUrl.isEmpty()) ? publicUrl : null;
                }
                Log.w(TAG, "❌ Lỗi POST /api/v1/media/upload: code " + uploadRes.code());
                return null;
            }
        } catch (Exception e) {
            Log.e(TAG, "❌ Lỗi upload snapshot: " + e.getMessage());
            return null;
        }
    }

    private static class DefaultCallback implements Callback {
        private final String apiName;

        public DefaultCallback(String apiName) {
            this.apiName = apiName;
        }

        @Override
        public void onFailure(Call call, IOException e) {
            Log.w(TAG, "❌ API " + apiName + " thất bại: " + e.getMessage());
        }

        @Override
        public void onResponse(Call call, Response response) {
            try {
                if (response.isSuccessful()) {
                    Log.d(TAG, "✅ API " + apiName + " thành công [code=" + response.code() + "]");
                } else {
                    Log.w(TAG, "⚠️ API " + apiName + " trả về lỗi [code=" + response.code() + "]");
                }
            } finally {
                response.close();
            }
        }
    }
}
