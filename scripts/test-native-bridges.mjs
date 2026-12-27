// 回归测试：验证 1.4.0 注入脚夫页的原生增强桥（MainActivity.NATIVE_ENHANCE_JS）与退后台状态采集脚本（JS_COLLECT_STATE）
// 直接从 MainActivity.java 提取字符串字面量（与 scripts/test-native-scan-bridge.mjs 同法），在 vm 沙箱里按页面同名全局变量驱动：
//   P2 TTS：接管 speechSynthesis.speak/cancel/getVoices，播完回调 onend
//   P4 相机：接管 selfieFile.click → 原生返回 dataURL → 写入 input.files 并 dispatch change；拒权限回退系统选择、取消不回退
//   P5 队列：fetch 包装，幂等写请求网络失败/5xx 镜像到 BrisNativeQueue，成功或非白名单接口不镜像
//   P3 导航：导航中生成快照（抽稀折线、步骤 along、站点、语言、到达半径）
//   P1 状态采集：locShare / rider / assigned / lang / nav
import fs from 'node:fs';
import path from 'node:path';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const javaFile = path.join(root, 'android/app/src/main/java/me/happin/briscourier/MainActivity.java');
const java = fs.readFileSync(javaFile, 'utf8');

function extractConst(src, name) {
  const lines = src.split(/\r?\n/);
  const start = lines.findIndex((l) => l.includes(name + ' ='));
  if (start < 0) throw new Error('MainActivity 中找不到 ' + name);
  let end = start;
  while (end < lines.length && !lines[end].trimEnd().endsWith('";')) end++;
  if (end >= lines.length) throw new Error(name + ' 结束位置未找到');
  const body = lines.slice(start, end + 1).join('\n');
  const pieces = [...body.matchAll(/"((?:[^"\\]|\\.)*)"/g)].map((m) => JSON.parse(`"${m[1]}"`));
  if (!pieces.length) throw new Error(name + ' 没有字符串内容');
  return pieces.join('');
}

const enhanceJs = extractConst(java, 'NATIVE_ENHANCE_JS');
const collectJs = extractConst(java, 'JS_COLLECT_STATE');
new vm.Script(enhanceJs, { filename: 'native-enhance.js' });
new vm.Script(collectJs, { filename: 'collect-state.js' });

let passed = 0;
function assert(cond, msg) {
  if (!cond) throw new Error('断言失败: ' + msg);
  passed++;
  console.log('  PASS  ' + msg);
}

function makeEl(id) {
  const el = {
    id,
    files: null,
    __origClicks: 0,
    __changes: 0,
    click() { el.__origClicks++; },
    dispatchEvent(ev) { if (ev && ev.type === 'change') el.__changes++; return true; },
  };
  return el;
}

function makeSandbox(opts = {}) {
  const log = { tts: [], ttsStops: 0, enq: [], cam: [], nav: [], intervals: [], fetchCalls: 0 };
  const els = { selfieFile: makeEl('selfieFile'), proofFileCam: makeEl('proofFileCam') };
  const sandbox = {
    console,
    setTimeout,
    clearTimeout,
    Promise,
    URL,
    Uint8Array,
    Math,
    JSON,
    isFinite,
    Number,
    String,
    Object,
    Array,
    atob: (s) => Buffer.from(s, 'base64').toString('binary'),
    DataTransfer: class { constructor() { this._files = []; this.items = { add: (f) => this._files.push(f) }; } get files() { return this._files; } },
    File: class { constructor(parts, name, o) { this.parts = parts; this.name = name; this.type = o && o.type; } },
    Event: class { constructor(type) { this.type = type; } },
    location: { href: 'https://bris.example.test/brisstore/courier/courier2.html', origin: 'https://bris.example.test' },
    document: { getElementById: (id) => els[id] || null },
    setInterval: (fn, ms) => { log.intervals.push({ fn, ms }); return log.intervals.length; },
  };
  sandbox.window = sandbox;
  sandbox.addEventListener = () => {};
  sandbox.speechSynthesis = { speak() {}, cancel() {}, getVoices() { return []; } };
  sandbox.fetch = opts.fetchImpl || (async () => ({ status: 200 }));
  // 页面全局状态
  sandbox.rider = opts.rider || 'kobe';
  sandbox.orders = opts.orders || [
    { id: 'ORD-1', courier: 'kobe', status: 'assigned' },
    { id: 'ORD-2', courier: 'kobe', status: 'delivering' },
    { id: 'ORD-3', courier: 'other', status: 'assigned' },
  ];
  sandbox.R_LANG = opts.R_LANG || 'zh-Hans';
  sandbox.navMuted = false;
  sandbox.navIsNavigating = () => !!opts.navigating;
  sandbox.navArriveRadius = () => 120;
  sandbox.navStepDisplayText = (s) => s.instruction || s.type;
  sandbox.navStopLabel = (s) => s.label;
  sandbox.navRoute = opts.navRoute || null;
  sandbox.navTarget = opts.navTarget || null;
  sandbox.localStorage = opts.localStorage || {
    length: 1,
    key: (i) => (i === 0 ? 'bris_loc_share_on:kobe' : null),
    getItem: (k) => (k.indexOf('bris_loc_share_on:') === 0 ? '1' : null),
  };
  // 原生桥桩
  sandbox.BrisNativeTts = {
    speak: (text, lang, rate, volume, id) => log.tts.push({ text, lang, rate, volume, id }),
    stop: () => { log.ttsStops++; },
  };
  sandbox.BrisNativeQueue = { enqueue: (origin, p, body) => log.enq.push({ origin, path: p, body }) };
  sandbox.BrisNativeCamera = { capture: (mode) => log.cam.push(mode) };
  sandbox.BrisNativeNav = { syncState: (json) => log.nav.push(json) };
  return { sandbox, log, els };
}

async function run() {
  console.log('case 1: 注入脚本语法与幂等');
  {
    const { sandbox } = makeSandbox();
    vm.createContext(sandbox);
    const r1 = vm.runInContext(enhanceJs, sandbox);
    assert(String(r1).includes('tts') && String(r1).includes('queue') && String(r1).includes('camera') && String(r1).includes('nav'), '首次注入返回已启用能力: ' + r1);
    const r2 = vm.runInContext(enhanceJs, sandbox);
    assert(r2 === 'installed', '二次注入返回 installed');
  }

  console.log('case 2: P2 原生 TTS 接管 speechSynthesis');
  {
    const { sandbox, log } = makeSandbox();
    vm.createContext(sandbox);
    vm.runInContext(enhanceJs, sandbox);
    const synth = sandbox.speechSynthesis;
    assert(Array.isArray(synth.getVoices()) && synth.getVoices().length === 0, 'getVoices 返回空数组，让页面走 u.lang');
    let ended = 0, started = 0;
    const u = { text: 'Turn right', lang: 'en-AU', rate: 1, volume: 1, onend: () => ended++, onerror: () => {}, onstart: () => started++ };
    synth.speak(u);
    assert(log.tts.length === 1 && log.tts[0].text === 'Turn right' && log.tts[0].lang === 'en-AU', 'speak 转发 BrisNativeTts.speak 且带文本/语言');
    assert(started === 1, 'onstart 立即回调');
    const id = log.tts[0].id;
    sandbox.__brisTtsFinish(id, true);
    assert(ended === 1, '原生播完回调 __brisTtsFinish → utterance.onend');
    synth.speak({ text: 'x', lang: 'zh-CN' });
    synth.cancel();
    assert(log.ttsStops === 1, 'cancel 调 BrisNativeTts.stop');
    sandbox.__brisTtsFinish(id + 1, true);
    assert(ended === 1, 'cancel 后的旧 id 不再回调');
  }

  console.log('case 3: P4 原生相机接管拍照输入');
  {
    const { sandbox, log, els } = makeSandbox();
    vm.createContext(sandbox);
    vm.runInContext(enhanceJs, sandbox);
    const el = els.selfieFile;
    el.click();
    assert(log.cam.length === 1 && log.cam[0] === 'selfie', 'selfieFile.click → 原生前摄 capture(selfie)');
    assert(el.__origClicks === 0, '未回退系统文件选择');
    sandbox.__brisNativeCameraCallback(true, 'data:image/jpeg;base64,' + Buffer.from('jpegbytes').toString('base64'), '');
    assert(el.files && el.files.length === 1 && el.files[0].name.endsWith('.jpg') && el.files[0].type === 'image/jpeg', '回填 File 到 input.files');
    assert(el.__changes === 1, '派发 change 事件让 H5 原逻辑处理');

    els.proofFileCam.click();
    assert(log.cam[1] === 'photo', 'proofFileCam → 后摄 capture(photo)');
    sandbox.__brisNativeCameraCallback(false, '', 'denied');
    assert(els.proofFileCam.__origClicks === 1 && els.proofFileCam.__changes === 0, '拒权限时回退系统文件选择');

    els.proofFileCam.click();
    sandbox.__brisNativeCameraCallback(false, '', 'canceled');
    assert(els.proofFileCam.__origClicks === 1, '用户取消不回退系统选择');
  }

  console.log('case 4: P5 fetch 镜像幂等写请求到原生离线队列');
  {
    let mode = 'reject';
    const { sandbox, log } = makeSandbox({
      fetchImpl: () => (mode === 'reject' ? Promise.reject(new Error('offline')) : Promise.resolve({ status: mode === '500' ? 503 : 200 })),
    });
    vm.createContext(sandbox);
    vm.runInContext(enhanceJs, sandbox);
    const body = JSON.stringify({ orderNo: 'ORD-1', clientAttemptId: 'a-1' });
    await sandbox.fetch('/brisstore/api/courier/order/undelivered', { method: 'POST', body }).catch(() => {});
    await new Promise((r) => setTimeout(r, 0));
    assert(log.enq.length === 1 && log.enq[0].origin === 'https://bris.example.test' && log.enq[0].path === '/brisstore/api/courier/order/undelivered' && log.enq[0].body === body, '网络异常 → enqueue(origin, path, body)');

    mode = '500';
    await sandbox.fetch('https://bris.example.test/brisstore/api/courier/order/arrived', { method: 'POST', body: '{"orderNo":"ORD-1"}' });
    await new Promise((r) => setTimeout(r, 0));
    assert(log.enq.length === 2 && log.enq[1].path === '/brisstore/api/courier/order/arrived', '5xx → 入队');

    mode = 'ok';
    await sandbox.fetch('/brisstore/api/courier/session/heartbeat', { method: 'POST' });
    await new Promise((r) => setTimeout(r, 0));
    assert(log.enq.length === 2, '成功请求不镜像');

    await sandbox.fetch('/brisstore/api/courier/package/pickup', { method: 'POST', body: '{"code":"x"}' });
    await new Promise((r) => setTimeout(r, 0));
    assert(log.enq.length === 2, '非白名单接口不镜像');
  }

  console.log('case 5: P3 导航快照');
  {
    const navRoute = {
      coords: [[-27.4700, 153.0200], [-27.4690, 153.0200], [-27.4680, 153.0210], [-27.4670, 153.0210]],
      stopAlong: [150, 300],
      legs: [
        { distance: 150, duration: 20, steps: [{ type: 'turn', endAlong: 150, instruction: '右转进入 Main St' }] },
        { distance: 150, duration: 20, steps: [{ type: 'arrive', endAlong: 150 }, { type: 'turn', endAlong: 150, instruction: '左转进入 King St' }] },
      ],
    };
    const navTarget = { stops: [{ lat: -27.4690, lng: 153.0200, label: 'ORD-1' }, { lat: -27.4670, lng: 153.0210, label: 'ORD-2' }] };
    const { sandbox, log } = makeSandbox({ navigating: true, R_LANG: 'en', navRoute, navTarget, localStorage: { length: 0, key: () => null, getItem: () => null } });
    vm.createContext(sandbox);
    vm.runInContext(enhanceJs, sandbox);
    assert(log.nav.length >= 1, '导航中启动即同步快照');
    const snap = JSON.parse(log.nav[log.nav.length - 1]);
    assert(snap.active === true && snap.lang === 'en-AU' && snap.arriveRadius === 120, 'active/lang/arriveRadius 正确');
    assert(snap.coords.length >= 2 && snap.coords.length <= 4, '折线抽稀后保留 ' + snap.coords.length + ' 点');
    assert(snap.steps.length === 2 && snap.steps[0].along === 150 && snap.steps[1].along === 300, '步骤 along 按 leg 起点累加: ' + JSON.stringify(snap.steps));
    assert(snap.stops.length === 2 && snap.stops[0].label === 'ORD-1', '站点坐标与标签');
    assert(snap.stopAlong.length === 2 && snap.stopAlong[1] === 300, 'stopAlong 对齐时一并下发');
    // 再次 tick 不变不重复发送
    const n = log.nav.length;
    log.intervals.forEach((it) => it.fn());
    assert(log.nav.length === n, '快照未变化时不重复 syncState');
    // 停止导航后发 active:false
    sandbox.navIsNavigating = () => false;
    log.intervals.forEach((it) => it.fn());
    assert(JSON.parse(log.nav[log.nav.length - 1]).active === false, '退出导航后同步 active:false');
  }

  console.log('case 6: P1 退后台状态采集 JS_COLLECT_STATE');
  {
    const { sandbox } = makeSandbox({ navigating: true, R_LANG: 'zh-Hant', localStorage: { length: 1, key: () => 'bris_loc_share_on:kobe', getItem: () => '1' } });
    vm.createContext(sandbox);
    const out = JSON.parse(vm.runInContext(collectJs, sandbox));
    assert(out.locShare === true, 'locShare=true（位置共享开关开）');
    assert(out.rider === 'kobe', 'rider 采集');
    assert(out.assigned.length === 1 && out.assigned[0] === 'ORD-1', 'assigned 仅取本人 assigned 订单: ' + JSON.stringify(out.assigned));
    assert(out.lang === 'zh-TW', 'R_LANG=zh-Hant → zh-TW');
    assert(out.nav === true, 'nav=true（导航中）');
    const { sandbox: sb2 } = makeSandbox({ navigating: false, localStorage: { length: 0, key: () => null, getItem: () => null } });
    vm.createContext(sb2);
    const out2 = JSON.parse(vm.runInContext(collectJs, sb2));
    assert(out2.locShare === false && out2.nav === false && out2.assigned.length === 1, '未共享/未导航时对应 false，基线仍带当前 assigned');
  }

  console.log('\n全部通过（' + passed + ' 项断言）');
}

run().catch((e) => { console.error(e); process.exit(1); });