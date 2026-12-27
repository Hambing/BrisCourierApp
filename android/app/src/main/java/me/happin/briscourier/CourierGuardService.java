package me.happin.briscourier;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.UUID;

/**
 * 后台守护服务（1.4.0，合并原 LocationRelayService 并扩展 P1/P3/P5）：
 * P1 会话保活 + 新单通知：25s 心跳、按 refreshSeconds 轮询 bundle，新派 assigned 订单 → 通知+语音。
 * P3 锁屏/后台导航续播：读取注入脚本写入的导航快照，原生定位投影沿程里程，播报转向/到站/偏航。
 * P1b 驾驶模式位置续传：位置共享开启时按 rules.location 间隔上报 track。
 * P5 弱网写队列：重放 SQLite 中镜像的幂等写请求。
 */
public class CourierGuardService extends Service {

    public static final String EXTRA_BASE_URL = "baseUrl";
    public static final String EXTRA_LOC_SHARE = "locShare";
    public static final String EXTRA_ASSIGNED = "assigned";
    public static final String EXTRA_LANG = "lang";
    public static final String EXTRA_RIDER = "rider";
    public static final String EXTRA_NAV_ACTIVE = "navActive";

    private static final String CHANNEL_FG = "bris_bg_service";
    private static final String CHANNEL_ORDERS = "bris_orders";
    private static final int NOTIF_FG = 4201;
    private static final int NOTIF_ORDER_BASE = 5200;
    private static final long HEARTBEAT_MS = 25000L;
    private static final int MAX_QUEUE = 300;
    private static final String API_BUNDLE = "/brisstore/api/courier/bundle";
    private static final String API_TRACK = "/brisstore/api/courier/location/track";
    private static final String API_HEARTBEAT = "/brisstore/api/courier/session/heartbeat";
    private static final String PREFS_GUARD = "bris_guard_state";
    private static final String PREFS_NAV = "bris_nav_state";

    private HandlerThread workerThread;
    private Handler worker;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<JSONObject> pointQueue = new ArrayList<>();
    private final Object queueLock = new Object();

    private String baseUrl = "";
    private String userAgent = "";
    private String lang = "zh-CN";
    private String rider = "";
    private volatile boolean running = false;
    private volatile boolean locShare = false;
    private volatile boolean locationEnabled = false;
    private volatile boolean navActive = false;
    private volatile long intervalMs = 15000L;
    private long refreshMs = 30000L;
    private long lastBufferedAt = 0;
    private double lastLat = Double.NaN, lastLng = Double.NaN;
    private boolean uploadBusy = false, heartbeatBusy = false, pollBusy = false, queueBusy = false;

    private LocationManager locationManager;
    private LocationListener locationListener;
    private PowerManager.WakeLock wakeLock;
    private boolean ticksScheduled = false;
    private TtsEngine tts;
    private int notifSeq = 0;

    private boolean navMuted = false;
    private double[] navX, navY, navCum;
    private double navLat0 = 0, navLng0 = 0;
    private double navTotal = 0;
    private final List<double[]> navSteps = new ArrayList<>();
    private final List<String> navStepText = new ArrayList<>();
    private int navNextStep = 0;
    private final List<double[]> navStops = new ArrayList<>();
    private final List<String> navStopLabel = new ArrayList<>();
    private int navNextStop = 0;
    private double navArriveRadius = 120;
    private double navAlong = -1;
    private int navSegHint = 0;
    private long offRouteSince = 0, lastOffRouteSpeak = 0;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannels();
        locationManager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bris:courierGuard");
            wakeLock.setReferenceCounted(false);
        }
        try {
            userAgent = WebSettings.getDefaultUserAgent(this);
        } catch (Exception ignored) {
        }
        tts = new TtsEngine(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || TextUtils.isEmpty(intent.getStringExtra(EXTRA_BASE_URL))) {
            stopSelf();
            return START_NOT_STICKY;
        }
        String base = intent.getStringExtra(EXTRA_BASE_URL);
        boolean firstStart = !running;
        baseUrl = base;
        locShare = intent.getBooleanExtra(EXTRA_LOC_SHARE, false);
        navActive = intent.getBooleanExtra(EXTRA_NAV_ACTIVE, false);
        String extraLang = intent.getStringExtra(EXTRA_LANG);
        if (!TextUtils.isEmpty(extraLang)) lang = extraLang;
        String extraRider = intent.getStringExtra(EXTRA_RIDER);
        if (!TextUtils.isEmpty(extraRider)) rider = extraRider;
        String assignedExtra = intent.getStringExtra(EXTRA_ASSIGNED);
        if (assignedExtra != null) saveAssigned(base, assignedExtra);
        if (!firstStart) return START_STICKY;

        running = true;
        locationEnabled = locShare;
        if (navActive) loadNavState();
        startInForeground();

        workerThread = new HandlerThread("bris-courier-guard");
        workerThread.start();
        worker = new Handler(workerThread.getLooper());
        worker.post(() -> {
            if (!running) return;
            pollBundle(true);
            if (!running) return;
            mainHandler.post(() -> {
                if (!running) return;
                if (locationEnabled || navActive) startLocationUpdates();
                scheduleTicks();
            });
            sendHeartbeat();
        });
        return START_STICKY;
    }

    private void scheduleTicks() {
        if (ticksScheduled) return;
        ticksScheduled = true;
        mainHandler.postDelayed(uploadTick, Math.min(intervalMs, 5000L));
        mainHandler.postDelayed(heartbeatTick, HEARTBEAT_MS);
        mainHandler.postDelayed(pollTick, refreshMs);
        mainHandler.postDelayed(queueTick, 6000L);
    }

    private final Runnable uploadTick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            if (locationEnabled && worker != null) worker.post(CourierGuardService.this::uploadPending);
            mainHandler.postDelayed(this, intervalMs);
        }
    };

    private final Runnable heartbeatTick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            if (worker != null) worker.post(CourierGuardService.this::sendHeartbeat);
            mainHandler.postDelayed(this, HEARTBEAT_MS);
        }
    };

    private final Runnable pollTick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            if (worker != null) worker.post(() -> pollBundle(false));
            mainHandler.postDelayed(this, refreshMs);
        }
    };

    private final Runnable queueTick = new Runnable() {
        @Override
        public void run() {
            if (!running) return;
            if (worker != null) worker.post(CourierGuardService.this::drainOfflineQueue);
            mainHandler.postDelayed(this, 8000L);
        }
    };

    // ---------- P1 轮询 bundle / 新单通知 ----------

    private void pollBundle(boolean initial) {
        if (!running || pollBusy) return;
        pollBusy = true;
        try {
            HttpResult r = http(baseUrl, "GET", API_BUNDLE, null);
            if (r.code == 401 || r.code == 403) {
                stopSelf();
                return;
            }
            if (r.code != 200 || r.body == null) return;
            JSONObject j = new JSONObject(r.body);
            if (!j.optBoolean("ok", true)) return;

            JSONObject cfg = j.optJSONObject("config");
            JSONObject rules = cfg != null ? cfg.optJSONObject("rules") : null;
            if (rules != null) {
                JSONObject courier = rules.optJSONObject("courier");
                long rs = courier != null ? courier.optLong("refreshSeconds", 30L) : 30L;
                rs = Math.max(10L, Math.min(300L, rs));
                if (rs * 1000L != refreshMs) {
                    refreshMs = rs * 1000L;
                    mainHandler.removeCallbacks(pollTick);
                    if (running) mainHandler.postDelayed(pollTick, refreshMs);
                }
                applyLocationRules(rules);
            }

            JSONObject ver = j.optJSONObject("verification");
            if (ver != null && !TextUtils.isEmpty(ver.optString("rider_name", ""))) {
                rider = ver.optString("rider_name", "");
            }
            if (TextUtils.isEmpty(rider)) return;

            JSONArray orders = j.optJSONArray("orders");
            Set<String> assigned = new HashSet<>();
            if (orders != null) {
                for (int i = 0; i < orders.length(); i++) {
                    JSONObject o = orders.optJSONObject(i);
                    if (o == null) continue;
                    String no = o.optString("order_no", o.optString("id", ""));
                    String st = o.optString("status", "");
                    String c = o.optString("courier", "");
                    if (!TextUtils.isEmpty(no) && "assigned".equals(st) && rider.equals(c)) assigned.add(no);
                }
            }
            Set<String> known = loadAssigned(baseUrl);
            if (known == null) {
                saveAssignedSet(baseUrl, assigned);
                return;
            }
            List<String> fresh = new ArrayList<>();
            for (String id : assigned) {
                if (!known.contains(id)) fresh.add(id);
            }
            if (!fresh.isEmpty()) {
                known.addAll(fresh);
                saveAssignedSet(baseUrl, known);
                notifyNewOrders(fresh);
            } else if (!assigned.equals(known)) {
                known.retainAll(assigned);
                known.addAll(assigned);
                saveAssignedSet(baseUrl, known);
            }
        } catch (Exception ignored) {
        } finally {
            pollBusy = false;
        }
    }

    private void notifyNewOrders(List<String> ids) {
        if (ids == null || ids.isEmpty()) return;
        try {
            Intent open = new Intent(this, MainActivity.class);
            open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) piFlags |= PendingIntent.FLAG_IMMUTABLE;
            PendingIntent pi = PendingIntent.getActivity(this, 0, open, piFlags);
            String title = tr("新订单提醒", "新訂單提醒", "New order");
            String joined = TextUtils.join(", ", ids);
            String body = tr(joined + " 已派给你，共 " + ids.size() + " 单，请打开 App 查看",
                joined + " 已派給你，共 " + ids.size() + " 單，請打開 App 查看",
                joined + " assigned · " + ids.size() + " order(s). Tap to open.");
            NotificationCompat.Builder b = new NotificationCompat.Builder(this, CHANNEL_ORDERS)
                .setSmallIcon(R.drawable.ic_stat_location)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(body))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setDefaults(NotificationCompat.DEFAULT_ALL)
                .setVibrate(new long[]{ 0, 300, 150, 300 })
                .setWhen(System.currentTimeMillis())
                .setShowWhen(true);
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NOTIF_ORDER_BASE + (notifSeq++ % 20), b.build());
        } catch (Exception ignored) {
        }
        speak(tr("你有新订单，共 " + ids.size() + " 单", "你有新訂單，共 " + ids.size() + " 單", "New order assigned. " + ids.size() + " order(s)."));
    }

    private Set<String> loadAssigned(String origin) {
        try {
            SharedPreferences sp = getSharedPreferences(PREFS_GUARD, MODE_PRIVATE);
            String s = sp.getString("assigned:" + origin, null);
            if (s == null) return null;
            Set<String> set = new HashSet<>();
            JSONArray arr = new JSONArray(s);
            for (int i = 0; i < arr.length(); i++) set.add(arr.optString(i));
            return set;
        } catch (Exception e) {
            return null;
        }
    }

    private void saveAssigned(String origin, String json) {
        try {
            JSONArray arr = new JSONArray(json);
            Set<String> set = new HashSet<>();
            for (int i = 0; i < arr.length(); i++) set.add(arr.optString(i));
            saveAssignedSet(origin, set);
        } catch (Exception ignored) {
        }
    }

    private void saveAssignedSet(String origin, Set<String> set) {
        try {
            JSONArray arr = new JSONArray();
            for (String s : set) arr.put(s);
            getSharedPreferences(PREFS_GUARD, MODE_PRIVATE).edit().putString("assigned:" + origin, arr.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    // ---------- 心跳 / 位置规则 ----------

    private void sendHeartbeat() {
        if (!running || heartbeatBusy) return;
        heartbeatBusy = true;
        try {
            HttpResult r = http(baseUrl, "POST", API_HEARTBEAT, null);
            if (r.code == 401) stopSelf();
        } finally {
            heartbeatBusy = false;
        }
    }

    private void applyLocationRules(JSONObject rules) {
        JSONObject loc = rules.optJSONObject("location");
        boolean enabled = loc != null && loc.optBoolean("enabled", false);
        if (!locShare || !enabled) {
            if (locationEnabled && !navActive) {
                locationEnabled = false;
                mainHandler.post(() -> {
                    if (!navActive) stopLocationUpdates();
                    updateFgNotification();
                });
            } else if (!locShare) {
                locationEnabled = false;
            }
            return;
        }
        long ms = loc != null ? loc.optLong("uploadIntervalMs", 15000L) : 15000L;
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
        if (changed) {
            mainHandler.removeCallbacks(uploadTick);
            if (running) mainHandler.postDelayed(uploadTick, intervalMs);
        }
    }

    private void uploadPending() {
        if (!running || uploadBusy) return;
        List<JSONObject> batch;
        synchronized (queueLock) {
            if (pointQueue.isEmpty()) return;
            int n = Math.min(200, pointQueue.size());
            batch = new ArrayList<>(pointQueue.subList(0, n));
        }
        uploadBusy = true;
        try {
            JSONArray points = new JSONArray();
            for (JSONObject p : batch) points.put(p);
            JSONObject payload = new JSONObject();
            payload.put("source", "gps");
            payload.put("points", points);
            HttpResult r = http(baseUrl, "POST", API_TRACK, payload.toString());
            if (r.code == 401) {
                stopSelf();
                return;
            }
            if (r.code >= 200 && r.code < 300) {
                synchronized (queueLock) {
                    for (int i = 0; i < batch.size() && !pointQueue.isEmpty(); i++) pointQueue.remove(0);
                }
            }
        } catch (Exception ignored) {
        } finally {
            uploadBusy = false;
        }
    }

    // ---------- P5 离线队列重放 ----------

    private void drainOfflineQueue() {
        if (!running || queueBusy) return;
        queueBusy = true;
        try {
            OfflineQueue q = OfflineQueue.get(this);
            for (OfflineQueue.Entry e : q.list(20)) {
                if (!running) break;
                HttpResult r = http(e.origin, "POST", e.path, e.body);
                if (r.code >= 200 && r.code < 300) {
                    q.remove(e.id);
                } else if (r.code == 401) {
                    stopSelf();
                    break;
                } else if (r.code >= 400 && r.code < 500 && r.code != 408 && r.code != 429) {
                    q.remove(e.id);
                } else {
                    q.bumpAttempt(e.id);
                    break;
                }
            }
        } catch (Exception ignored) {
        } finally {
            queueBusy = false;
        }
    }

    // ---------- 定位（位置共享 + 导航续播共用） ----------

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
            Location best = null;
            for (String p : providers) {
                if (!LocationManager.GPS_PROVIDER.equals(p) && !LocationManager.NETWORK_PROVIDER.equals(p)) continue;
                try {
                    Location l = locationManager.getLastKnownLocation(p);
                    if (l != null && (best == null || l.getTime() > best.getTime())) best = l;
                } catch (SecurityException ignored) {
                }
            }
            if (best != null && System.currentTimeMillis() - best.getTime() < 120000L) onFix(best);
            long minTime = navActive ? 1000L : Math.max(1000L, Math.min(intervalMs, 5000L));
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
        double lat = loc.getLatitude(), lng = loc.getLongitude();
        if (lat == 0 && lng == 0) return;
        if (locationEnabled) bufferTrackPoint(loc, now);
        if (navActive) navOnFix(lat, lng, now);
    }

    private void bufferTrackPoint(Location loc, long now) {
        double lat = loc.getLatitude(), lng = loc.getLongitude();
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
            while (pointQueue.size() >= MAX_QUEUE) pointQueue.remove(0);
            pointQueue.add(point);
            lastLat = lat;
            lastLng = lng;
            lastBufferedAt = now;
            size = pointQueue.size();
        }
        if (size >= 100 && worker != null) worker.post(this::uploadPending);
    }

    // ---------- P3 导航快照解析与后台续播 ----------

    private void loadNavState() {
        try {
            String s = getSharedPreferences(PREFS_NAV, MODE_PRIVATE).getString("json", null);
            if (TextUtils.isEmpty(s)) {
                navActive = false;
                return;
            }
            JSONObject j = new JSONObject(s);
            if (!j.optBoolean("active", false)) {
                navActive = false;
                return;
            }
            navMuted = j.optBoolean("muted", false);
            navArriveRadius = j.optDouble("arriveRadius", 120);
            if (navArriveRadius < 20 || navArriveRadius > 5000) navArriveRadius = 120;
            JSONArray coords = j.optJSONArray("coords");
            if (coords == null || coords.length() < 2) {
                navActive = false;
                return;
            }
            int n = coords.length();
            navX = new double[n];
            navY = new double[n];
            navCum = new double[n];
            JSONArray first = coords.optJSONArray(0);
            navLat0 = first.optDouble(0);
            navLng0 = first.optDouble(1);
            double cosLat = Math.cos(Math.toRadians(navLat0));
            for (int i = 0; i < n; i++) {
                JSONArray c = coords.optJSONArray(i);
                navX[i] = (c.optDouble(1) - navLng0) * 111320.0 * cosLat;
                navY[i] = (c.optDouble(0) - navLat0) * 110540.0;
                if (i > 0) navCum[i] = navCum[i - 1] + Math.hypot(navX[i] - navX[i - 1], navY[i] - navY[i - 1]);
            }
            navTotal = navCum[n - 1];
            navSteps.clear();
            navStepText.clear();
            JSONArray steps = j.optJSONArray("steps");
            if (steps != null) {
                for (int i = 0; i < steps.length(); i++) {
                    JSONObject st = steps.optJSONObject(i);
                    if (st == null) continue;
                    String txt = st.optString("text", "");
                    if (TextUtils.isEmpty(txt)) continue;
                    navSteps.add(new double[]{ st.optDouble("along", 0) });
                    navStepText.add(txt);
                }
            }
            navStops.clear();
            navStopLabel.clear();
            JSONArray stops = j.optJSONArray("stops");
            JSONArray stopAlong = j.optJSONArray("stopAlong");
            if (stops != null) {
                for (int i = 0; i < stops.length(); i++) {
                    JSONObject s2 = stops.optJSONObject(i);
                    if (s2 == null) continue;
                    double along = (stopAlong != null && i < stopAlong.length()) ? stopAlong.optDouble(i, -1) : -1;
                    navStops.add(new double[]{ s2.optDouble("lat", 0), s2.optDouble("lng", 0), along });
                    navStopLabel.add(s2.optString("label", ""));
                }
            }
            navNextStep = 0;
            navNextStop = 0;
            navAlong = -1;
            navSegHint = 0;
            offRouteSince = 0;
            lastOffRouteSpeak = 0;
        } catch (Exception e) {
            navActive = false;
        }
    }

    /** 投影到路线折线：返回 {along, lateralDist}，局部平面坐标计算 */
    private double[] navProject(double lat, double lng) {
        if (navX == null || navX.length < 2) return null;
        double cosLat = Math.cos(Math.toRadians(navLat0));
        double px = (lng - navLng0) * 111320.0 * cosLat;
        double py = (lat - navLat0) * 110540.0;
        int n = navX.length;
        double bestD2 = Double.MAX_VALUE, bestAlong = 0;
        int from = Math.max(0, navSegHint - 40), to = Math.min(n - 1, navSegHint + 40);
        for (int pass = 0; pass < 2; pass++) {
            int a = pass == 0 ? from : 0, b = pass == 0 ? to : n - 1;
            for (int i = a; i < b; i++) {
                double ax = navX[i], ay = navY[i];
                double dx = navX[i + 1] - ax, dy = navY[i + 1] - ay;
                double len2 = dx * dx + dy * dy;
                double t = len2 <= 0 ? 0 : ((px - ax) * dx + (py - ay) * dy) / len2;
                t = Math.max(0, Math.min(1, t));
                double qx = ax + dx * t, qy = ay + dy * t;
                double d2 = (px - qx) * (px - qx) + (py - qy) * (py - qy);
                if (d2 < bestD2) {
                    bestD2 = d2;
                    bestAlong = navCum[i] + Math.sqrt(len2) * t;
                    if (pass == 0) navSegHint = i;
                }
            }
            if (bestD2 < 90.0 * 90.0) break;
        }
        return new double[]{ bestAlong, Math.sqrt(bestD2) };
    }

    private void navOnFix(double lat, double lng, long now) {
        if (navX == null) return;
        double[] pr = navProject(lat, lng);
        if (pr == null) return;
        double along = pr[0], lateral = pr[1];
        navAlong = along;

        if (lateral > 90) {
            if (offRouteSince == 0) offRouteSince = now;
            else if (now - offRouteSince > 10000L && now - lastOffRouteSpeak > 60000L) {
                lastOffRouteSpeak = now;
                speak(tr("您已偏离路线，请返回路线", "您已偏離路線，請返回路線", "You are off route. Please return to the route."));
            }
        } else {
            offRouteSince = 0;
        }

        while (navNextStop < navStops.size()) {
            double[] st = navStops.get(navNextStop);
            double d = distMeters(lat, lng, st[0], st[1]);
            boolean passed = st[2] > 0 && along > st[2] + 100;
            if (d <= navArriveRadius || passed) {
                String label = navNextStop < navStopLabel.size() ? navStopLabel.get(navNextStop) : "";
                speak(tr("已到达 " + label, "已到達 " + label, "You have arrived at " + label));
                navNextStop++;
                return;
            }
            break;
        }

        for (int i = navNextStep; i < navSteps.size(); i++) {
            double rem = navSteps.get(i)[0] - along;
            if (rem < -80) {
                navNextStep = i + 1;
                continue;
            }
            if (rem <= 280) {
                speak(navStepText.get(i));
                navNextStep = i + 1;
            }
            break;
        }
    }

    private static double distMeters(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
            + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2)) * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 6371000.0 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    private String tr(String zh, String tw, String en) {
        if ("zh-TW".equals(lang)) return tw;
        if ("en-AU".equals(lang)) return en;
        return zh;
    }

    private void speak(String text) {
        if (TextUtils.isEmpty(text) || navMuted) return;
        try {
            tts.speak(text, lang, 1f, 1f, null);
        } catch (Exception ignored) {
        }
    }

    // ---------- HTTP（Cookie 复用 WebView 会话） ----------

    private static class HttpResult {
        final int code;
        final String body;

        HttpResult(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    private HttpResult http(String origin, String method, String path, String jsonBody) {
        HttpURLConnection conn = null;
        try {
            String cookie = CookieManager.getInstance().getCookie(origin);
            if (cookie == null || cookie.isEmpty()) return new HttpResult(401, "");
            URL url = new URL(origin + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod(method);
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(15000);
            conn.setUseCaches(false);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("Cookie", cookie);
            conn.setRequestProperty("Accept", "application/json");
            conn.setRequestProperty("Origin", origin);
            conn.setRequestProperty("Referer", origin + "/brisstore/courier/");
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

    // ---------- 通知 / 前台服务 ----------

    private void createChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            if (nm.getNotificationChannel(CHANNEL_FG) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_FG, "后台运行", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("保持脚夫登录会话、接收新订单提醒，驾驶模式下同步位置与导航播报");
                ch.setShowBadge(false);
                ch.enableLights(false);
                ch.enableVibration(false);
                nm.createNotificationChannel(ch);
            }
            if (nm.getNotificationChannel(CHANNEL_ORDERS) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ORDERS, "新订单提醒", NotificationManager.IMPORTANCE_HIGH);
                ch.setDescription("有新订单派给本人时响铃、震动并弹出通知");
                ch.enableLights(true);
                ch.enableVibration(true);
                ch.setVibrationPattern(new long[]{ 0, 300, 150, 300 });
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification buildFgNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) piFlags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, open, piFlags);
        String title, text;
        if (navActive) {
            title = tr("导航后台运行中", "導航背景運行中", "Navigation running in background");
            text = tr("锁屏也在播报转向与到站，点击返回导航", "鎖屏也在播報轉向與到站，點擊返回導航", "Turn guidance continues on lock screen. Tap to return");
        } else if (locationEnabled) {
            long sec = Math.max(1L, Math.round(intervalMs / 1000.0));
            title = tr("正在后台共享位置并接收新单", "正在背景分享位置並接收新單", "Sharing location & watching orders");
            text = tr("每 " + sec + " 秒同步一次位置，点击返回配送页面", "每 " + sec + " 秒同步一次位置，點擊返回配送頁面", "Syncing every " + sec + "s. Tap to return");
        } else {
            title = tr("后台保持登录并接收新单", "背景保持登入並接收新單", "Staying signed in, watching orders");
            text = tr("有新订单会立即响铃提醒，点击返回配送页面", "有新訂單會立即響鈴提醒，點擊返回配送頁面", "You will be alerted for new orders. Tap to return");
        }
        return new NotificationCompat.Builder(this, CHANNEL_FG)
            .setSmallIcon(R.drawable.ic_stat_location)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build();
    }

    private void startInForeground() {
        Notification n = buildFgNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
            if (locationEnabled || navActive) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION;
            ServiceCompat.startForeground(this, NOTIF_FG, n, type);
        } else {
            startForeground(NOTIF_FG, n);
        }
    }

    private void updateFgNotification() {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && running) nm.notify(NOTIF_FG, buildFgNotification());
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        running = false;
        mainHandler.removeCallbacksAndMessages(null);
        stopLocationUpdates();
        if (tts != null) {
            try {
                tts.shutdown();
            } catch (Exception ignored) {
            }
        }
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