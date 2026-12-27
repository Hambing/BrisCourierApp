# BrisCourierApp 1.4.0 原生能力增强任务清单（P1–P5，Android 先行）

- 基线提交：`7a61191`（1.3.0）；目标版本：`1.4.0`（Android versionCode 6 / iOS build 6）
- 原则：业务界面与流程继续留在远程 H5；原生只做 WebView 做不好的系统能力，全部通过注入桥接脚本接管，原生不可用时回退 H5 原逻辑。

## 任务与验收项

### P1 后台会话保活 + 新单到达通知（`CourierGuardService`，替代原 `LocationRelayService`）
- [x] App 退到后台（`onPause` 且非扫码/拍照页、页面为 `/brisstore/courier/...`、存在 `bris_courier` Cookie）时启动前台服务；回前台（`onResume`）停止
- [x] 前台服务每 25s `POST /brisstore/api/courier/session/heartbeat`；401/403 自停
- [x] 每 `config.rules.courier.refreshSeconds`（夹在 10–300s，默认 30s）GET `/brisstore/api/courier/bundle`
- [x] 新单判定与 H5 `checkNewOrders` 一致：`orders` 中 `courier === rider && status === 'assigned'` 的新 id；首次仅建基线不打扰；已通知 id 持久化
- [x] 新单 → 高优先级通知（响铃/震动，点击回 App）+ 原生 TTS 播报（中/繁/英）
- [x] 位置共享开启时保留原有位置续传（`location/track`，规则同 1.1.0）；前台服务类型按需 `location|dataSync`

### P2 原生语音播报（`TtsEngine` + `TtsBridge` + 注入脚本）
- [x] `TextToSpeech` + AudioFocus（导航/语音用途，瞬时占用可压低音乐）；语言映射 zh-CN / zh-TW / en-AU，不支持时回退系统默认
- [x] 注入脚本接管 `speechSynthesis.speak / cancel / getVoices`，播完回调 `utterance.onend`（失败回调 `onerror`），保持 H5 `navSpeak / navAnnounceTexts / scanSpeak` 原逻辑不变
- [x] 原生桥不可用时不接管，自动走 WebView 原 `speechSynthesis`

### P3 锁屏/后台导航续播（轻量版，`BrisNativeNav` + 服务内 NavGuard）
- [x] 注入脚本每 1.5s 生成导航快照（`navIsNavigating()` 时）：抽稀路线折线、每一步 `endAlong` + 播报文本、各站点坐标/标签、`arriveRadius`、语言、静音、总里程；变化才 `BrisNativeNav.syncState(json)`
- [x] 快照落盘 SharedPreferences；退后台时若导航中，服务用原生定位投影到路线求沿程里程（along）与横向偏移
- [x] 距离下一步动作 ≤ 280m 播报该步文本（每步一次）；到站（直线距离 ≤ arriveRadius）播报「已到达 xx」（每站一次）；偏离路线 > 90m 持续 10s 播报一次偏航提醒（60s 节流）
- [x] 回到前台停服务，恢复 H5 导航与语音，不重复播报；静音（`navMuted`）时后台也不播

### P4 原生相机拍照（`CaptureActivity` + `BrisNativeCamera`）
- [x] 注入脚本接管四个拍照输入（`selfieFile` 前摄、`proofFileCam` / `cashProofFileCam` / `undeliverPhotoFile` 后摄）的 `click()`，相册输入（`*Album`）保持 H5
- [x] CameraX 预览 + `ImageCapture`，前后摄、闪光灯切换、常亮；拍照后压缩（最长边 1600、JPEG 82）转 base64 dataURL 回传
- [x] 页面侧构造 `File` 写入 `input.files`（DataTransfer）并派发 `change`，沿用 H5 原上传/自拍核实逻辑
- [x] 拒权限/取消/异常 → 回退 `input.click()` 系统文件选择

### P5 弱网写操作可靠队列（`OfflineQueue` + `BrisNativeQueue`）
- [x] SQLite 队列（`bris_offline.db`：origin, path, body, attempts…），上限 300 条、超限丢最旧
- [x] 注入脚本包装 `window.fetch`：仅镜像幂等写请求 `order/undelivered`、`order/arrived`、`session/heartbeat`、`location/track` 在 网络异常 / 5xx / 408 时入队（H5 自身逻辑不改，成功后不重复）
- [x] 后台服务每 8s 用 Cookie 重放队列；2xx 删除；401/403 自停；永久 4xx（除 408/429）删除；其余保留重试

### 构建与验证
- [x] `scripts/test-native-bridges.mjs`（jsdom）覆盖：TTS 接管与 onend 回调、相机输入接管与回退、fetch 镜像入队、导航快照结构
- [x] `scripts/build-android.ps1` 构建签名 1.4.0 APK，归档 `artifacts/BrisCourierApp/1.4.0/`
- [x] aapt2 核对：versionCode 6 / versionName 1.4.0、权限、`CourierGuardService` 的 `foregroundServiceType`（location|dataSync）、`CaptureActivity`
- [x] dex 核对：`CourierGuardService` / `TtsEngine` / `CaptureActivity` / `OfflineQueue` / 注入脚本关键标识
- [x] 更新 README 与版本记录，Git 提交并推送 `F:\git\BrisCourierApp.git`
- [x] 说明：无安卓真机，仅做编译/清单/dex/资源与 jsdom 逻辑验证

### iOS（Android 之后）
- [x] Swift 原生桥（TTS / 相机 / 后台定位与保活 / 导航续播 / 离线队列）与 `CAPBridgeViewController` 注册、`Info.plist` 配置；本机无 Mac，仅落代码与配置，需 Xcode 构建真机验证