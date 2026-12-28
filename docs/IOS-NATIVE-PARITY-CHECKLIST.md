# iOS 原生能力对齐 Android 实施清单（1.5.0 build 8）

> 目标：iOS 端补齐 Android 1.2.0～1.5.0 的全部原生实现，与 Android 保持同一套 JS 契约 / 接口 / 行为；完成后先逐项核对，再用 GitHub Actions 编译验证并产出未签名 IPA（供全能签签名）。

## 一、Android 现状基线（对照来源）

| # | 能力 | Android 实现位置 |
| --- | --- | --- |
| A1 | UA 追加 `BRIS-CourierApp/<版本>`（网关识别 App 走专用等待授权页） | `MainActivity.applyCourierUserAgent`（网关判定 `UrlAccessMiddleware.cs:606` 仅看 UA 含 `BRIS-CourierApp`） |
| A2 | Cookie 持久化加固：接受 Cookie、退后台 flush、按站点镜像 `__depoter_ua_vid/__depoter_ua_pass/__depoter_ua_/__depoter_bot/bris_courier` 并在启动回填（已有不覆盖） | `MainActivity.mirrorCookies / restoreMirroredCookies / flushCookies` |
| A3 | 原生扫码：CameraX + MLKit 离线条码（QR、Code39）、手电筒补光、连续扫、拒权限回退 H5 | `ScanActivity` + `MainActivity.NATIVE_SCAN_BRIDGE_JS` + `ScanBridge` |
| A4 | 原生相机（P4）：前摄自拍 / 后摄拍照，最长边 1600、JPEG 82、base64 dataURL 回填 `input.files` 并派发 change，拒权限回退系统选择 | `CaptureActivity` + `CameraBridge` + `NATIVE_ENHANCE_JS` 相机段 |
| A5 | 原生 TTS（P2）：接管 `speechSynthesis`，语言 zh-CN / zh-TW / en-AU 逐级回退，播完回调 `__brisTtsFinish(id, ok)`，cancel 也回调 | `TtsEngine` + `TtsBridge` + `NATIVE_ENHANCE_JS` TTS 段 |
| A6 | 导航快照同步（P3）：每 1.5s 抽稀路线/步骤/站点/到达半径/语言/静音变化才 `BrisNativeNav.syncState` | `NATIVE_ENHANCE_JS` 导航段 + `NavBridge`（存 `bris_nav_state`） |
| A7 | 后台守护（P1/P3/P1b/P5）：退后台启动服务；25s 心跳、按 `rules.courier.refreshSeconds`（10~300s）轮询 `bundle` 新 `assigned` 单 → 本地通知 + 语音；位置共享时按 `rules.location.uploadIntervalMs`（3000~15000ms，结合 `delivery.locationFreshSeconds`）上报 `location/track`（批量≤200、缓冲上限300、同点1.5s去重）；导航快照投影播报转向/到站/偏航；8s 重放离线队列；401/403 停守护；回前台停守护 | `CourierGuardService` + `MainActivity.maybeStartGuard/startGuard/JS_COLLECT_STATE` |
| A8 | 离线队列（P5）：包装 `window.fetch`，把 `POST /brisstore/api/courier/(order/undelivered|order/arrived|session/heartbeat|location/track)` 网络异常或 5xx/408 镜像入队；去重、上限 300、attempts>60 丢弃；重放 2xx 删、4xx(除408/429) 删、401 停、其余 attempts+1 并中断本轮 | `OfflineQueue` + `QueueBridge` + `NATIVE_ENHANCE_JS` 队列段 + `CourierGuardService.drainOfflineQueue` |
| A9 | 通知：启动申请通知权限；新单本地通知（高优先级/响铃）+ 语音 | `MainActivity.onCreate` POST_NOTIFICATIONS + `CourierGuardService.notifyNewOrders` |
| A10 | 返回键：WebView goBack，否则根菜单（切换站点 / 退出） | `MainActivity` OnBackPressedCallback + `showRootMenu` |
| A11 | 权限声明 | `AndroidManifest.xml`（相机、定位、通知、前台服务） |

## 二、iOS 实施方案（文件 → 对应能力）

| iOS 文件（`ios/App/App/`） | 实现内容 | 对应 |
| --- | --- | --- |
| `CourierBridgeViewController.swift` | 继承 `CAPBridgeViewController`；重写 `webViewConfiguration(for:)` 注入 UA `applicationNameForUserAgent` 追加 `BRIS-CourierApp/<CFBundleShortVersionString>`；`capacitorDidLoad` 里调用 `CourierNativeHost.shared.attach`；Main.storyboard 指定该类 | A1 |
| `CourierCookieMirror.swift` | WKHTTPCookieStore 读取/写入：按 origin 镜像 5 类 Cookie 前缀到 UserDefaults；启动/回前台回填缺失 Cookie（不覆盖已有，补齐 domain/path/secure/expires）；提供 `header(for:)` 给守护 HTTP 用；origin 解析（https、非 localhost、含端口） | A2 |
| `CourierBridgeJS.swift` | 内嵌三段 JS：iOS 原生桥 shim（`BrisNativeScan/Tts/Camera/Nav/Queue` → `webkit.messageHandlers.brisNative.postMessage`）；扫码桥段（与 Android `NATIVE_SCAN_BRIDGE_JS` 同逻辑）；增强桥段（与 Android `NATIVE_ENHANCE_JS` 同逻辑，TTS 段不依赖 WKWebView 自带 `speechSynthesis`，相机段元素未就绪 500ms 重试）；状态上报（`state.report`，字段同 `JS_COLLECT_STATE`，页面可见性变化/隐藏/每 10s 上报）与 `page.loaded`；另含 `JS_COLLECT_STATE` 兜底脚本 | A3–A8 |
| `CourierNativeHost.swift` | `WKScriptMessageHandler("brisNative")` 分发：`scan.start` / `tts.speak` / `tts.stop` / `camera.capture` / `nav.syncState` / `queue.enqueue` / `state.report` / `page.loaded`；注入 `WKUserScript`（`documentEnd`、仅主帧、仅 `https` 且路径以 `/brisstore/courier` 开头）；`UIImagePickerController` 原生相机（前/后摄、权限拒绝返回 denied、取消 canceled、压缩 1600/0.82/base64）；前后台生命周期：退后台 0.7s 后采集状态并启动守护、回前台停守护；启动申请通知权限、设置前台通知展示；前台每 8s 重放离线队列 | A3–A9 |
| `CourierTts.swift` | `AVSpeechSynthesizer` 封装：语言解析与回退（en-AU→en-GB→en-US；zh-TW/HK/Hant→zh-TW→zh-CN→en-US）、语速/音量限幅、`AVAudioSession(.playback, .voicePrompt, .duckOthers)`、按 utterance 实例追踪回调（`__brisTtsFinish(id, ok)`）、`stop()` 全部按 ok 回调、`speakBackground` 无回调版；前台与守护各一个实例（与 Android 两个 TtsEngine 一致） | A5, A7 |
| `CourierScanViewController.swift` | `AVCaptureSession` + `AVCaptureMetadataOutput`（QR、Code39）+ 预览层 + 手电筒开关 + 关闭按钮；识别到非空条码即返回 `(true, code, "")`；权限拒绝 `denied`、无相机 `unavailable`、会话失败 `error`、关闭 `canceled`；回调 `__brisNativeScanCallback` | A3 |
| `OfflineQueueStore.swift` | JSON 文件持久化（Application Support），串行锁：入队去重（origin+path+body）、上限 300、按 id 升序取、删除、attempts+1 且 >60 丢弃、count | A8 |
| `CourierGuard.swift` | 后台守护：串行队列 + 定时器（心跳 25s、bundle 轮询 10~300s、位置上传 3~15s、队列重放 8s）；`CLLocationManager`（`allowsBackgroundLocationUpdates`、`pausesLocationUpdatesAutomatically=false`、1s 导航/≤5s 共享定位）；bundle 新单比对（`bris_guard_assigned:<origin>` 持久化）→ `UNUserNotificationCenter` 本地通知 + 语音；track 点缓冲/批量上传字段与 Android 一致（clientPointId、lat/lng 7 位、recordedAt ISO UTC 毫秒、accuracyM、speedMps、heading）；导航快照解析 + 折线投影 + 偏航 10s/60s + 到站 + 转向 280m/-80m；离线队列重放语义同 Android；401/403 停守护；回前台停；无定位后台时用 `beginBackgroundTask` 争取 ~25s 完成一轮后交由系统（iOS 平台限制） | A7, A8, A9 |
| `Info.plist` | `UIBackgroundModes` 增补 `audio`（后台导航/新单语音） | A7, A9 |
| `project.pbxproj` | 8 个 Swift 文件加入 App target Sources；`CURRENT_PROJECT_VERSION` 7→8（Debug/Release） | 构建 |
| `Main.storyboard` | 控制器 customClass 改为 `CourierBridgeViewController`（module App） | A1 |
| 清理 `ios/native-swift-draft/` | 草案已被正式实现替代，删除避免误导 | — |

## 三、iOS 平台客观差异（如实记录，非遗漏）

- **A10 返回键**：iOS 无硬件返回键，不实现 Android 的根菜单弹窗；站点切换仍由启动页/页面菜单提供。
- **A7 后台常驻**：Android 是前台服务常驻；iOS 仅当「位置共享开启且已授权始终定位」或「导航进行中」时依靠后台定位保活持续轮询/心跳/上报；否则退后台后系统会挂起 App（仅用 `beginBackgroundTask` 争取约 25~30 秒处理后挂起），回前台自动恢复并补跑一次离线队列。
- **A9 通知权限**：iOS 首次启动弹系统通知授权；用户拒绝则仅语音/无通知，无 Android 13+ 的运行时权限申请流程差异。
- **A2 Cookie**：iOS 用 WKHTTPCookieStore 自带持久化 + 镜像回填；WKWebView 的 ITP 策略仍由系统控制。

## 四、核对清单（代码写完先核对，再推 GitHub 编译）

- [x] iOS target 含 8 个新 Swift 文件（pbxproj Sources 校验），storyboard 指向 `CourierBridgeViewController`
- [x] UA token 追加逻辑存在且用 `CFBundleShortVersionString`；网关判断 `BRIS-CourierApp`
- [x] Cookie 镜像前缀 5 项与已知站点 3 个与 Android 一致；回填不覆盖已有；退后台/页面加载触发镜像
- [x] 扫码：条码类型 QR + Code39、手电筒、取消/拒绝/无相机/失败原因字符串与 Android 一致（denied/error/unavailable/canceled）
- [x] 相机：模式 selfie/photo、前/后摄、压缩 1600/0.82/jpeg base64；回调名 `__brisNativeCameraCallback`
- [x] TTS：接管 speechSynthesis、`__brisTtsFinish(id, ok)`、语言回退、stop 回调 ok
- [x] JS 契约：`BrisNativeScan.startScan`、`BrisNativeTts.speak/stop`、`BrisNativeCamera.capture`、`BrisNativeNav.syncState`、`BrisNativeQueue.enqueue`；扫码/增强桥与 Android 逻辑一致（含 WRITE_RE 四条路径、CAP_MODES 四个 input、导航抽稀/1.5s 同步）
- [x] 守护：心跳 25s、轮询 refreshSeconds 10~300、上传间隔 3000~15000 + locationFreshSeconds*500、缓冲 300/批量 200、同点 1.5s 去重、字段名一致；401/403 停止
- [x] 通知标题/正文/语音三语与 Android 一致；`UNUserNotificationCenter` 前台展示
- [x] 离线队列：四条写请求、去重、上限 300、attempts>60、重放状态码规则（2xx 删、4xx 除 408/429 删、401 停、其余 bump 中断）
- [x] 导航：偏航 90m/10s/60s、到站 arriveRadius 20~5000 默认 120 或沿程过站 +100、转向 ≤280m 播报且 <-80m 跳过
- [x] Info.plist：相机/相册/定位文案、UIBackgroundModes location+audio、Info.plist 版本/build 正确（1.5.0 / 8）
- [x] 已有回归脚本 `npm run test:launcher / test:scan-bridge / test:bridges` 全过 + 新增 iOS 结构核对脚本通过
- [x] `npx cap sync ios` 后 CI 校验 Web 资源 app.html + v1.5.0 通过
- [x] GitHub Actions `unsigned` 构建绿 → 下载 IPA 解包核对 Swift 代码/Info.plist/版本 → 归档 artifacts → 交付
## 五、核对结果（已完成）

- 本地静态核对：`node scripts/test-ios-parity.mjs` 257 项断言全部通过；`test-launcher` / `test-native-scan-bridge`（11 项）/ `test-native-bridges`（33 项）全部通过。
- GitHub Actions `iOS Build` → `distribution=unsigned`：run `52250664877`（commit `029fedd`）全绿；首次 run `52250038867` 暴露 1 处 iOS 13 兼容错误（`CLLocationManager.authorizationStatus` 实例属性为 iOS 14+），已改为 `#available(iOS 14, *)` 分支 + `CLLocationManager.authorizationStatus()` 后通过。
- 产物：`artifacts/BrisCourierApp/1.5.0/BrisCourier-ios-1.5.0-build8-unsigned.ipa`。
- IPA 解包核对：`Info.plist` 为 `me.happin.briscourier` / 1.5.0 / build 8 / `UIBackgroundModes=[location, audio]` / 相机与定位文案齐全；`Main.storyboardc` 指向 `CourierBridgeViewController`；二进制含 `BRIS-CourierApp`、`brisNative`、全部 Courier 类与扫码/相机/守护中文文案、三条守护 API 路径、`__brisNativeScanCallback` / `__brisNativeCameraCallback` / `__brisTtsFinish`、`messageHandlers.brisNative`、`data:image/jpeg;base64,`、`applicationNameForUserAgent`；`public/index.html` 含 `app.html` 与 `v1.5.0`。
- 说明：iOS 真机行为（扫码、相机、TTS、后台定位/通知）需用全能签签名后在 iPhone 上实测；本环境无 iOS 设备/模拟器，仅完成编译与产物结构核对。