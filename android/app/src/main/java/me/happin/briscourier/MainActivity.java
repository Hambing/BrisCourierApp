package me.happin.briscourier;

import android.graphics.Color;
import android.os.Bundle;
import android.webkit.WebView;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AlertDialog;
import androidx.core.view.WindowInsetsControllerCompat;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {

    /** 壳工程本地启动页（站点 / 界面选择），由 Capacitor 本地服务从 assets/public 提供 */
    private static final String LOCAL_PICKER_URL = "https://localhost/index.html?picker=1";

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