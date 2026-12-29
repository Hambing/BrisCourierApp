// 静态核对：iOS 脚夫端原生能力与 Android 1.2.0–1.5.0 对齐（不依赖 macOS/Xcode，可在 Windows 运行）
// 用法：node scripts/test-ios-parity.mjs
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const iosApp = path.join(root, 'ios', 'App', 'App');
const read = (p) => fs.readFileSync(p, 'utf8');

let passed = 0;
const failures = [];
function ok(cond, label) {
  if (cond) { passed++; return; }
  failures.push(label);
}
function contains(file, needles, label) {
  const src = read(path.join(iosApp, file));
  for (const n of needles) {
    if (typeof n === 'string') ok(src.includes(n), `${label}: ${file} 缺少 ${JSON.stringify(n)}`);
    else ok(n.test(src), `${label}: ${file} 不匹配 ${n}`);
  }
}

// 1. 文件齐全
const swiftFiles = [
  'CourierBridgeViewController.swift', 'CourierNativeHost.swift', 'CourierTts.swift',
  'CourierScanViewController.swift', 'CourierCameraViewController.swift', 'CourierCookieMirror.swift',
  'OfflineQueueStore.swift', 'CourierGuard.swift', 'CourierBridgeJS.swift'
];
for (const f of swiftFiles) ok(fs.existsSync(path.join(iosApp, f)), `缺少 Swift 文件 ${f}`);
ok(!fs.existsSync(path.join(root, 'ios', 'native-swift-draft')), 'ios/native-swift-draft 应已删除');

// 2. Xcode 工程：9 个 Swift 文件都进 App target Sources，版本 1.6.2 / build 11
const pbx = read(path.join(root, 'ios', 'App', 'App.xcodeproj', 'project.pbxproj'));
for (const f of swiftFiles) {
  ok(pbx.includes(`path = ${f};`), `pbxproj 缺 PBXFileReference ${f}`);
  ok(new RegExp(`${f.replace('.', '\\.')} in Sources \\*/ = \\{isa = PBXBuildFile`).test(pbx), `pbxproj 缺 PBXBuildFile ${f}`);
  ok(pbx.includes(`/* ${f} in Sources */,`), `pbxproj Sources 阶段缺 ${f}`);
}
ok(pbx.includes('CURRENT_PROJECT_VERSION = 11;') && !pbx.includes('CURRENT_PROJECT_VERSION = 10;'), 'pbxproj CURRENT_PROJECT_VERSION 应为 11');
ok(pbx.includes('MARKETING_VERSION = 1.6.2;'), 'pbxproj MARKETING_VERSION 应为 1.6.2');
ok(pbx.includes('AppDelegate.swift in Sources */ = {isa = PBXBuildFile'), 'pbxproj AppDelegate 源引用异常');

// 3. Storyboard 指向 CourierBridgeViewController
const sb = read(path.join(iosApp, 'Base.lproj', 'Main.storyboard'));
ok(sb.includes('customClass="CourierBridgeViewController"') && sb.includes('customModule="App"'), 'Main.storyboard 应指向 CourierBridgeViewController(App)');

// 4. Info.plist：后台模式 location + audio、初始化权限文案
const plist = read(path.join(iosApp, 'Info.plist'));
ok(/<key>UIBackgroundModes<\/key>\s*<array>\s*<string>location<\/string>\s*<string>audio<\/string>\s*<\/array>/.test(plist), 'Info.plist UIBackgroundModes 应含 location + audio');
for (const k of ['NSCameraUsageDescription', 'NSPhotoLibraryUsageDescription', 'NSLocationWhenInUseUsageDescription', 'NSLocationAlwaysAndWhenInUseUsageDescription']) {
  ok(plist.includes(`<key>${k}</key>`), `Info.plist 缺 ${k}`);
}

// 5. A1 UA：BRIS-CourierApp/<版本>
contains('CourierBridgeViewController.swift', [
  'webViewConfiguration(for instanceConfiguration: InstanceConfiguration)',
  'BRIS-CourierApp',
  'CFBundleShortVersionString',
  'applicationNameForUserAgent',
  'CourierNativeHost.shared.attach(webView: webView, viewController: self)'
], 'UA');

// 6. A2 Cookie 镜像
contains('CourierCookieMirror.swift', [
  '__depoter_ua_vid', '__depoter_ua_pass', '__depoter_bot', '"bris_courier"', '__depoter_ua_',
  'https://bris.one2free.top', 'https://bris.happin.me', 'https://bris.ciggyrepublic01.com',
  'httpCookieStore.getAllCookies', 'store.setCookie', 'https://'
], 'Cookie 镜像');
contains('CourierNativeHost.swift', ['CourierCookieMirror.shared.mirror', 'CourierCookieMirror.shared.restore', 'bris_courier='], 'Cookie 生命周期');
contains('CourierNativeHost.swift', ['url.path.hasPrefix("/brisstore/courier")'], 'Cookie 只处理脚夫页路径');

// 7. A3 原生扫码
contains('CourierScanViewController.swift', [
  'AVCaptureSession', 'AVCaptureMetadataOutput', '.qr', '.code39',
  '对准包裹标签上的二维码或条形码', '手电筒：关', '手电筒：开', '无闪光灯', '关闭',
  '光线暗时点下方按钮开灯；扫完点左上角「关闭」结束',
  '"denied"', '"error"', '"canceled"'
], '扫码页');
contains('CourierNativeHost.swift', ['__brisNativeScanCallback', 'scan.start', 'CourierScanViewController()'], '扫码桥');

// 8. A4 原生相机
contains('CourierCameraViewController.swift', [
  'AVCapturePhotoOutput', 'selfie', '.front', '.back', '自拍核实：请正对脸部', '拍摄凭证照片',
  '闪光灯：关', '闪光灯：开', '拍照', '"denied"', '"canceled"', '"unavailable"',
  '1600', '0.82', 'jpegData(compressionQuality: 0.82)', 'data:image/jpeg;base64,'
], '相机页');
contains('CourierNativeHost.swift', ['__brisNativeCameraCallback', 'camera.capture', 'CourierCameraViewController(selfie: mode == "selfie")'], '相机桥');

// 9. A5 TTS
contains('CourierTts.swift', [
  'AVSpeechSynthesizer', 'AVAudioSession', '.playback', '.voicePrompt', '.duckOthers',
  'en-AU', 'en-GB', 'en-US', 'zh-TW', 'zh-CN', 'min(2', 'min(1',
  'stopSpeaking', 'didFinish utterance', 'didCancel utterance', 'speakBackground'
], 'TTS');
contains('CourierNativeHost.swift', ['__brisTtsFinish', 'tts.speak', 'tts.stop', 'fgTts.speak', 'fgTts.stop()'], 'TTS 桥');

// 10. A6/A8 JS 契约（CourierBridgeJS.swift）
const bridgeSrc = read(path.join(iosApp, 'CourierBridgeJS.swift'));
const rawMatch = bridgeSrc.match(/static let pageBridge: String = #"""\r?\n([\s\S]*?)\r?\n"""#/);
ok(!!rawMatch, 'CourierBridgeJS.pageBridge 原始字符串无法解析');
if (rawMatch) {
  const js = rawMatch[1];
  try { new vm.Script(js); ok(true, ''); } catch (e) { ok(false, `CourierBridgeJS.pageBridge 语法错误: ${e.message}`); }
  for (const needle of [
    'messageHandlers.brisNative', "post('scan.start'", "post('tts.speak'", "post('tts.stop'",
    "post('camera.capture'", "post('nav.syncState'", "post('queue.enqueue'", "post('state.report'", "post('page.loaded'",
    'window.BrisNativeScan', 'window.BrisNativeTts', 'window.BrisNativeCamera', 'window.BrisNativeNav', 'window.BrisNativeQueue',
    'window.__brisNativeScanCallback', 'window.__brisNativeCameraCallback', 'window.__brisTtsFinish',
    'bris_loc_share_on:', 'navIsNavigating',
    '/brisstore/courier',
    'order\\/undelivered|order\\/arrived|session\\/heartbeat|location\\/track',
    'selfieFile', 'proofFileCam', 'cashProofFileCam', 'undeliverPhotoFile',
    'setInterval(brisNavTick,1500)', 'visibilitychange', 'pagehide'
  ]) {
    ok(js.includes(needle), `CourierBridgeJS.pageBridge 缺少 ${needle}`);
  }
}
ok(bridgeSrc.includes('static let collectState') && bridgeSrc.includes('bris_loc_share_on:') && bridgeSrc.includes('navIsNavigating'), 'CourierBridgeJS.collectState 不完整');
contains('CourierNativeHost.swift', [
  'WKScriptMessageHandler', 'add(self, name: "brisNative")', 'WKUserScript', '.atDocumentEnd', 'forMainFrameOnly: true',
  'nav.syncState', 'bris_nav_state', 'queue.enqueue', 'OfflineQueueStore.shared.enqueue', 'state.report', 'page.loaded'
], '原生桥分发');

// 11. A7 守护（CourierGuard.swift）：常量与规则
contains('CourierGuard.swift', [
  '/brisstore/api/courier/bundle', '/brisstore/api/courier/location/track', '/brisstore/api/courier/session/heartbeat',
  'HEARTBEAT_SEC: TimeInterval = 25', 'bris_guard_assigned:', 'rider_name',
  '"assigned"', 'max(10, min(300, rs))', 'max(3000, min(15000, ms))', 'fresh0 >= 30', 'fresh * 500',
  'MAX_QUEUE = 300', 'prefix(200)', 'count >= 100', 'now - lastBufferedAt < 1500',
  'clientPointId', 'recordedAt', 'accuracyM', 'speedMps', 'heading', 'isoUtc', '"source": "gps"',
  'refreshSeconds', 'uploadIntervalMs', 'locationFreshSeconds',
  'bris_nav_state', 'allowsBackgroundLocationUpdates', 'pausesLocationUpdatesAutomatically = false',
  'showsBackgroundLocationIndicator = true', 'beginBackgroundTask', 'kCLLocationAccuracyBest', 'distanceFilter = 5',
  'requestAlwaysAuthorization', 'requestWhenInUseAuthorization',
  '新订单提醒', '新訂單提醒', 'New order', '已派给你', '已派給你', 'order(s). Tap to open.',
  '你有新订单，共', '你有新訂單，共', 'New order assigned.',
  '您已偏离路线，请返回路线', '您已偏離路線，請返回路線', 'You are off route. Please return to the route.',
  '已到达 ', '已到達 ', 'You have arrived at ',
  'offRouteSince', '> 10000', '> 60000', 'lateral > 90', 'along > st.along + 100', 'rem < -80', 'rem <= 280',
  'if r < 20 || r > 5000 { r = 120 }',
  '111320.0', '110540.0', 'navSegHint - 40', 'navSegHint + 40', '90.0 * 90.0',
  'r.code == 401 || r.code == 403', 'r.code == 401'
], '守护');
// 离线队列重放规则
contains('CourierGuard.swift', [
  'list(limit: 20)', 'r.code >= 200 && r.code < 300', 'r.code == 401',
  'r.code >= 400 && r.code < 500 && r.code != 408 && r.code != 429', 'bumpAttempt'
], '队列重放');

// 12. 离线队列存储
contains('OfflineQueueStore.swift', [
  'Application Support', 'items.count > 300', 'items.removeAll { $0.attempts > 60 }', '262144', 'prefix(max(0, limit))'
], '离线队列存储');

// 13. A9 通知与生命周期（host）
contains('CourierNativeHost.swift', [
  'UNUserNotificationCenter', 'requestAuthorization', 'willPresent', '.banner', '.sound',
  'didEnterBackgroundNotification', 'willEnterForegroundNotification', 'didBecomeActiveNotification',
  'asyncAfter(deadline: .now() + 0.7', 'CourierGuard.shared.start(origin: origin', 'CourierGuard.shared.stop()',
  'replayQueueInForeground', 'Timer(timeInterval: 8.0'
], '生命周期/通知');

// 14. 与 Android 对齐：Java 侧关键常量对照存在
const javaMain = read(path.join(root, 'android', 'app', 'src', 'main', 'java', 'me', 'happin', 'briscourier', 'MainActivity.java'));
ok(javaMain.includes('BRIS-CourierApp'), 'Android MainActivity UA token 对照缺失');
const javaGuard = read(path.join(root, 'android', 'app', 'src', 'main', 'java', 'me', 'happin', 'briscourier', 'CourierGuardService.java'));
for (const c of ['HEARTBEAT_MS = 25000L', 'MAX_QUEUE = 300', '/brisstore/api/courier/bundle', '/brisstore/api/courier/location/track', '/brisstore/api/courier/session/heartbeat']) {
  ok(javaGuard.includes(c), `Android CourierGuardService 对照常量缺失: ${c}`);
}

// 15. 1.6.0 壳内「检查更新 / 重新安装」：iOS app.openExternal（UIApplication.shared.open 系统 Safari）+ Android BrisNativeApp + 启动页按钮
contains('CourierNativeHost.swift', ['case "app.openExternal"', 'UIApplication.shared.open(url', 'scheme == "https"'], 'iOS 外部浏览器桥');
contains('CourierBridgeJS.swift', ['window.BrisNativeApp=', "post('app.openExternal'"], 'JS 桥 BrisNativeApp');
for (const c of ['"BrisNativeApp"', 'public void openExternal(String url)', '"https".equalsIgnoreCase(uri.getScheme())']) {
  ok(javaMain.includes(c), `Android 外部浏览器桥缺少: ${c}`);
}
ok(javaMain.includes('new AppBridge()'), 'Android MainActivity 未注册 AppBridge');
const launcherHtml = read(path.join(root, 'www', 'index.html'));
for (const c of ['id="btnCheckUpdate"', 'id="btnCheckUpdate2"', 'function openExternal(', 'function checkUpdate(', "'/brisapp'", 'window.BrisNativeApp.openExternal', 'app.openExternal']) {
  ok(launcherHtml.includes(c), `启动页缺少检查更新相关代码: ${c}`);
}
ok(launcherHtml.includes('v1.6.3') && !launcherHtml.includes('禾谱科技'), '启动页版本号应为 v1.6.3 且不显示公司名');
ok(!launcherHtml.includes('splashUrl') && !launcherHtml.includes('example.com'), '启动页与选择页不应显示网址或网址示例');
const wf = read(path.join(root, '.github', 'workflows', 'ios-build.yml'));
for (const c of ['BRISFREE_PUBLISH_URL', 'BRISFREE_PUBLISH_TOKEN', 'BRISAPP_FREESIGN_URL', 'Upload unsigned IPA to BrisFreeSign', 'status=freesign']) {
  ok(wf.includes(c), `ios-build.yml 缺少免费自签双发配置: ${c}`);
}

if (failures.length) {
  console.error(`iOS 对齐核对失败 ${failures.length} 项（通过 ${passed} 项）：`);
  for (const f of failures) console.error('  ✗ ' + f);
  process.exit(1);
}
console.log(`iOS 原生对齐静态核对全部通过（${passed} 项断言）`);