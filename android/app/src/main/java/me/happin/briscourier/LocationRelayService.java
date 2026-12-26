package me.happin.briscourier;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.text.TextUtils;
import android.webkit.CookieManager;
import android.webkit.WebSettings;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

/**
 * 驾驶模式后台位置续传服务。
 *
 * 背景：脚夫 H5 页面（/brisstore/courier/）通过 navigator.geolocation + fetch 上报位置，App 切后台/锁屏后
 * WebView 被系统挂起，定位随之中断。本服务在 App 退到后台（且页面已开启「实时位置共享」、脚夫会话有效）时启动
 * 「location 类型前台服务」，用系统 LocationManager 继续取点，并复用 WebView 的 HttpOnly 会话 Cookie 按与 H5
 * 完全相同的接口契约上报：POST /brisstore/api/courier/location/track、POST /brisstore/api/courier/session/heartbeat。
 * 回到前台由 MainActivity.onResume 停掉本服务，H5 恢复自行上报。
 */
public class LocationRelayService extends Service {

    public static final String ACTION_STOP = "me.happin.briscourier.action.STOP_LOCATION_RELAY";
    public static final String EXTRA_BASE_URL = "baseUrl";

    private static final String CHANNEL_ID = "bris_bg_location";
    private static final int NOTIF_ID = 4201;
    private static final long HEARTBEAT_MS = 25000L;
    private static final int MAX_QUEUE = 300;
    private static final String API_BUNDLE = "/brisstore/api/courier/bundle";
    private static final String API_TRACK = "/brisstore/api/courier/location/track";
    private static final String API_HEARTBEAT = "/brisstore/api/courier/session/heartbeat";

    private HandlerThread workerThread;
    private Handler worker;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<JSONObject> queue = new ArrayList<>();
    private final Object queueLock = new Object();

    private String baseUrl;
    private String userAgent;
    private volatile long intervalMs = 15000L;
    private long lastBufferedAt = 0;
    private double lastLat = Double.NaN;
    private double lastLng = Double.NaN;
    private volatile boolean running = false;
    private boolean uploadBusy = false;
    private boolean heartbeatBusy = false;
    private LocationManager locationManager;
    private PowerManager.WakeLock wakeLock;
    private LocationListener locationListener;
    private boolean ticksScheduled = false;

    private final Runnable uploadTick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            if (worker != null) worker.post(LocationRelayService.this::uploadPending);
            mainHandler.postDelayed(this, intervalMs);
        }
    };

    private final Runnable heartbeatTick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            if (worker != null) worker.post(LocationRelayService.this::sendHeartbeat);
            mainHandler.postDelayed(this, HEARTBEAT_MS);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bris:locationRelay");
            wakeLock.setReferenceCounted(false);
        }
        try {
            userAgent = WebSettings.getDefaultUserAgent(this);
        } catch (Exception ignored) {
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopSelf();
            return START_NOT_STICKY;
        }
        String base = intent != null ? intent.getStringExtra(EXTRA_BASE_URL) : null;
        if (TextUtils.isEmpty(base)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        baseUrl = base;
        if (running) return START_STICKY;
        running = true;

        // 必须在 5 秒内进入前台
        startInForeground();
        acquireWakeLock();

        workerThread = new HandlerThread("bris-location-relay");
        workerThread.start();
        worker = new Handler(workerThread.getLooper());
        worker.post(() -> {
            if (!running) return;
            loadRulesAndMaybeStop();
            if (!running) return;
            mainHandler.post(() -> {
                if (!running) return;
                startLocationUpdates();
                scheduleTicks();
            });
            // 立刻补一次心跳，避免后台期间花名租约到期
            sendHeartbeat();
        });
        return START_STICKY;
    }

    private void scheduleTicks() {
        if (ticksScheduled) return;
        ticksScheduled = true;
        mainHandler.removeCallbacks(uploadTick);
        mainHandler.removeCallbacks(heartbeatTick);
        mainHandler.postDelayed(uploadTick, Math.min(intervalMs, 5000L));
        mainHandler.postDelayed(heartbeatTick, HEARTBEAT_MS);
    }

    private void rescheduleUploadTick() {
        mainHandler.removeCallbacks(uploadTick);
        if (running) mainHandler.postDelayed(uploadTick, intervalMs);
    }

    // ---------- 配置（与 H5 locationUploadIntervalMs 同规则） ----------

    private void loadRulesAndMaybeStop() {
        HttpResult r = http("GET", API_BUNDLE, null);
        if (r.code == 401 || r.code == 403) {
            stopSelf();
            return;
        }
        if (r.code != 200 || r.body == null) {
            // 网络暂时不可用时先按默认 15 秒继续跑，后续心跳可感知会话失效
            return;
        }
        try {
            JSONObject j = new JSONObject(r.body);
            JSONObject cfg = j.optJSONObject("config");
            JSONObject rules = cfg != null ? cfg.optJSONObject("rules") : null;
            JSONObject loc = rules != null ? rules.optJSONObject("location") : null;
            if (loc == null || !loc.optBoolean("enabled", false)) {
                // 后台关闭了实时定位：不上报
                stopSelf();
                return;
            }
            long ms = loc.optLong("uploadIntervalMs", 15000L);
            long clamped = Math.max(3000L, Math.min(15000L, ms));
            JSONObject delivery = rules.optJSONObject("delivery");
            if (delivery != null) {
                long fresh = delivery.optLong("locationFreshSeconds", 0L);
                if (fresh >= 30L) {
                    fresh = Math.min(3600L, fresh);
                    clamped = Math.min(clamped, fresh * 500L);
                }
            }
            clamped = Math.max(3000L, clamped);
            boolean changed = clamped != intervalMs;
            intervalMs = clamped;
            updateNotification();
            if (changed) rescheduleUploadTick();
        } catch (Exception ignored) {
        }
    }

    // ---------- 定位 ----------

    private void startLocationUpdates() {
        if (locationManager == null || locationListener != null) return;
        locationListener = new LocationListener() {
            @Override
            public void onLocationChanged(@NonNull Location location) {
                onFix(location);
            }

            @Override
            public void onProviderEnabled(@NonNull String provider) {
            }

            @Override
            public void onProviderDisabled(@NonNull String provider) {
            }

            @Override
            public void onStatusChanged(String provider, int status, Bundle extras) {
            }
        };
        try {
            List<String> providers = locationManager.getProviders(true);
            // 先把最近一次已知位置补进队列（若足够新）
            Location best = null;
            for (String p : providers) {
                if (!LocationManager.GPS_PROVIDER.equals(p) && !LocationManager.NETWORK_PROVIDER.equals(p)) continue;
                try {
                    Location l = locationManager.getLastKnownLocation(p);
                    if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
                } catch (SecurityException ignored) {
                }
            }
            if (best != null && System.currentTimeMillis() - best.getTime() < 120000L) {
                onFix(best);
            }
            long minTime = Math.max(1000L, Math.min(intervalMs, 5000L));
            for (String p : providers) {
                if (!LocationManager.GPS_PROVIDER.equals(p) && !LocationManager.NETWORK_PROVIDER.equals(p)) continue;
                try {
                    locationManager.requestLocationUpdates(p, minTime, 0f, locationListener, Looper.getMainLooper());
                } catch (Exception ignored) {
                }
            }
        } catch (Exception ignored) {
        }
    }

    private void stopLocationUpdates() {
        if (locationManager != null && locationListener != null) {
            try {
                locationManager.removeUpdates(locationListener);
            } catch (Exception ignored) {
            }
        }
        locationListener = null;
    }

    private void onFix(Location loc) {
        if (!running || loc == null) return;
        long now = System.currentTimeMillis();
        double lat = loc.getLatitude();
        double lng = loc.getLongitude();
        if (lat == 0 && lng == 0) return;
        synchronized (queueLock) {
            if (lat == lastLat && lng == lastLng && now - lastBufferedAt < 1500L) return;
        }
        JSONObject point = new JSONObject();
        try {
            point.put("clientPointId", UUID.randomUUID().toString());
            point.put("lat", round(lat, 7));
            point.put("lng", round(lng, 7));
            point.put("recordedAt", isoUtc(now));
            if (loc.hasAccuracy()) point.put("accuracyM", round(loc.getAccuracy(), 1));
            if (loc.hasSpeed() && loc.getSpeed() >= 0) point.put("speedMps", round(loc.getSpeed(), 2));
            if (loc.hasBearing() && loc.getBearing() >= 0) point.put("heading", round(loc.getBearing(), 1));
        } catch (Exception e) {
            return;
        }
        int size;
        synchronized (queueLock) {
            while (queue.size() >= MAX_QUEUE) queue.remove(0);
            queue.add(point);
            lastLat = lat;
            lastLng = lng;
            lastBufferedAt = now;
            size = queue.size();
        }
        if (size >= 100 && worker != null) worker.post(this::uploadPending);
    }

    // ---------- 上报 ----------

    private void uploadPending() {
        if (!running || uploadBusy) return;
        List<JSONObject> batch;
        synchronized (queueLock) {
            if (queue.isEmpty()) return;
            int n = Math.min(200, queue.size());
            batch = new ArrayList<>(queue.subList(0, n));
        }
        uploadBusy = true;
        try {
            JSONArray points = new JSONArray();
            for (JSONObject p : batch) points.put(p);
            JSONObject payload = new JSONObject();
            payload.put("source", "gps");
            payload.put("points", points);
            HttpResult r = http("POST", API_TRACK, payload.toString());
            if (r.code == 401) {
                stopSelf();
                return;
            }
            if (r.code >= 200 && r.code < 300) {
                synchronized (queueLock) {
                    for (int i = 0; i < batch.size() && !queue.isEmpty(); i++) queue.remove(0);
                }
            }
            // 其他错误（断网/5xx/400）：保留队列下次重试，超上限自动丢弃最旧点
        } catch (Exception ignored) {
        } finally {
            uploadBusy = false;
        }
    }

    private void sendHeartbeat() {
        if (!running || heartbeatBusy) return;
        heartbeatBusy = true;
        try {
            HttpResult r = http("POST", API_HEARTBEAT, null);
            if (r.code == 401) {
                stopSelf();
            }
        } finally {
            heartbeatBusy = false;
        }
    }

    private static class HttpResult {
        final int code;
        final String body;

        HttpResult(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    private HttpResult http(String method, String path, String jsonBody) {
        HttpURLConnection conn = null;
        try {
            String cookie = CookieManager.getInstance().getCookie(baseUrl);
            if (cookie == null || cookie.isEmpty()) return new HttpResult(401, "");
            URL url = new URL(baseUrl + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(15000);
            conn.setUseCaches(false);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("Cookie", cookie);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Origin", baseUrl);
            conn.setRequestProperty("Referer", baseUrl + "/brisstore/courier/");
            if (!TextUtils.isEmpty(userAgent)) conn.setRequestProperty("User-Agent", userAgent);
            if (jsonBody != null) {
                byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                conn.setFixedLengthStreamingMode(bytes.length);
                OutputStream os = conn.getOutputStream();
                try {
                    os.write(bytes);
                } finally {
                    os.close();
                }
            } else if ("POST".equals(method)) {
                conn.setDoOutput(true);
                conn.setFixedLengthStreamingMode(0);
                conn.getOutputStream().close();
            }
            int code = conn.getResponseCode();
            InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            String body = is != null ? readAll(is) : "";
            return new HttpResult(code, body);
        } catch (Exception e) {
            return new HttpResult(-1, String.valueOf(e.getMessage()));
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static String readAll(InputStream is) {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) != -1) bos.write(buf, 0, n);
            return new String(bos.toByteArray(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        } finally {
            try {
                is.close();
            } catch (Exception ignored) {
            }
        }
    }

    private static double round(double v, int decimals) {
        double f = Math.pow(10, decimals);
        return Math.round(v * f) / f;
    }

    private static String isoUtc(long millis) {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US);
        fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
        return fmt.format(new Date(millis));
    }

    // ---------- 前台服务通知 ----------

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return;
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "后台位置共享", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("驾驶模式：App 切到后台或锁屏时继续向配单员同步位置");
            ch.setShowBadge(false);
            ch.enableLights(false);
            ch.enableVibration(false);
            nm.createNotificationChannel(ch);
        }
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) piFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, open, piFlags);
        long sec = Math.max(1L, Math.round(intervalMs / 1000.0));
        return new NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_location)
            .setContentTitle("BRIS 脚夫端正在后台共享位置")
            .setContentText("每 " + sec + " 秒同步一次，点击返回配送页面")
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build();
    }

    private void startInForeground() {
        Notification n = buildNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(this, NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } else {
            startForeground(NOTIF_ID, n);
        }
    }

    private void updateNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ID, buildNotification());
        } catch (Exception ignored) {
        }
    }

    private void acquireWakeLock() {
        try {
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
        } catch (Exception ignored) {
        }
    }

    // ---------- 生命周期 ----------

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // 用户从最近任务划掉应用：停止后台续传
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        running = false;
        mainHandler.removeCallbacksAndMessages(null);
        stopLocationUpdates();
        if (workerThread != null) {
            try {
                workerThread.quitSafely();
            } catch (Exception ignored) {
            }
        }
        if (wakeLock != null && wakeLock.isHeld()) {
            try {
                wakeLock.release();
            } catch (Exception ignored) {
            }
        }
        try {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}