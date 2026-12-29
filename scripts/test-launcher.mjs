// 本地回归：用 jsdom 加载 www/index.html，验证「选站点 → 点进入脚夫端」的点击链路真的会跳转（不需要真机）
// 运行： node scripts/test-launcher.mjs
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import path from 'node:path';
import { JSDOM, VirtualConsole } from 'jsdom';

const root = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '..');
const rawHtml = readFileSync(path.join(root, 'www', 'index.html'), 'utf8');

// 测试专用：把 location.replace 换成可记录的 __nav（jsdom 不支持真实导航）
const testHtml = rawHtml.replace(
  '<script>\n(function () {',
  '<script>window.__navCalls=[];window.__errors=[];window.onerror=function(m){window.__errors.push(String(m))};window.__nav=function(u){window.__navCalls.push(u)};</script>\n<script>\n(function () {'
).replaceAll('location.replace(', '__nav(');

if (!testHtml.includes('__navCalls')) throw new Error('未能注入测试钩子，请检查 index.html 结构');

let failed = 0;
function check(name, cond, extra = '') {
  if (cond) console.log(`  PASS  ${name}`);
  else { failed++; console.log(`  FAIL  ${name} ${extra}`); }
}

function load({ savedCfg = null, search = '' } = {}) {
  const virtualConsole = new VirtualConsole();
  virtualConsole.on('jsdomError', (e) => { if (!/Not implemented: navigation/.test(e.message)) console.error('[jsdomError]', e.message); });
  const dom = new JSDOM(testHtml, {
    url: `https://localhost/index.html${search}`,
    runScripts: 'dangerously',
    pretendToBeVisual: true,
    virtualConsole,
    beforeParse(window) {
      if (savedCfg) window.localStorage.setItem('bris_courier_shell_cfg_v1', JSON.stringify(savedCfg));
    },
  });
  return dom;
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// 1) 首次启动：选预设站点 → 点「进入脚夫端」
{
  console.log('case 1: 首次启动选预设站点并进入');
  const dom = load();
  const d = dom.window.document;
  check('选择页可见 / 启动页隐藏', !d.getElementById('pickerView').classList.contains('hidden') && d.getElementById('splashView').classList.contains('hidden'));
  check('未选站点时按钮禁用', d.getElementById('btnEnter').disabled === true);
  const cards = d.querySelectorAll('#presetCards .site');
  check('渲染 3 个预设站点', cards.length === 3);
  check('预设站点名称依次为 测试1 / 测试2 / 生产', [...cards].map((c) => c.querySelector('.nm').textContent).join('|') === '测试1|测试2|生产');
  check('选择页不显示任何网址', !/https?:\/\//i.test(d.getElementById('pickerView').textContent) && !/https?:\/\//i.test(d.getElementById('customInput').placeholder));
  cards[0].click();
  check('选中后按钮可用', d.getElementById('btnEnter').disabled === false);
  d.getElementById('btnEnter').click();
  const cfg = JSON.parse(dom.window.localStorage.getItem('bris_courier_shell_cfg_v1') || 'null');
  check('已保存站点配置', cfg && cfg.site === 'https://bris.one2free.top' && cfg.theme === 'courier2' && cfg.presetId === 'one2free', JSON.stringify(cfg));
  check('点击后触发跳转 app.html?theme=bris', dom.window.__navCalls[0] === 'https://bris.one2free.top/brisstore/courier/app.html?theme=bris', JSON.stringify(dom.window.__navCalls));
  check('无脚本错误', dom.window.__errors.length === 0, JSON.stringify(dom.window.__errors));
  dom.window.close();
}

// 2) 切换经典主题
{
  console.log('case 2: 切换经典主题');
  const dom = load();
  const d = dom.window.document;
  d.querySelectorAll('#presetCards .site')[2].click();
  d.querySelector('#themeSeg button[data-theme="courier"]').click();
  d.getElementById('btnEnter').click();
  check('跳转 app.html?theme=classic', dom.window.__navCalls[0] === 'https://bris.ciggyrepublic01.com/brisstore/courier/app.html?theme=classic', JSON.stringify(dom.window.__navCalls));
  dom.window.close();
}

// 3) 自定义站点（不带协议、带路径）
{
  console.log('case 3: 自定义站点');
  const dom = load();
  const d = dom.window.document;
  const inp = d.getElementById('customInput');
  inp.value = 'bris.example.com/brisstore/courier/courier2.html';
  inp.dispatchEvent(new dom.window.Event('input', { bubbles: true }));
  check('填自定义地址后按钮可用', d.getElementById('btnEnter').disabled === false);
  d.getElementById('btnEnter').click();
  check('自定义站点归一化并跳转', dom.window.__navCalls[0] === 'https://bris.example.com/brisstore/courier/app.html?theme=bris', JSON.stringify(dom.window.__navCalls));
  dom.window.close();
}

// 4) 无效自定义地址给出提示
{
  console.log('case 4: 无效自定义地址');
  const dom = load();
  const d = dom.window.document;
  const inp = d.getElementById('customInput');
  inp.value = 'not a url';
  inp.dispatchEvent(new dom.window.Event('input', { bubbles: true }));
  check('无效地址时按钮禁用', d.getElementById('btnEnter').disabled === true);
  dom.window.close();
}

// 5) 已有配置：启动页自动进入 + 可切换站点
{
  console.log('case 5: 二次启动自动进入');
  const dom = load({ savedCfg: { site: 'https://bris.one2free.top', theme: 'courier2', presetId: 'one2free' } });
  const d = dom.window.document;
  check('启动页可见 / 选择页隐藏', !d.getElementById('splashView').classList.contains('hidden') && d.getElementById('pickerView').classList.contains('hidden'));
  check('启动页只显示正在进入且不显示网址', d.getElementById('splashHint').textContent === '正在进入…' && !/https?:\/\//i.test(d.getElementById('splashView').textContent) && !d.getElementById('splashUrl'));
  await sleep(1700);
  check('1.5 秒后自动跳转 app.html', dom.window.__navCalls[0] === 'https://bris.one2free.top/brisstore/courier/app.html?theme=bris', JSON.stringify(dom.window.__navCalls));
  dom.window.close();
}

// 6) 启动页点「切换站点」→ 预选上次站点，再进入
{
  console.log('case 6: 启动页切换站点');
  const dom = load({ savedCfg: { site: 'https://bris.happin.me', theme: 'courier', presetId: 'happin' } });
  const d = dom.window.document;
  d.getElementById('btnChangeSite').click();
  check('切回选择页', !d.getElementById('pickerView').classList.contains('hidden') && d.getElementById('splashView').classList.contains('hidden'));
  check('渲染站点卡片并预选', d.querySelectorAll('#presetCards .site').length === 3 && !!d.querySelector('#presetCards .site.sel'));
  check('主题预选经典版', d.querySelector('#themeSeg button[data-theme="courier"]').classList.contains('on'));
  await sleep(1700);
  check('切换页面后不再自动跳转', dom.window.__navCalls.length === 0, JSON.stringify(dom.window.__navCalls));
  d.getElementById('btnEnter').click();
  check('手动点击进入成功', dom.window.__navCalls[0] === 'https://bris.happin.me/brisstore/courier/app.html?theme=classic', JSON.stringify(dom.window.__navCalls));
  dom.window.close();
}

// 7) 从安卓返回键菜单带 ?picker=1 进入
{
  console.log('case 7: ?picker=1 强制显示选择页');
  const dom = load({ savedCfg: { site: 'https://bris.one2free.top', theme: 'courier2', presetId: 'one2free' }, search: '?picker=1' });
  const d = dom.window.document;
  check('直接显示选择页', !d.getElementById('pickerView').classList.contains('hidden'));
  dom.window.close();
}

// 8) 启动页「检查更新 / 重新安装」→ 调原生外部浏览器打开发现在站点的 /brisapp，并取消自动跳转
{
  console.log('case 8: 启动页检查更新（Android 原生接口 BrisNativeApp）');
  const dom = load({ savedCfg: { site: 'https://bris.one2free.top', theme: 'courier2', presetId: 'one2free' } });
  const d = dom.window.document;
  dom.window.__extCalls = [];
  dom.window.BrisNativeApp = { openExternal: (u) => dom.window.__extCalls.push(u) };
  d.getElementById('btnCheckUpdate').click();
  check('调用原生 BrisNativeApp.openExternal 打开 /brisapp', dom.window.__extCalls[0] === 'https://bris.one2free.top/brisapp', JSON.stringify(dom.window.__extCalls));
  await sleep(1700);
  check('点检查更新后取消自动跳转 app.html', dom.window.__navCalls.length === 0, JSON.stringify(dom.window.__navCalls));
  check('无脚本错误', dom.window.__errors.length === 0, JSON.stringify(dom.window.__errors));
  dom.window.close();
}

// 9) 选择页「检查更新」→ iOS 走 webkit.messageHandlers.brisNative 的 app.openExternal
{
  console.log('case 9: 选择页检查更新（iOS 原生桥 app.openExternal）');
  const dom = load();
  const d = dom.window.document;
  dom.window.__iosMsgs = [];
  dom.window.webkit = { messageHandlers: { brisNative: { postMessage: (m) => dom.window.__iosMsgs.push(m) } } };
  d.querySelectorAll('#presetCards .site')[0].click();
  d.getElementById('btnCheckUpdate2').click();
  const m = dom.window.__iosMsgs[0];
  check('通过 brisNative 发送 app.openExternal + https 地址', !!m && m.name === 'app.openExternal' && m.url === 'https://bris.one2free.top/brisapp', JSON.stringify(m));
  check('未选站点时给提示不调用原生', (() => {
    const dom2 = load();
    const d2 = dom2.window.document;
    dom2.window.__extCalls = [];
    dom2.window.BrisNativeApp = { openExternal: (u) => dom2.window.__extCalls.push(u) };
    d2.getElementById('btnCheckUpdate2').click();
    const ok = dom2.window.__extCalls.length === 0 && d2.getElementById('errMsg').textContent.includes('请先选择');
    dom2.window.close();
    return ok;
  })());
  dom.window.close();
}

console.log(failed ? `\n${failed} 项失败` : '\n全部通过');
process.exit(failed ? 1 : 0);