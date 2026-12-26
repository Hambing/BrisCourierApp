package me.happin.briscourier;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.TextUtils;
import android.webkit.CookieManager;
import android.webkit.WebView;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AlertDialog;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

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
    }

    @Override
    public void onPause() {
        super.onPause();
        // 即将退到后台：如果脚夫页已开启「实时位置共享」且会话有效，交给前台服务继续上报
        maybeStartLocationRelay();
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