# BRIS 脚夫端 App 壳（BrisCourierApp）

把 BRISStore 模块的脚夫 H5 页面封装成可安装的 **Android APK** 与 **iOS App**。外壳使用 Capacitor 6，远程加载服务端脚夫页面：**服务端发版后 App 内即时生效，壳不需要重新发版**。

- 加载入口：`<站点>/brisstore/courier/courier2.html`（品牌新版，默认）或 `courier.html`（经典深色）
- 预设站点：`https://bris.one2free.top`、`https://bris.happin.me`、`https://bris.ciggyrepublic01.com`，也支持自定义域名
- 包名 / Bundle ID：`me.happin.briscourier` ｜ 应用名：`BRIS 脚夫端` ｜ 当前版本：`1.0.1`

## 目录结构

| 路径 | 说明 |
|---|---|
| `www/index.html` | 壳的本地启动页：选择站点 + 界面主题（品牌新版 / 经典版），选中后记住并跳转远端脚夫页 |
| `capacitor.config.json` | Capacitor 配置：appId、appName、`server.allowNavigation`（限定 3 个站点域名及子域留在 App 内，其它链接如 wa.me / Google Maps 交系统浏览器） |
| `android/` | Android 原生工程（已在 AndroidManifest 声明相机 / 定位 / 震动权限；MainActivity 定制状态栏颜色与返回键菜单） |
| `android/keystore/`、`android/keystore.properties` | Android 发布签名证书与密码（**务必备份，丢失后无法覆盖升级，切勿外传**） |
| `ios/` | iOS 原生工程（Info.plist 已补相机 / 定位 / 相册权限文案，`ITSAppUsesNonExemptEncryption=false`） |
| `assets/` | 图标 / 启动图源文件（来自脚夫端现有图标），`npx capacitor-assets generate` 生成各平台资源 |
| `scripts/build-android.ps1` | Windows 一键构建签名 Release APK 并归档到 `../artifacts/BrisCourierApp/<版本>/` |
| `scripts/test-launcher.mjs` | 启动页回归测试（jsdom 模拟选站点 → 点进入的点击链路），`node scripts/test-launcher.mjs` |
| `.github/workflows/ios-testflight.yml` | iOS 云构建（GitHub Actions macOS runner → Archive → Export IPA → TestFlight） |
| `../artifacts/BrisCourierApp/<版本>/` | 构建产物归档目录 |

## 工作原理

1. App 启动加载壳本地页面 `www/index.html`（Capacitor 本地服务 `https://localhost`）。
2. 首次启动：选择站点（3 个预设或自定义域名）与界面主题；写入 localStorage 后 `location.replace()` 跳到远端脚夫页。
3. 之后启动：显示 1.5 秒启动页自动进入；点「切换站点 / 更改设置」或按 Android 返回键（在脚夫页首页时）弹出菜单可重新选择站点或退出。
4. 脚夫页功能全部走标准 Web API，由系统 WebView 提供能力，Capacitor 负责权限请求：
   - 扫码取货 / 自拍核实 / 签收拍照：`getUserMedia` → Capacitor 自动请求相机权限（页面自带 BarcodeDetector 优先、ZXing 兜底）
   - 路线导航 / 实时位置共享：`navigator.geolocation` → 首次使用弹系统定位授权
   - 震动提示、语音播报（speechSynthesis）、全屏导航、MapLibre WebGL 均可用

## Android 构建与分发

环境（本机已装好）：JDK 17 `D:\Android\openjdk\jdk-17.0.8.101-hotspot`、Android SDK `D:\Android\android-sdk`（platform 34、build-tools 34.0.0）。

一键构建（在 `BrisCourierApp` 目录）：

```powershell
powershell -ExecutionPolicy Bypass -File scripts\build-android.ps1
```

脚本做的事情：`npx cap sync android` → `gradlew assembleRelease` → 把 `android/app/build/outputs/apk/release/app-release.apk` 复制为 `..\artifacts\BrisCourierApp\<version>\BrisCourier-<version>.apk` → 用 `apksigner` 校验签名 → 输出 SHA-256。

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

3. **不买 Mac 用云构建**：把仓库托管到 GitHub，配置 `.github/workflows/ios-testflight.yml` 里的 Secrets（证书、Profile、Team ID、App Store Connect API Key，文件顶部有清单说明），在 Actions 页面手动触发即可产出 IPA 并上传 TestFlight。

## 已确认的限制（1.0.0）

- **未接入原生扫码**：扫码取货使用页面内置的 BarcodeDetector / ZXing（WebView 内可用），暗光或低端机速度不如原生 MLKit。后续在 BRISStore 脚夫页增加 App 桥接后可接入 `@capacitor-mlkit/barcode-scanning`。
- **未接入推送通知**：脚夫页仍按 `rules.courier.refreshSeconds` 轮询刷新任务。
- **完全离线不可用**：页面自带 `sw.js` 缓存外壳，但业务接口需联网。
- 切换站点 / 主题通过返回键菜单或重开 App 后在启动页操作。

## 版本记录

- **1.0.1**：修复启动页点「进入脚夫端」「切换站点」没有反应——按钮原先用内联 `onclick` 调用闭包内的函数，导致 `ReferenceError`；改为在 `boot()` 里用 `onclick` 属性绑定，补「正在进入…」按钮反馈与地址无效提示、切换站点时补渲染站点卡片/主题预选。新增 `scripts/test-launcher.mjs` 回归测试。
- **1.0.0**：首个壳版本。站点选择启动页、三站点白名单、courier2 / courier 双界面入口、Android 相机/定位/震动权限与返回键站点切换菜单、品牌图标与启动图、签名 Release APK、iOS 工程与 TestFlight 云构建配置。