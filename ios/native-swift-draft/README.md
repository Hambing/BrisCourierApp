# iOS 原生桥草案（1.4.0，待 Mac/Xcode 编译验证）

本目录是 Android 1.4.0（P1–P5）对应的 iOS 原生实现草案。**在 Windows 环境下编写，未经过 Xcode 编译与真机验证**，请勿直接当作已完成交付给司机。

## 文件

- `CourierNativeHost.swift`：一个文件内自包含 iOS 原生宿主
  - `WKScriptMessageHandler("brisNative")` 承接 `window.BrisNativeTts / BrisNativeCamera / BrisNativeNav / BrisNativeQueue`
  - **P2** `AVSpeechSynthesizer` + `AVAudioSession(.playback + .voicePrompt + duckOthers)`，播完/取消回调页面 `__brisTtsFinish(id, ok)`
  - **P4** `UIImagePickerController(.camera, front/rear)` → 最长边 1600 JPEG 0.82 → base64 dataURL → `__brisNativeCameraCallback`
  - **P3** `CLLocationManager`（`allowsBackgroundLocationUpdates`）+ 路线投影 + 转向/到站/偏航播报；导航快照从 `UserDefaults["bris_nav_state"]` 读取
  - **P1** 30s 轮询 `/brisstore/api/courier/bundle` 识别新 `assigned` → `UNUserNotificationCenter` 本地通知 + 语音；25s `session/heartbeat`
  - **P5** `OfflineQueueStore`（JSON 文件队列，去重/上限 300/重试 60 次）按 Cookie 重放

## 在 Mac 上的集成步骤

1. Xcode 打开 `ios/App/App.xcworkspace`，把 `CourierNativeHost.swift` 拖进 `App` target（勾选 Copy if needed）。
2. 在 Capacitor 桥接控制器里拿到 `webView` 与控制器后调用：
   ```swift
   CourierNativeHost.shared.install(webView: webView, viewController: self)
   ```
   （Capacitor 6 默认桥接控制器是 `CAPBridgeViewController`，可在 `capacitorDidLoad()` 或 storyboard 自定义子类中调用；需要把 `Main.storyboard` 的控制器 Custom Class 改为该子类。）
3. 页面加载完成（`WKNavigationDelegate.webView(_:didFinish:)` 或 Capacitor 的 pageLoaded）时注入 Android 侧同一份 `NATIVE_ENHANCE_JS`（可把 `MainActivity.java` 里的字符串常量抽成共享 `bridges.js` 资源两边共用），并在进入后台/回到前台时调用 `startBackgroundGuard(...)` / `stopBackgroundGuard()`（参数：`baseURL / rider / lang / locShare / navActive / assigned`）。
4. 真机验收项（与 Android 相同）：退后台仍收到新单通知；锁屏导航有转向/到站/偏航播报；凭证页弹原生相机；飞行模式上报未送达后，联网自动补传。
5. 已知待办：
   - `WKWebView` 的 Cookie 在后台服务里通过 `WKWebsiteDataStore.httpCookieStore` 读取（草案已用信号量同步读取），需真机验证与网关 Cookie 的兼容性；
   - iOS 后台常驻不能像 Android 前台服务那样 30s 轮询，App Store 审核对后台定位用途审查严格，TestFlight 内部分发影响较小；
   - 相机回调写入哪个 `input.files` 目前 shim 固定写 `selfieFile`（草稿层面简化），集成时需按调用来源传 inputId。