// 回归测试：验证注入到脚夫页的原生扫码桥脚本（MainActivity.NATIVE_SCAN_BRIDGE_JS）
// 直接从 MainActivity.java 提取字符串字面量，按页面同名的全局标识符驱动，覆盖：
//   1. 没有原生桥时不改动页面 openScanModal
//   2. 有原生桥：接管 openScanModal → 原生返回包裹号 → 调用页面 processScannedCode → 继续下一包 → 取消后汇总刷新
//   3. 原生拒绝权限/出错：退回页面自带 H5 扫码
//   4. 扫描未成功（如无效包裹）：alert 提示并结束
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const javaFile = path.join(root, 'android/app/src/main/java/me/happin/briscourier/MainActivity.java');
const java = fs.readFileSync(javaFile, 'utf8');

function extractBridgeJs(src) {
  const lines = src.split(/\r?\n/);
  const start = lines.findIndex((l) => l.includes('NATIVE_SCAN_BRIDGE_JS ='));
  if (start < 0) throw new Error('MainActivity 中找不到 NATIVE_SCAN_BRIDGE_JS');
  let end = start;
  while (end < lines.length && !lines[end].trimEnd().endsWith('";')) end++;
  if (end >= lines.length) throw new Error('NATIVE_SCAN_BRIDGE_JS 结束位置未找到');
  const body = lines.slice(start, end + 1).join('\n');
  const pieces = [...body.matchAll(/"((?:[^"\\]|\\.)*)"/g)].map((m) => JSON.parse(`"${m[1]}"`));
  if (!pieces.length) throw new Error('NATIVE_SCAN_BRIDGE_JS 没有字符串内容');
  return pieces.join('');
}

const bridgeJs = extractBridgeJs(java);
new vm.Script(bridgeJs, { filename: 'native-scan-bridge.js' }); // 语法校验

let passed = 0;
function assert(cond, msg) {
  if (!cond) throw new Error('断言失败: ' + msg);
  passed++;
  console.log('  PASS  ' + msg);
}

function makeSandbox({ nativeCalls, onNative, processImpl, rejected } = {}) {
  const state = {
    alerts: [],
    toasts: [],
    reloaded: 0,
    origOpened: 0,
    picked: new Set(),
    nativeCalls: nativeCalls || 0,
  };
  const sandbox = {
    console,
    setTimeout,
    clearTimeout,
    Promise,
    Set,
    window: null,
    document: { getElementById: () => ({ textContent: state.lastMsg || '' }) },
    scanSessionPicked: state.picked,
    scanLastAt: 0,
    scanPickLock: false,
    scanVoiceStop() {},
    scanVoiceWarmup() {},
    loadAll: async () => {},
    renderApp: () => {},
    taskSnapshot: () => ({}),
    scheduleRefresh: () => {},
    lastTaskSnapshot: null,
    toast: (m) => state.toasts.push(m),
    rt: (hans) => hans,
    alert: (m) => state.alerts.push(String(m)),
  };
  sandbox.window = sandbox;
  // 页面原有函数（函数声明，挂在 window 上）
  sandbox.openScanModal = function () { state.origOpened++; };
  // 页面脚本里的 scanSessionPicked 是顶层 let，注入脚本会把它重置为 new Set()，所以按当前引用读取
  sandbox.processScannedCode = processImpl
    ? (code) => processImpl(code, state, sandbox)
    : async (code) => { sandbox.scanSessionPicked.add(code); state.lastMsg = code + ' 取货成功'; };
  if (onNative) {
    sandbox.BrisNativeScan = {
      startScan() {
        state.nativeCalls++;
        setTimeout(() => onNative(state), 0);
      },
    };
  }
  vm.createContext(sandbox);
  const result = vm.runInContext(bridgeJs, sandbox);
  return { state, sandbox, result };
}

const flush = () => new Promise((r) => setTimeout(r, 30));
async function waitFor(check, timeoutMs = 4000) {
  const deadline = Date.now() + timeoutMs;
  while (Date.now() < deadline) {
    if (check()) return;
    await new Promise((r) => setTimeout(r, 20));
  }
}

// case 1：没有原生桥，脚本直接跳过
{
  console.log('case 1: 无原生桥时不接管');
  const { sandbox, result } = makeSandbox();
  assert(result === 'no-native', ' 返回 no-native');
  assert(String(sandbox.openScanModal).includes('origOpened'), 'openScanModal 保持页面原函数');
}

// case 2：原生正常扫两包后取消
{
  console.log('case 2: 连续原生扫码 → 取消 → 汇总');
  let n = 0;
  const { sandbox, result, state } = makeSandbox({
    onNative(st) {
      n++;
      if (n <= 2) st.__cb(true, 'PKG-' + n, '');
      else st.__cb(false, '', 'canceled');
    },
  });
  assert(result === 'ok', '注入返回 ok');
  assert(typeof sandbox.__brisNativeScanCallback === 'function', '已注册原生回调入口');
  // 原生回调由脚本写进 window.__brisNativeScanCallback，这里桥到用例的 state 上
  const origCb = sandbox.__brisNativeScanCallback;
  state.__cb = (...a) => origCb(...a);
  sandbox.openScanModal();
  // 每扫完一包会停 0.9 秒（留出语音播报），等流程自然跑完
  await waitFor(() => state.toasts.some((t) => t.includes('本次已扫')));
  assert(sandbox.scanSessionPicked.size === 2, '两包都进入页面取货流程');
  assert(state.toasts.some((t) => t.includes('本次已扫 2 包')), ' 结束提示本次已扫 2 包');
  assert(state.nativeCalls === 3, ' 第 3 次原生返回取消');
  assert(state.origOpened === 0, ' 未走页面 H5 扫码');
}

// case 3：原生权限被拒 → 退回页面自带扫码
{
  console.log('case 3: 原生拒绝权限时回退 H5 扫码');
  const { sandbox, state } = makeSandbox({
    onNative(st) { st.__cb(false, '', 'denied'); },
  });
  const orig = sandbox.__brisNativeScanCallback;
  state.__cb = (...a) => orig(...a);
  sandbox.openScanModal();
  await flush();
  assert(state.origOpened === 1, ' 调用了页面原 openScanModal');
}

// case 4：包裹无效导致未成功 → alert 提示并结束
{
  console.log('case 4: 未成功的包裹给出提示并结束');
  const { sandbox, state } = makeSandbox({
    onNative(st) { st.__cb(true, 'BAD-PKG', ''); },
    processImpl: async (code, st) => { st.lastMsg = '无效包裹号 ' + code; },
  });
  const orig = sandbox.__brisNativeScanCallback;
  state.__cb = (...a) => orig(...a);
  sandbox.openScanModal();
  await flush();
  assert(state.alerts.some((a) => a.includes('无效包裹号 BAD-PKG')), ' alert 显示页面给出的错误文案');
  assert(state.nativeCalls === 1, ' 未成功的包不会自动再弹扫码');
}

console.log(`\n全部通过（${passed} 条断言）`);