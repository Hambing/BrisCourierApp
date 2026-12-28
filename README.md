# BRIS 脚夫端 App 壳（BrisCourierApp）

把 BRISStore 模块的脚夫 H5 页面封装成可安装的 **Android APK** 与 **iOS App**。外壳使用 Capacitor 6，远程加载服务端脚夫页面：**服务端发版后 App 内即时生效，壳不需要重新发版**。

- 加载入口：`<站点>/brisstore/courier/courier2.html`（品牌新版，默认）或 `courier.html`（经典深色）
- 预设站点：`https://bris.one2free.top`、`https://bris.happin.me`、`https://bris.ciggyrepublic01.com`，也支持自定义域名
- 包名 / Bundle ID：`me.happin.briscourier` ｜ 应用名：`BRIS 脚夫端` ｜ 当前版本：`1.6.1`（Android versionCode 9 / iOS build 10）

## 目录结构

| 路径 | 说明 |
|---|---|
| `www/index.html` | 壳的本地启动页：选择站点 + 界面主题（品牌新版 / 经典版），选中后记住并跳转远端脚夫页 |
| `capacitor.config.json` | Capacitor 配置：appId、appName、`server.allowNavigation`（限定 3 个站点域名及子域留在 App 内，其它链接如 wa.me / Google Maps 交系统浏览器） |
| `android/` | Android 原生工程（AndroidManifest 声明相机 / 定位 / 震动 / 前台服务权限；MainActivity 定制状态栏颜色、返回键菜单、Cookie 镜像与 1.4.0 原生桥注入；`CourierGuardService` 后台守护；`ScanActivity` 原生扫码；`CaptureActivity` 原生拍照；`TtsEngine` 原生语音；`OfflineQueue` 离线队列） |
| `ios/` | iOS 原生工程（build 8 起与 Android 原生能力对齐：`CourierBridgeViewController` 追加 UA、`CourierNativeHost` 桥/生命周期、`CourierBridgeJS` 注入脚本、`CourierCookieMirror` Cookie 镜像回填、`CourierScanViewController` 原生扫码、`CourierCameraViewController` 原生拍照、`CourierTts` 原生语音、`CourierGuard` 后台守护+导航续播+离线队列重放、`OfflineQueueStore` 持久化队列；Info.plist 已补相机 / 定位 / 相册权限文案、`UIBackgroundModes=location,audio`、`ITSAppUsesNonExemptEncryption=false`；对照清单见 `docs/IOS-NATIVE-PARITY-CHECKLIST.md`） |
| `scripts/test-native-scan-bridge.mjs` | 原生扫码桥回归测试（提取 MainActivity 注入脚本，模拟两包成功/取消/拒权限回退/失败提示），`npm run test:scan-bridge` |
| `scripts/test-native-bridges.mjs` | 1.4.0 注入增强桥回归测试（TTS 接管/onend、相机输入接管与回退、fetch 镜像入队、导航快照、退后台状态采集，33 项断言），`npm run test:bridges` |
| `docs/PLAN-1.4.0.md` | 1.4.0（P1–P5）落盘任务清单与验收项 |
| `scripts/test-ios-parity.mjs` | iOS 原生对齐静态核对（pbxproj/storyboard/Info.plist/注入 JS 语法与契约/守护常量/离线队列规则，257 项断言），`npm run test:ios-parity` |
| `android/keystore/`、`android/keystore.properties` | Android 发布签名证书与密码（**务必备份，丢失后无法覆盖升级，切勿外传**） |
| `assets/` | 图标 / 启动图源文件（来自脚夫端现有图标），`npx capacitor-assets generate` 生成各平台资源 |
| `scripts/build-android.ps1` | Windows 一键构建签名 Release APK 并归档到 `../artifacts/BrisCourierApp/<版本>/` |
| `scripts/test-launcher.mjs` | 启动页回归测试（jsdom 模拟选站点 → 点进入的点击链路），`node scripts/test-launcher.mjs` |
| `.github/workflows/ios-build.yml` | iOS 云构建（GitHub Actions macOS runner → Archive → Export IPA → TestFlight） |
| `../artifacts/BrisCourierApp/<版本>/` | 构建产物归档目录 |

## 工作原理

1. App 启动加载壳本地页面 `www/index.html`（Capacitor 本地服务 `https://localhost`）。
2. 首次启动：选择站点（3 个预设或自定义域名）与界面主题；写入 localStorage 后 `location.replace()` 跳到远端脚夫页。
3. 之后启动：显示 1.5 秒启动页自动进入；点「切换站点 / 更改设置」或按 Android 返回键（在脚夫页首页时）弹出菜单可重新选择站点或退出。
4. 脚夫页功能全部走标准 Web API，由系统 WebView 提供能力，Capacitor 负责权限请求：
   - 扫码取货 / 自拍核实 / 签收拍照：`getUserMedia` → Capacitor 自动请求相机权限（页面自带 BarcodeDetector 优先、ZXing 兜底）
   - 路线导航 / 实时位置共享：`navigator.geolocation` → 首次使用弹系统定位授权
   - 震动提示、语音播报（speechSynthesis）、全屏导航、MapLibre WebGL 均可用

## 原生能力增强 P1–P5（1.4.0 Android 已实现；iOS build 8 已对齐实现）

统一由 `CourierGuardService`（后台守护，`foregroundServiceType="location|dataSync"`）与注入脚本 `NATIVE_ENHANCE_JS` 实现，页面侧不改代码，原生不可用时回退 H5 原逻辑；详见 `docs/PLAN-1.4.0.md`。

- **P1 后台会话保活 + 新单通知**：App 退到后台（`onPause` 后 700ms 判非扫码/拍照页）且页面为 `/brisstore/courier/...`、存在 `bris_courier` Cookie 时启动前台服务（回前台 `onResume` 即停）。服务每 25s `session/heartbeat`，每 `rules.courier.refreshSeconds`（10–300s，默认 30s）GET `bundle`；按 H5 `checkNewOrders` 同规则识别新派 `assigned` 订单（基线 id 来自退后台时采集并持久化，首次只建基线不打扰）→ 高优先级通知（`bris_orders` 通道，响铃/震动/点击回 App）+ 原生语音提醒。位置共享开启时继续按 1.1.0 规则续传 `location/track`。
- **P2 原生语音播报**：`TtsEngine`（`TextToSpeech` + 导航用途 `AudioAttributes` + 瞬时 AudioFocus 压低音乐），zh-CN / zh-TW / en-AU 自动回退；注入脚本接管 `speechSynthesis.speak / cancel / getVoices`，播完回调 `onend`（被打断按结束回调，避免页面 `navAnnounceTexts` 卡住）。
- **P3 锁屏/后台导航续播（轻量版）**：注入脚本每 1.5s 在导航中生成快照（折线按 ~20m 抽稀、每步 `endAlong` 换算全程里程+播报文本、站点坐标/标签、`arriveRadius`、语言、静音）落盘 `bris_nav_state`；退后台时服务原生定位投影到路线：距下一步 ≤280m 播报该步文本（每步一次）、到站（≤ arriveRadius 或沿程越过 +100m）播报「已到达 xx」、偏航（>90m 持续 10s）播报提醒（60s 节流）。回前台停服务恢复 H5。整屏地图渲染仍在 H5（彻底版未做）。
- **P4 原生相机拍照**：`CaptureActivity`（CameraX 预览 + `ImageCapture`，前摄自拍/后摄凭证、闪光灯、常亮）；注入脚本接管 `selfieFile / proofFileCam / cashProofFileCam / undeliverPhotoFile` 的 `click()`，最多边 1600 / JPEG 82 转 dataURL → 页面构造 `File` 写入 `input.files` 并派发 `change`，走 H5 原上传/自拍核实；拒权限或异常回退系统文件选择，用户取消不回退；相册输入（`*Album`）仍走 H5。
- **P5 弱网写操作可靠队列**：注入脚本包装 `window.fetch`，仅当白名单幂等写请求（`order/undelivered`、`order/arrived`、`session/heartbeat`、`location/track`）网络异常/408/5xx 时镜像入 `OfflineQueue`（SQLite `bris_offline.db`，去重、上限 300、超限丢最旧；H5 自身重试逻辑不变）；后台服务每 8s 用 WebView Cookie 重放，2xx 删除、401 自停、永久 4xx 丢弃、其余下次重试。

## App 专用入口页（1.5.0）

App 请求的脚夫端地址与网页端分开：App 固定打开 `<站点>/brisstore/courier/app.html?theme=bris|classic`，网页端继续使用 `<站点>/brisstore/courier/courier.html`（`courier2.html` 也会回退到它），两边互不影响。

- 服务端 `app.html` 是 Courier 模块 `wwwroot/courier/` 下的独立真实文件（从 `courier.html` 派生），App 专属改动直接改它；网页端想跟随时再自行同步或改指向。
- 主题不再靠不同文件名：壳层把主题作为 `?theme=` 传入（品牌新版=`bris`，经典版=`classic`），`app.html` 头部脚本优先读 query 并写入 `localStorage.bris_courier_theme`，之后页面内主题切换照旧。
- 服务端 `sw.js` 缓存版本升至 `bris-courier-shell-3.5.1.0`，预缓存 `./app.html`，导航缓存按入口分开（`app.html` 单独缓存键），避免 App 页和网页入口离线缓存互相串页。
- 原生扫码桥、后台守护/定位、Cookie 镜像只按 `/brisstore/courier` 前缀生效，`app.html` 在该前缀下无需改动；老版本 APK 仍请求原地址也继续可用。

## 壳内「检查更新 / 重新安装」入口（1.6.0）

启动页（`www/index.html`）和选择页底部各有一个「检查更新 / 重新安装（打开浏览器）」按钮：点击后用**系统浏览器**打开当前站点的 `/brisapp` 安装页（Android APK / iOS 免费自签都在那里；iOS 的 OTA 与免费自签必须在 Safari 完成，不能在 WebView 内安装，所以这里只做跳转引导）。

- 跳转方式：先调原生接口——Android `window.BrisNativeApp.openExternal(url)`（`MainActivity.AppBridge`，仅允许 https，`Intent.ACTION_VIEW` 调系统浏览器）；iOS `webkit.messageHandlers.brisNative.postMessage({name:'app.openExternal', url})`（`CourierNativeHost` 处理，`UIApplication.shared.open` 拉起系统 Safari）；都不存在时退回 `window.open(url, '_system' / '_blank')`。
- 启动页点击检查更新会取消 1.5 秒自动进入定时器，避免跳转打架；未选站点时在选择页点击会给提示。
- 远端脚夫页的注入桥也提供 `window.BrisNativeApp.openExternal(url)`（iOS `CourierBridgeJS`）供页面后续使用。

## 网关 URL 受控授权（1.3.0，Android 已实现，需网关侧同步发布）

配合 Depoter.Gateway「URL 受控访问 → 按用户（AuthMode=user）」使用：三个站点在网关后台建规则（Host=站点域名，PathPrefix=`/brisstore`，认证方式=按用户）后，新装 App 首次打开会停在网关的脚夫端等待授权页，管理员放行后自动进入，Cookie 在本地长期保留（默认 365 天），之后直接进入。

- **UA 标识**：`MainActivity` 在 WebView 默认 UA 后追加 `BRIS-CourierApp/<版本>`；网关 `UrlAccessMiddleware` 据此（或脚夫端路径 `/brisstore/courier`）返回专用等待页 `url-access-courier.html`（大号参考码一键复制、司机姓名/工号提交、4 秒轮询自动进入）。
- **Cookie 接受策略**：启动时 `CookieManager.setAcceptCookie(true)` + `setAcceptThirdPartyCookies(webView, true)`，并在页面加载完成、`onPause`、`onStop` 时调用 `CookieManager.flush()` 立即落盘。
- **镜像备份/回填**：脚夫页加载完成及退后台时，把 `__depoter_ua_vid` / `__depoter_ua_pass` / `__depoter_bot` / `bris_courier` 等 Cookie 按站点镜像到 `SharedPreferences(bris_courier_cookie_mirror)`；启动时与加载后对三个已知站点回填缺失的同名 Cookie（已有不覆盖，服务端放行/撤销仍为权威）。应用覆盖升级或 WebView 数据被清理后也能凭镜像免重新等待（前提：网关放行未过期/未撤销）。
- **后台定位续传**：`LocationRelayService` 仍从 `CookieManager` 取 Cookie，镜像与落盘加固同样让后台续传在进程重建后拿到有效会话。

## 原生扫码（1.2.0，Android 已实现）

- 页面侧零改动：App 在脚夫页（`/brisstore/courier/...`）加载完成后注入桥接脚本，把页面「📷 扫码取货 / 扫码接单」入口（`window.openScanModal`）接管为原生扫码页 `ScanActivity`。
- 原生扫码页：CameraX 后置预览 + MLKit 条码识别（`com.google.mlkit:barcode-scanning` 自带离线模型，不依赖 Google Play 服务），识别 QR 码 / Code39（与页面一致）；底部大按钮开关手电筒补光，左上角「关闭」结束；全屏竖屏、常亮。
- 识别到包裹号后交回页面 `processScannedCode(code)`，仍走原有 `/api/courier/package/pickup` 取货/接单接口与语音播报、震动、清单刷新；成功一包后自动再次唤起原生扫码连续扫下一包（间隔约 0.9 秒留出播报）；扫到无效/重复包裹时弹出页面返回的提示并结束，由司机重新点扫码；点「关闭」结束并提示「本次已扫 N 包」。
- 回退：原生相机权限被拒或扫码页异常时，自动退回页面自带的 H5 扫码（BarcodeDetector / ZXing），不影响原有流程。
- 说明：仅 Android 侧有原生扫码页；iOS 需在 Mac 上另行补 Swift 版本（当前 iOS 仍用页面 H5 扫码）。APK 体积因 CameraX + MLKit 离线模型从 6.29 MB 增至 16.98 MB。

## 驾驶模式：后台持续定位（1.1.0，Android 已实现）

脚夫页 H5 本身在 App 切后台/锁屏后会被系统挂起，定位随之中断。1.1.0 起 Android 原生侧增加 `LocationRelayService`（`location` 类型前台服务）接力：

1. **触发条件**（缺一不可，三项都满足才会续传）：App 即将退到后台（`MainActivity.onPause`）；当前页面是 `<站点>/brisstore/courier/...`；脚夫会话有效（存在 `bris_courier` Cookie）；页面里「实时位置共享」开关已打开（`localStorage['bris_loc_share_on:<花名>'] === '1'`）。
2. **后台行为**：启动常驻通知「BRIS 脚夫端正在后台共享位置」，用系统定位（GPS + 网络定位，`PARTIAL_WAKE_LOCK` 防休眠断流）持续取点，按与 H5 相同的契约上报：
   - `POST /brisstore/api/courier/location/track`（`{source:'gps',points:[{clientPointId,lat,lng,recordedAt,accuracyM,speedMps,heading}]}`，与页面共用 Cookie 和会话）
   - 每 25 秒 `POST /brisstore/api/courier/session/heartbeat` 保活花名会话
   - 间隔取自 `config.rules.location.uploadIntervalMs`（夹在 3–15 秒，且不超过 `delivery.locationFreshSeconds/2`）；配置 `rules.location.enabled` 为 false 时服务自行停止；接口返回 401/403 即停（被顶号/退出）。
   - 断网时点先入内存队列（最多 300 个，超限丢最旧），恢复后重试补传。
3. **回到前台**：`MainActivity.onResume` 立即停掉服务，通知消失，由 H5 恢复自行上报，不会重复发点。
4. **从最近任务划掉 App**：`onTaskRemoved` 停止服务，不再后台上报。
5. **首次启动权限**：系统会申请「通知」权限（Android 13+，用于显示常驻通知）；定位权限已在脚夫页首次开启位置共享时申请。
6. **荣耀 / 华为等国产系统省电限制**：必须在系统里放行后台，否则服务会被「应用启动管理」杀掉。建议给司机装机时做一次：
   - 设置 → 应用 → 应用启动管理 → 找到「BRIS 脚夫端」→ 关闭「自动管理」→ 打开「允许自启动」「允许关联启动」「允许后台活动」；
   - 设置 → 电池 → 更多电池设置 → 打开「休眠时始终保持网络连接」；
   - 在多任务界面把「BRIS 脚夫端」卡片下拉/点锁，锁定后台；
   - 设置 → 应用 → 特殊访问权限 → 电池优化 → 改为「不允许优化」。
   - 判断是否生效：按 Home 键退到桌面/锁屏后，通知栏应保留「BRIS 脚夫端正在后台共享位置」常驻通知，且 1～2 分钟内后台调度的轨迹里能看到新点。

iOS 端：`Info.plist` 已补 `UIBackgroundModes=location` 与 `NSLocationAlwaysAndWhenInUseUsageDescription` 文案，但 iOS 的「始终允许」后台定位需要在真机上用 Xcode 构建验证（当前无 Mac 环境），且 WKWebView 后台 JS 被挂起的问题仍需在 Mac 上补原生定位续传（同 Android 思路），1.1.0 暂只同步配置与文案。

## Android 构建与分发

环境（本机已装好）：JDK 17 `D:\Android\openjdk\jdk-17.0.8.101-hotspot`、Android SDK `D:\Android\android-sdk`（platform 34、build-tools 34.0.0）。

一键构建（在 `BrisCourierApp` 目录）：

```powershell
powershell -ExecutionPolicy Bypass -File scripts\build-android.ps1
```

脚本做的事情：`npx cap sync android` → `gradlew assembleRelease` → 把 `android/app/build/outputs/apk/release/app-release.apk` 复制为 `..\artifacts\BrisCourierApp\<version>\BrisCourier-<version>.apk` → 用 `apksigner` 校验签名 → 输出 SHA-256 → **自动把 APK 与版本信息发布到 BrisApp 安装页**。

自动发布配置（`BrisApp` 模块需已部署并在模块 `settings.json` 配置 `Release:PublishToken`）：

```powershell
$env:BRISAPP_PUBLISH_URL='https://<站点>/brisapp/api/release'
$env:BRISAPP_PUBLISH_TOKEN='<PublishToken>'
powershell -ExecutionPolicy Bypass -File scripts\build-android.ps1
```

也支持 `scripts\publish.local.json`（已 gitignore，支持 `{"urls":["https://bris.happin.me/brisapp/api/release","https://bris.ciggyrepublic01.com/brisapp/api/release"],"token":"..."}` 或单个 `"url"`）或脚本参数 `-PublishUrl`（多个用 `;` 分隔；只写站点根地址也会自动补 `/brisapp/api/release`）/`-PublishToken`；加 `-NoPublish` 只构建归档不发布。更新说明读取 `release-notes/<version>.txt`（每行一条）。发布会逐个发往配置的全部站点，某个站点失败会继续发完其余站点并最终报错。发布成功后各站点安装页 `/brisapp` 立即显示新版本，无需重新打包 BrisApp 模块。**更新说明只写用户可感知的变化（如“优化了用户体验”），不要写架构、设计或实现细节。**

手工构建：

```powershell
$env:JAVA_HOME='D:\Android\openjdk\jdk-17.0.8.101-hotspot'
$env:ANDROID_HOME='D:\Android\android-sdk'
npx cap sync android
cd android; .\gradlew.bat assembleRelease
```

发版递增版本号：`android/app/build.gradle` 的 `versionCode`（每次 +1）与 `versionName`；同步改 `ios/App/App.xcodeproj/project.pbxproj` 的 `CURRENT_PROJECT_VERSION`、`MARKETING_VERSION` 和 `package.json` 的 `version`。

给司机安装的几种方式：

- **直接发 APK**：把 `BrisCourier-1.0.0.apk` 放网站/网盘/微信，司机下载安装（安卓会提示「允许安装未知来源应用」）。
- **Google Play 内部测试**：后台创建应用上传 AAB/APK，加测试人员邮箱，链接比侧载更省心（上架需 AAB，`gradlew bundleRelease`）。

## iOS 构建与分发（需要 macOS + Xcode + Apple Developer 账号）

1. 加入 Apple Developer Program（$99/年），在 App Store Connect 创建 App，Bundle ID 用 `me.happin.briscourier`。
2. 本地构建（任意 Mac）：

```bash
npm ci
npx cap sync ios
cd ios/App && pod install
open App.xcworkspace
```

在 Xcode 里选好 Team，`Product → Archive`；在 Organizer 里分发：

- **TestFlight（推荐）**：上传后填「测试信息」，生成公开链接发给司机；外部测试需过一轮轻量 Beta 审核（首次约 1～2 天）；每个构建 90 天过期，到期需重新上传。
- **Ad Hoc**：导出时选 Ad Hoc，司机设备 UDID 需提前登记（每类设备每年 100 台），装完即为正式版、不过期，适合司机设备固定的小团队。
- **App Store**：提交正式审核，过审后长期有效，周期约 1～2 周。

3. **不买 Mac 用云构建（GitHub Actions）**：把仓库推到 GitHub，配置 `.github/workflows/ios-build.yml` 里的 Secrets，在 Actions 页面手动触发即可产出 IPA 并上传 TestFlight；首次可先用 `distribution=unsigned` 免 Secrets 验证编译。完整步骤、Secrets 生成命令见 [`docs/IOS-GITHUB-BUILD.md`](docs/IOS-GITHUB-BUILD.md)。
   上传 TestFlight 成功后工作流会自动把版本/Build/TestFlight 链接发布到 BrisApp 模块（需额外 Secrets：`BRISAPP_PUBLISH_URL`、`BRISAPP_PUBLISH_TOKEN`，以及可选的 `IOS_TESTFLIGHT_URL` 公共链接；未配置发布地址/令牌时自动跳过，不影响 TestFlight 上传）。
   `distribution=unsigned` 还支持免费自签双发：配置 `BRISFREE_PUBLISH_URL` / `BRISFREE_PUBLISH_TOKEN`（BrisFreeSign 模块 `/brisfree/s/publish` 与 `Release:PublishToken`）后，未签名 IPA 自动上传并设为「当前发布 IPA」；再配 `BRISAPP_PUBLISH_URL` / `BRISAPP_PUBLISH_TOKEN` / `BRISAPP_FREESIGN_URL` 后自动把 BrisApp 安装页 iOS 卡片切到「免费自签安装 iOS 版」（详见 `docs/IOS-GITHUB-BUILD.md`）。

## 已确认的限制（1.0.0）

- **未接入原生扫码**：扫码取货使用页面内置的 BarcodeDetector / ZXing（WebView 内可用），暗光或低端机速度不如原生 MLKit。后续在 BRISStore 脚夫页增加 App 桥接后可接入 `@capacitor-mlkit/barcode-scanning`。
- **未接入推送通知**：脚夫页仍按 `rules.courier.refreshSeconds` 轮询刷新任务。
- **完全离线不可用**：页面自带 `sw.js` 缓存外壳，但业务接口需联网。
- 切换站点 / 主题通过返回键菜单或重开 App 后在启动页操作。
- **iOS（build 8）平台限制**：无硬件返回键，不实现 Android 的根菜单弹窗；后台常驻仅在「位置共享开启且系统已授权始终定位」或「导航进行中」时由后台定位保活，否则退后台后系统只给约 25~30 秒（`beginBackgroundTask`）后挂起，回前台自动恢复；通知需用户允许系统通知权限，拒绝则只有语音提醒。

## 版本记录

- **1.6.0（Android versionCode 8 / iOS build 9）**：启动页与选择页新增「检查更新 / 重新安装（打开浏览器）」，经原生桥（Android `BrisNativeApp.openExternal` / iOS `brisNative` 的 `app.openExternal`，`UIApplication.shared.open` 拉起系统 Safari）打开当前站点 `/brisapp` 安装页；`ios-build.yml` 的 `unsigned` 构建支持免费自签双发（未签名 IPA 上传 BrisFreeSign 设为当前发布 + 自动发布 BrisApp `status=freesign` 元数据）；`scripts/test-ios-parity.mjs` 增补相关断言（279 项）、`scripts/test-launcher.mjs` 增补检查更新用例。
- **1.5.0（iOS build 8：原生能力与 Android 对齐）**：iOS 新增 9 个 Swift 文件并接入 App target——`CourierBridgeViewController`（UA 追加 `BRIS-CourierApp/1.5.0`）、`CourierNativeHost`（`brisNative` 消息桥 + 注入 `CourierBridgeJS` + 前后台生命周期 + 通知权限/前台展示 + 前台 8s 队列重放）、`CourierBridgeJS`（与 Android 同一套扫码/增强/状态上报 JS 契约）、`CourierCookieMirror`（5 类 Cookie 镜像/回填 + 守护请求头）、`CourierScanViewController`（AVFoundation QR/Code39 + 手电筒）、`CourierCameraViewController`（前/后摄拍照，1600/0.82/base64 dataURL）、`CourierTts`（AVSpeechSynthesizer 三语回退）、`CourierGuard`（25s 心跳、bundle 轮询新单通知+语音、位置共享 track 上报、导航快照投影续播、离线队列重放、401/403 停）、`OfflineQueueStore`（JSON 持久化离线队列）；`Info.plist` 后台模式补 `audio`；新增 `scripts/test-ios-parity.mjs`（257 项断言）；GitHub Actions `unsigned` 构建通过，产物 `BrisCourier-ios-1.5.0-build8-unsigned.ipa`。
- **1.5.0**：App 请求独立脚夫端入口页 `<站点>/brisstore/courier/app.html?theme=bris|classic`，不再与网页端共用 `courier.html`/`courier2.html`；启动页 `buildUrl` 与回归测试断言同步更新；版本升至 1.5.0（versionCode 7 / iOS build 7）。
- **1.4.0**：原生能力增强 P1–P5。`LocationRelayService` 合并升级为 `CourierGuardService`（`location|dataSync` 前台服务）：后台会话保活心跳 + 按 `refreshSeconds` 轮询 `bundle` 识别新派订单 → 高优先级通知 + 语音（P1）；`TtsEngine` 原生 TTS 接管 `speechSynthesis`（P2）；导航快照 + 原生定位投影的锁屏/后台转向、到站、偏航播报（P3，轻量版）；`CaptureActivity` 原生拍照接管四个拍照输入（P4）；SQLite 离线队列镜像重放幂等写请求（P5）。新增权限 `FOREGROUND_SERVICE_DATA_SYNC`、`CaptureActivity` 组件声明；新增 `scripts/test-native-bridges.mjs`（33 项断言）；iOS 侧更新版本到 1.4.0（build 6）并附 `ios/native-swift-draft/` Swift 草案（未编译，待 Mac 验证）。
- **1.3.0**：网关 URL 受控「按用户」授权适配。UA 追加 `BRIS-CourierApp/<版本>` 让网关返回脚夫端专用等待页；WebView 接受 Cookie/第三方 Cookie、加载完成与退后台时 `CookieManager.flush()`；网关键 Cookie 按站点镜像到 SharedPreferences 并在启动/加载后回填（已有不覆盖）；iOS 工程版本同步升至 1.3.0（build 5），版本升至 1.3.0（versionCode 5）。
- **1.2.0**：Android 原生扫码。新增 `ScanActivity`（CameraX + MLKit 离线条码识别，QR/Code39，手电筒补光）与 `MainActivity` 内的 `BrisNativeScan` JS 桥（页面加载后注入，接管 `openScanModal`，结果回传页面 `processScannedCode` 走原取货/接单接口与语音），连续扫码、失败提示、拒权限自动退回 H5 扫码；新增 `scripts/test-native-scan-bridge.mjs` 回归测试；版本升至 1.2.0（versionCode 4 / iOS build 4，iOS 原生扫码页待 Mac 环境补充）。
- **1.1.0**：驾驶模式后台持续定位。Android 新增 `LocationRelayService`（`location` 前台服务，`FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_LOCATION` / `POST_NOTIFICATIONS` 权限，`foregroundServiceType="location"`，常驻通知），App 退到后台且位置共享开启时接手 GPS/网络定位并按 H5 同契约续传轨迹与心跳，回前台即停、避免重复；`MainActivity` 增加 `onPause/onResume` 判定、通知权限申请；`Android 13+` 通知权限。iOS `Info.plist` 补 `UIBackgroundModes=location` 与始终定位说明文案；版本升至 1.1.0（versionCode 3 / iOS build 3）。
- **1.0.1**：修复启动页点「进入脚夫端」「切换站点」没有反应——按钮原先用内联 `onclick` 调用闭包内的函数，导致 `ReferenceError`；改为在 `boot()` 里用 `onclick` 属性绑定，补「正在进入…」按钮反馈与地址无效提示、切换站点时补渲染站点卡片/主题预选。新增 `scripts/test-launcher.mjs` 回归测试。
- **1.0.0**：首个壳版本。站点选择启动页、三站点白名单、courier2 / courier 双界面入口、Android 相机/定位/震动权限与返回键站点切换菜单、品牌图标与启动图、签名 Release APK、iOS 工程与 TestFlight 云构建配置。