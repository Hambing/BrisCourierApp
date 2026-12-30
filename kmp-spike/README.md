# KMP Spike（双端共享层链路验证）

目的：用最小工程验证「Kotlin Multiplatform 共享层 + GitHub Actions 出 Android APK / iOS unsigned IPA」这条路是否跑得通，不承载业务功能，不发布到 BrisFreeSign / BrisApp。

## 结构

- `shared/`：KMP 共享模块（commonMain / androidMain / iosMain）
  - `Greeting().greet()`：普通 Kotlin 方法，含 expect/actual 平台名
  - `ApiClient().fetchZen()`：Ktor HTTPS GET（Android 用 `ktor-client-android` 引擎，iOS 用 `ktor-client-darwin` 引擎）
  - iOS 产物为静态 framework `Shared.framework`（`iosArm64`、`iosSimulatorArm64`）
- `androidApp/`：Kotlin 空壳 Activity（零 AndroidX 依赖），展示 Greeting 并按钮触发 Ktor 请求
- `iosApp/`：SwiftUI 空壳 + XcodeGen `project.yml`（CI 上生成 `.xcodeproj`，不提交工程文件）
- `.github/workflows/kmp-spike.yml`：
  - `android` job（ubuntu-latest）：`:androidApp:assembleDebug` → 上传 APK artifact
  - `ios` job（macos-latest）：`:shared:linkReleaseFrameworkIosArm64` → `xcodegen generate` → `xcodebuild archive`（unsigned）→ 打包 unsigned IPA → 上传 artifact

## 版本组合（已验证兼容范围）

| 组件 | 版本 | 说明 |
| --- | --- | --- |
| Kotlin / KGP | 2.5.0 | 官方兼容 Gradle 8.14–9.8.1、AGP 8.8.2–9.4.1 |
| Gradle | 8.14.9 | wrapper 指定 |
| AGP | 8.13.2 | 仍支持 `com.android.library` + `androidTarget()`；AGP 9 起需迁移 `com.android.kotlin.multiplatform.library` |
| Ktor | 3.6.3 | Android 引擎用 `ktor-client-android`（避免 okhttp 5.x 要求 compileSdk 37） |
| coroutines | 1.11.0 | |
| compileSdk / minSdk | 34 / 24 | 本地仅有 android-34；避开了 okhttp 5.5.1 的 compileSdk 37 要求 |

## 本地构建 Android

```powershell
$env:JAVA_HOME='D:\Android\openjdk\jdk-17.0.8.101-hotspot'
$env:ANDROID_HOME='D:\Android\android-sdk'
cd D:\Code_Lab\DoubaoWork\BRISStore\BrisCourierApp\kmp-spike
.\gradlew.bat :androidApp:assembleDebug --no-daemon
```

产物：`androidApp\build\outputs\apk\debug\androidApp-debug.apk`

## 注意事项

- 工作流不配置任何签名/publish Secrets，也不调用 BrisFreeSign / BrisApp 的发布接口，避免污染线上「当前发布 IPA」。
- iOS 侧每次编译只能通过 GitHub Actions 的 macos runner 验证。
- 升级到 AGP 9 时：`androidApp` 需去掉 `kotlin("android")` 改用内置 Kotlin；`shared` 需把 `com.android.library` 换成 `com.android.kotlin.multiplatform.library`。
## CI 运行记录

- Run #1（268a3b0）：android 成功（1m52s，APK 2.61 MB artifact）；ios 未开始执行，GitHub 提示 macOS runner 容量不足 The job was not acquired by Runner of type hosted even after multiple attempts，属平台容量问题，重试验证。

