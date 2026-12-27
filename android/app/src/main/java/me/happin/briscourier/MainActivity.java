package me.happin.briscourier;

import android.Manifest;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AlertDialog;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.getcapacitor.BridgeActivity;
import com.getcapacitor.WebViewListener;

import org.json.JSONObject;

public class MainActivity extends BridgeActivity {

    private static final int REQ_NATIVE_SCAN = 8802;
    private static volatile boolean scanPending = false;

    /** Cookie 镜像备份：WebView 的 Cookie 正常由 CookieManager 持久化，这里再按站点把网关授权 Cookie 备份到 SharedPreferences，
     *  应用升级/WebView 数据被清时在首次加载前回填，配合网关「按用户放行（Cookie 365 天）」实现一次授权长期免等待。 */
    private static final String PREFS_COOKIE_MIRROR = "bris_courier_cookie_mirror";
    private static final String[] KNOWN_COURIER_ORIGINS = new String[] {
        "https://bris.one2free.top",
        "https://bris.happin.me",
        "https://bris.ciggyrepublic01.com"
    };
    /** 网关 URL 受控按用户模式的 Cookie：访客 ID、放行票据、Bot 挑战票据、脚夫登录会话 */
    private static final String[] MIRROR_COOKIE_PREFIXES = new String[] {
        "__depoter_ua_vid=", "__depoter_ua_pass=", "__depoter_ua_", "__depoter_bot=", "bris_courier="
    };
    /** UA 追加标识，网关 UrlAccessMiddleware 据此识别脚夫端 App 并用专用等待授权页 */
    private static final String APP_UA_TOKEN = "BRIS-CourierApp";

    /**
     * 注入到脚夫页的原生扫码桥：把页面「扫码取货 / 扫码接单」入口（window.openScanModal）接管为
     * 原生 ScanActivity（CameraX + MLKit，带手电筒补光），识别结果仍交回页面 processScannedCode
     * 走原有取货/接单接口与语音播报。原生不可用（拒权限/异常）时自动退回页面自带 H5 扫码。
     */
    private static final String NATIVE_SCAN_BRIDGE_JS =
        "(function(){try{"
        + "var n=window.BrisNativeScan;"
        + "if(!n||typeof n.startScan!=='function')return 'no-native';"
        + "if(typeof window.openScanModal!=='function'||typeof window.processScannedCode!=='function')return 'no-page';"
        + "if(window.__brisNativeScanInstalled)return 'installed';"
        + "window.__brisNativeScanInstalled=true;"
        + "window.__brisOrigOpenScanModal=window.openScanModal;"
        + "var pending=null;"
        + "window.__brisNativeScanCallback=function(ok,code,reason){var r=pending;pending=null;if(r)r({ok:!!ok,code:code||'',reason:reason||''});};"
        + "function req(){return new Promise(function(resolve){pending=resolve;try{n.startScan();}catch(e){pending=null;resolve({ok:false,code:'',reason:'error'});}});}"
        + "function sleep(ms){return new Promise(function(r){setTimeout(r,ms);});}"
        + "window.openScanModal=function(){"
        + "if(window.__brisNativeScanRunning)return;"
        + "window.__brisNativeScanRunning=true;"
        + "(async function(){"
        + "var pickedAny=false,fallback=false;"
        + "try{"
        + "try{scanSessionPicked=new Set();scanLastText='';scanLastAt=0;scanPickLock=false;}catch(e){}"
        + "try{scanVoiceStop();scanVoiceWarmup();}catch(e){}"
        + "while(true){"
        + "var res=await req();"
        + "if(!res.ok){if(res.reason==='denied'||res.reason==='error'||res.reason==='unavailable')fallback=true;break;}"
        + "var before=scanSessionPicked.size;"
        + "try{await processScannedCode(res.code,false);}catch(e){}"
        + "var after=scanSessionPicked.size;"
        + "var el=document.getElementById('scanResult');"
        + "var msg=el?String(el.textContent||'').trim():'';"
        + "if(after>before){pickedAny=true;try{toast(msg||res.code);}catch(e){}await sleep(900);continue;}"
        + "try{window.alert(msg||('扫码未完成：'+res.code));}catch(e){}"
        + "break;"
        + "}"
        + "}catch(e){try{window.alert('扫码异常：'+((e&&e.message)||e));}catch(_){}"
        + "}finally{window.__brisNativeScanRunning=false;}"
        + "if(fallback){try{return window.__brisOrigOpenScanModal.call(window);}catch(e){}return;}"
        + "if(pickedAny){"
        + "try{await loadAll();renderApp();lastTaskSnapshot=taskSnapshot();scheduleRefresh();}catch(e){}"
        + "try{toast(rt('本次已扫 '+scanSessionPicked.size+' 包','本次已掃 '+scanSessionPicked.size+' 包','Scanned '+scanSessionPicked.size+' package(s)'));}catch(e){}"
        + "}"
        + "})();"
        + "};"
        + "return 'ok';"
        + "}catch(e){return 'err';}})()";

    /** 壳工程本地启动页（站点 / 界面选择），由 Capacitor 本地服务从 assets/public 提供 */
    private static final String LOCAL_PICKER_URL = "https://localhost/index.html?picker=1";

    /** 读取脚夫页 localStorage 里「实时位置共享」开关（键 bris_loc_share_on:<花名>，'1' 为开启） */
    private static final String JS_READ_LOC_SHARE =
        "(function(){try{for(var i=0;i<localStorage.length;i++){var k=localStorage.key(i);" +
        "if(k&&k.indexOf('bris_loc_share_on:')===0&&localStorage.getItem(k)==='1')return '1';}}catch(e){}return '0';})()";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // 品牌珊瑚红状态栏 + 白色图标
        try {
            getWindow().setStatusBarColor(Color.parseColor("#F36462"));
            WindowInsetsControllerCompat insets =
                new WindowInsetsControllerCompat(getWindow(), getWindow().getDecorView());
            insets.setAppearanceLightStatusBars(false);
        } catch (Exception ignored) {
        }

        // Android 13+ 后台位置共享需要显示常驻通知，进入时申请通知权限
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, new String[]{ Manifest.permission.POST_NOTIFICATIONS }, 9001);
            }
        } catch (Exception ignored) {
        }

        // 返回键：优先回退 WebView 历史；已在脚夫页首页时弹出「切换站点 / 退出」菜单
        // （本回调在插件回调之后注册，OnBackPressedDispatcher 后注册先分发，接管默认行为）
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                WebView webView = getBridge() != null ? getBridge().getWebView() : null;
                if (webView != null && webView.canGoBack()) {
                    webView.goBack();
                    return;
                }
                showRootMenu(webView);
            }
        });

        // WebView Cookie 持久化加固：接受 Cookie/第三方 Cookie、追加脚夫端 UA 标识、回填镜像 Cookie
        try {
            CookieManager cookieManager = CookieManager.getInstance();
            cookieManager.setAcceptCookie(true);
            WebView webView = getBridge() != null ? getBridge().getWebView() : null;
            if (webView != null) {
                cookieManager.setAcceptThirdPartyCookies(webView, true);
                applyCourierUserAgent(webView);
                restoreMirroredCookies();
            }
        } catch (Exception ignored) {
        }

        // 原生扫码桥：暴露 BrisNativeScan.startScan() 给页面，并在脚夫页加载完成后注入接管脚本
        try {
            if (getBridge() != null && getBridge().getWebView() != null) {
                getBridge().getWebView().addJavascriptInterface(new ScanBridge(), "BrisNativeScan");
                getBridge().addWebViewListener(new WebViewListener() {
                    @Override
                    public void onPageLoaded(WebView webView) {
                        injectNativeScanBridge(webView);
                        onCourierPageLoaded(webView);
                    }
                });
            }
        } catch (Exception ignored) {
        }
    }

    // ---------- Cookie 持久化 / UA 标识 ----------

    private String appVersionName() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return v == null ? "" : v;
        } catch (Exception e) {
            return "";
        }
    }

    private void applyCourierUserAgent(WebView webView) {
        try {
            if (webView == null) return;
            String ua = webView.getSettings().getUserAgentString();
            if (ua == null) ua = "";
            if (ua.contains(APP_UA_TOKEN)) return;
            String version = appVersionName();
            String token = APP_UA_TOKEN + (TextUtils.isEmpty(version) ? "" : "/" + version);
            webView.getSettings().setUserAgentString(ua + " " + token);
        } catch (Exception ignored) {
        }
    }

    private void flushCookies() {
        try {
            CookieManager.getInstance().flush();
        } catch (Exception ignored) {
        }
    }

    private static String originOf(String url) {
        try {
            if (TextUtils.isEmpty(url) || !url.startsWith("https://")) return null;
            Uri uri = Uri.parse(url);
            String host = uri.getHost();
            String authority = uri.getEncodedAuthority();
            if (host == null || "localhost".equals(host) || authority == null) return null;
            return uri.getScheme() + "://" + authority;
        } catch (Exception e) {
            return null;
        }
    }

    /** 脚夫页加载完成：立即落盘 Cookie，并把网关授权 Cookie 镜像到 SharedPreferences。 */
    private void onCourierPageLoaded(WebView webView) {
        try {
            if (webView == null) return;
            String url = webView.getUrl();
            if (TextUtils.isEmpty(url)) return;
            String origin = originOf(url);
            String path = Uri.parse(url).getPath();
            if (origin != null && path != null && path.startsWith("/brisstore/courier")) {
                mirrorCookies(origin);
            }
            flushCookies();
        } catch (Exception ignored) {
        }
    }

    private void mirrorCookies(String origin) {
        try {
            if (TextUtils.isEmpty(origin)) return;
            String all = CookieManager.getInstance().getCookie(origin);
            if (TextUtils.isEmpty(all)) return;
            StringBuilder keep = new StringBuilder();
            for (String part : all.split(";")) {
                String pair = part.trim();
                if (pair.isEmpty()) continue;
                for (String prefix : MIRROR_COOKIE_PREFIXES) {
                    if (pair.startsWith(prefix)) {
                        if (keep.length() > 0) keep.append("; ");
                        keep.append(pair);
                        break;
                    }
                }
            }
            if (keep.length() == 0) return;
            SharedPreferences sp = getSharedPreferences(PREFS_COOKIE_MIRROR, MODE_PRIVATE);
            sp.edit().putString(origin, keep.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** 把镜像 Cookie 回填进 CookieManager（已有同名 Cookie 时不覆盖，服务端是权威）；启动后与页面加载后各补一次。 */
    private void restoreMirroredCookies() {
        try {
            SharedPreferences sp = getSharedPreferences(PREFS_COOKIE_MIRROR, MODE_PRIVATE);
            CookieManager cm = CookieManager.getInstance();
            boolean changed = false;
            for (String origin : KNOWN_COURIER_ORIGINS) {
                String saved = sp.getString(origin, null);
                if (TextUtils.isEmpty(saved)) continue;
                String existing = cm.getCookie(origin);
                for (String part : saved.split(";")) {
                    String pair = part.trim();
                    int eq = pair.indexOf('=');
                    if (eq <= 0) continue;
                    String name = pair.substring(0, eq);
                    if (!TextUtils.isEmpty(existing) && existing.contains(name + "=")) continue;
                    cm.setCookie(origin, pair + "; Path=/; Secure");
                    changed = true;
                }
            }
            if (changed) cm.flush();
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        // 退后台前把 Cookie（含网关放行票据）落盘并镜像，避免进程被回收后丢授权
        try {
            WebView webView = getBridge() != null ? getBridge().getWebView() : null;
            if (webView != null) {
                String url = webView.getUrl();
                String origin = originOf(url);
                String path = url != null ? Uri.parse(url).getPath() : null;
                if (origin != null && path != null && path.startsWith("/brisstore/courier")) mirrorCookies(origin);
            }
        } catch (Exception ignored) {
        }
        flushCookies();
        // 即将退到后台：如果脚夫页已开启「实时位置共享」且会话有效，交给前台服务继续上报
        maybeStartLocationRelay();
    }

    @Override
    public void onStop() {
        super.onStop();
        flushCookies();
    }

    // ---------- 原生扫码 ----------

    public class ScanBridge {
        @JavascriptInterface
        public void startScan() {
            runOnUiThread(MainActivity.this::launchNativeScan);
        }
    }

    private void injectNativeScanBridge(WebView webView) {
        try {
            if (webView == null) return;
            String url = webView.getUrl();
            if (TextUtils.isEmpty(url) || !url.startsWith("https://")) return;
            String path = Uri.parse(url).getPath();
            if (path == null || !path.startsWith("/brisstore/courier")) return;
            webView.evaluateJavascript(NATIVE_SCAN_BRIDGE_JS, null);
        } catch (Exception ignored) {
        }
    }

    private void launchNativeScan() {
        if (isFinishing() || isDestroyed()) {
            deliverScanResult(false, "", "error");
            return;
        }
        if (scanPending) return;
        scanPending = true;
        try {
            startActivityForResult(new Intent(this, ScanActivity.class), REQ_NATIVE_SCAN);
        } catch (Exception e) {
            scanPending = false;
            deliverScanResult(false, "", "error");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_NATIVE_SCAN) return;
        scanPending = false;
        boolean ok = false;
        String code = "";
        String reason = "canceled";
        if (data != null && data.hasExtra(ScanActivity.EXTRA_OK)) {
            ok = data.getBooleanExtra(ScanActivity.EXTRA_OK, false);
            String c = data.getStringExtra(ScanActivity.EXTRA_CODE);
            String r = data.getStringExtra(ScanActivity.EXTRA_REASON);
            if (c != null) code = c;
            if (r != null) reason = r;
        }
        deliverScanResult(ok, code, reason);
    }

    private void deliverScanResult(boolean ok, String code, String reason) {
        try {
            WebView webView = getBridge() != null ? getBridge().getWebView() : null;
            if (webView == null) return;
            String js = "window.__brisNativeScanCallback && window.__brisNativeScanCallback("
                + (ok ? "true" : "false") + "," + JSONObject.quote(code) + "," + JSONObject.quote(reason) + ")";
            webView.evaluateJavascript(js, null);
        } catch (Exception ignored) {
        }
    }

    @Override
    public void onResume() {
        super.onResume();
        // 回到前台：停掉原生续传，由脚夫页 H5 恢复自行上报
        stopLocationRelay();
    }

    private void maybeStartLocationRelay() {
        try {
            if (getBridge() == null) return;
            WebView webView = getBridge().getWebView();
            if (webView == null) return;
            String url = webView.getUrl();
            if (TextUtils.isEmpty(url) || !url.startsWith("https://")) return;
            Uri uri = Uri.parse(url);
            String host = uri.getHost();
            String path = uri.getPath();
            if (host == null || "localhost".equals(host) || path == null || !path.startsWith("/brisstore/courier")) return;
            String authority = uri.getEncodedAuthority();
            if (authority == null) return;
            String origin = uri.getScheme() + "://" + authority;
            // 没有正式脚夫会话（未登录/已退出/被顶号）就不续传
            String cookie = CookieManager.getInstance().getCookie(origin);
            if (cookie == null || !cookie.contains("bris_courier=")) return;
            webView.evaluateJavascript(JS_READ_LOC_SHARE, value -> {
                if (value != null && value.contains("1")) {
                    startLocationRelay(origin);
                }
            });
        } catch (Exception ignored) {
        }
    }

    private void startLocationRelay(String origin) {
        if (isFinishing() || isDestroyed()) return;
        try {
            Intent i = new Intent(this, LocationRelayService.class).putExtra(LocationRelayService.EXTRA_BASE_URL, origin);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(i);
            } else {
                startService(i);
            }
        } catch (Exception ignored) {
        }
    }

    private void stopLocationRelay() {
        try {
            stopService(new Intent(this, LocationRelayService.class));
        } catch (Exception ignored) {
        }
    }

    private void showRootMenu(WebView webView) {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this)
            .setTitle("BRIS 脚夫端")
            .setMessage("切换站点或退出应用")
            .setPositiveButton("切换站点", (dialog, which) -> {
                if (webView != null) {
                    webView.loadUrl(LOCAL_PICKER_URL);
                }
            })
            .setNeutralButton("退出", (dialog, which) -> finish())
            .setNegativeButton("取消", null)
            .show();
    }
}