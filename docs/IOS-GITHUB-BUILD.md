# iOS 构建与分发（GitHub Actions，无需 Mac）

工作流：`.github/workflows/ios-build.yml`
产物：签名 IPA → 自动上传 TestFlight →（可选）自动把版本信息发布到 BrisApp 安装页；IPA 同时作为 Actions artifact 保留 90 天。

## 一、你需要准备的东西

### 1. Apple Developer 账号与后台配置（必做）

| 项目 | 说明 |
| --- | --- |
| Apple Developer Program | 个人或公司账号，$99/年，Account Holder 或 Admin 权限 |
| App Store Connect 应用记录 | 我的 App → 新建 App：平台 iOS、名称「BRIS 脚夫端」、主要语言、Bundle ID `me.happin.briscourier`、SKU 自填 |
| App ID | Certificates, Identifiers & Profiles → Identifiers：确认存在 `me.happin.briscourier`（Capabilities 里可勾 `Background Modes`） |
| 分发证书 | Certificates → `+` → `Apple Distribution`（G2 或普通均可）→ 下载 `.cer` 并在「钥匙串访问」导出为带密码的 `.p12`（只有 Mac 能导出 p12；可在任意 Mac 上做，或借用他人 Mac） |
| Provisioning Profile | Profiles → `+` → 选 `App Store Connect` 类型 → App ID 选 `me.happin.briscourier` → 选证书 → 命名建议 `BrisCourier AppStore` → 下载 `.mobileprovision` |
| App Store Connect API Key | Users and Access → Integrations（Keys）→ `+`：访问权限选 **App Manager** → 下载 `AuthKey_XXXXXXXXXX.p8`（只能下一次，妥善保存），记下 Key ID 与页面顶部的 Issuer ID |
| 团队 ID | 账号首页 Membership details 里的 10 位 Team ID |

> 如果之后要走 Ad Hoc：再建一个 `Ad Hoc` 类型的 Profile，并在 Devices 里登记司机设备 UDID；工作流 `distribution=ad-hoc` 使用的是同一组 Secrets（Profile 换成 Ad Hoc 的那个）。

### 2. GitHub 仓库（必做）

- 新建一个仓库（建议 **私有**；注意私有仓库 macOS runner 按 10 倍分钟计费，公开仓库免费；免费额度 2000 分钟/月，一次构建约 8～15 分钟 × 10 ≈ 80～150 分钟额度，够用十几次）。
- 把 `BrisCourierApp` 仓库推到 GitHub（需要你提供仓库地址和推送凭据，或你自己推好后告诉我仓库地址）。

### 3. GitHub Actions Secrets（仓库 Settings → Secrets and variables → Actions → New repository secret）

9 个用于签名与上传，3 个用于 BrisApp 自动发布（可后配）：

| Secret 名 | 内容 | 生成方式 |
| --- | --- | --- |
| `IOS_CERT_P12_BASE64` | `.p12` 的 base64 | PowerShell：`[Convert]::ToBase64String([IO.File]::ReadAllBytes("dist.p12"))`；macOS：`base64 -i dist.p12 \| pbcopy` |
| `IOS_CERT_PASSWORD` | 导出 p12 时的密码 | 明文 |
| `IOS_PROFILE_BASE64` | `.mobileprovision` 的 base64 | 同上，换成 `.mobileprovision` |
| `IOS_PROFILE_UUID` | Profile 的 UUID | Mac：`security cms -D -i xxx.mobileprovision \| plutil -extract UUID raw -`；Windows 可在文本编辑器里搜 `UUID` 下面一行（plist XML） |
| `IOS_PROFILE_SPECIFIER` | Profile 名称（Xcode 里显示的 Name，不是文件名） | 建 Profile 时填的 `BrisCourier AppStore` |
| `IOS_TEAM_ID` | 10 位 Team ID | 账号 Membership details |
| `APPSTORE_API_KEY_ID` | API Key 的 Key ID（10 位） | App Store Connect Keys 页面 |
| `APPSTORE_ISSUER_ID` | Issuer ID（UUID） | Keys 页面顶部 |
| `APPSTORE_API_PRIVATE_KEY` | `AuthKey_XXXX.p8` 全部文本内容（含 BEGIN/END 行） | 下载后记事本打开复制 |
| `BRISAPP_PUBLISH_URL`（可选） | `https://<站点域名>/brisapp/api/release` | 站点域名替换；该站点 BrisApp 模块需已部署 |
| `BRISAPP_PUBLISH_TOKEN`（可选） | 与 BrisApp 模块 `settings.json` 的 `Release:PublishToken` 一致 | 在网关后台 BrisApp 模块设置里配置后重新激活模块 |
| `IOS_TESTFLIGHT_URL`（可选） | TestFlight 公开链接 `https://testflight.apple.com/join/...` | TestFlight 外部测试创建公开链接后填写；不填则 BrisApp 页面显示「等待 TestFlight 处理完成」 |
| `BRISFREE_PUBLISH_URL`（可选，免费自签用） | `https://<站点域名>/brisfree/s/publish` | 站点域名替换；该站点 BrisFreeSign 模块需已部署 |
| `BRISFREE_PUBLISH_TOKEN`（可选，免费自签用） | 与 BrisFreeSign 模块 `settings.json` 的 `Release:PublishToken` 一致 | BrisFreeSign 模块设置里配置后重新激活模块 |
| `BRISAPP_FREESIGN_URL`（可选，免费自签用） | `https://<站点域名>/brisfree/s/start?k=<入口码>&src=brisapp` | 入口码在 BrisFreeSign Admin 面板「配置 → 公开自助入口」生成/复制；也可留空改配 BrisApp 模块 settings 的 `iOS:FreeSignEntryUrl` |

> `distribution=unsigned`（免费自签链路）配置了上面 3 个 `BRISFREE_*` / `BRISAPP_FREESIGN_URL` 后：构建出的未签名 IPA 会自动上传到 BrisFreeSign 并设为「当前发布 IPA」，随后把 iOS 免费自签元数据（`status=freesign`）发布到 BrisApp 安装页；未配置 `BRISFREE_PUBLISH_URL/TOKEN` 时只保留 Actions artifact，不影响编译验证。

## 二、操作步骤

1. **先跑一次 unsigned 编译验证（不需要任何 Secrets）**：
   推送代码后在 GitHub → Actions → `iOS Build (TestFlight / Ad Hoc / Unsigned)` → Run workflow → distribution 选 `unsigned`。
   约 5～10 分钟出结果；绿勾即说明依赖、Capacitor 同步、Xcode 编译全部通过，可下载未签名 IPA。
   - 配了 `BRISFREE_PUBLISH_URL` / `BRISFREE_PUBLISH_TOKEN` 时，本次构建的未签名 IPA 会自动上传 BrisFreeSign 并设为「当前发布 IPA」；
   - 配了 `BRISAPP_PUBLISH_URL` / `BRISAPP_PUBLISH_TOKEN`（+ `BRISAPP_FREESIGN_URL`）时，还会把 BrisApp 安装页的 iOS 卡片切到「免费自签安装 iOS 版」，司机在 iPhone Safari 打开 `/brisapp` 点一下即进入自签安装流程（7 天有效期，到期回同页重签）。
2. **配置上面 9 个签名/上传 Secrets**（BrisApp 三个可选）。
3. **再跑一次 `app-store-connect`**：自动 archive → 导出签名 IPA → 上传 TestFlight → 发布版本信息到 BrisApp（若配置了）。
4. **App Store Connect → TestFlight**：构建处理完成（约 5～30 分钟，首次可能需要补充出口合规/测试信息，Info.plist 已声明 `ITSAppUsesNonExemptEncryption=false` 通常免问）→ 添加内部测试员或创建外部测试公开链接 → 把链接给司机（司机需先装 TestFlight App）。
5. **App Store Connect 里「缺少合规信息」提示**：若构建状态一直是「缺少出口合规」，在测试信息里确认使用标准加密即可。

## 三、版本号规则

每次发版三处同步递增（工作流上传前会校验 `package.json` 版本已同步进 Web 资源）：

- `package.json` → `version`（如 `1.5.0` → `1.6.0`）
- `ios/App/App.xcodeproj/project.pbxproj` → `MARKETING_VERSION`（两处）与 `CURRENT_PROJECT_VERSION`（两处，每次上传 TestFlight 必须比上一次大）
- `release-notes/<版本>.txt`：更新说明（面向用户的简要中文，自动发布到 BrisApp 用）
- Android 同步改 `android/app/build.gradle` 的 `versionName` / `versionCode`

## 四、已知限制（iOS build 9 / 1.6.0 起）

- iOS 工程为 Capacitor 壳 + 已同步的 Web 资源（与 Android 1.5.0 同一份 `www/`，请求 `<站点>/brisstore/courier/app.html?theme=bris|classic`），并已对齐 Android 1.2.0～1.5.0 的原生能力：UA 标识 `BRIS-CourierApp/<版本>`、Cookie 镜像/回填、AVFoundation 原生扫码（QR/Code39 + 手电筒）、原生拍照（前/后摄，最长边 1600/JPEG 82/base64）、AVSpeechSynthesizer 原生 TTS（zh-CN/zh-TW/en-AU）、导航快照与后台续播、后台守护（心跳/轮询新单通知+语音/位置上报/离线队列重放）、本地通知。对照清单见 `docs/IOS-NATIVE-PARITY-CHECKLIST.md`。
- **平台差异（客观限制）**：iOS 无硬件返回键（不实现 Android 根菜单弹窗）；退后台常驻依赖后台定位——仅当「位置共享开启且授权始终定位」或「导航进行中」时持续运行，否则系统只给约 25~30 秒（`beginBackgroundTask`）后挂起，回前台自动恢复并补跑离线队列；通知需用户允许，拒绝则仅语音提醒。
- 若后续要上传 TestFlight/上架，仍需按本文第二节配置签名 Secrets；免费自签直接用 `unsigned` 产物即可（配合 BrisFreeSign 模块 + BrisApp 安装页，见上文 `BRISFREE_*`）。壳内启动页「检查更新 / 重新安装」只是引导——用系统 Safari 打开 `<站点>/brisapp`，OTA / 免费自签的安装确认只能在 Safari 里完成，不能在 App 的 WebView 内装。