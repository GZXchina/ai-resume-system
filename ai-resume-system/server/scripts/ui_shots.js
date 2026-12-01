/* UI 设计稿截图：逐页打开系统全部 13 个页面，按视口与整页两种方式各截一张，输出到 docs/screenshots/ui/。
   用法：node ui_shots.js（默认 BASE=http://localhost:8080，可用 BASE 环境变量覆盖） */
const { spawn } = require('child_process');
const fs = require('fs');
const path = require('path');

const CANDIDATES = [
  'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe',
  'C:\\Program Files\\Microsoft\\Edge\\Application\\msedge.exe',
  'C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe',
  'C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe'
];
const BROWSER = process.env.EDGE_PATH || CANDIDATES.find((p) => fs.existsSync(p));
const PROFILE = path.join(process.env.TEMP || '/tmp', 'ui-shots-' + Date.now());
const PORT = 9336;
const BASE = process.env.BASE || 'http://localhost:8080';
const OUT = path.resolve(__dirname, '../../../docs/screenshots/ui');
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// 页面清单：文件名、地址、进入后等待的选择器（保证数据已渲染）
const PAGES = [
  ['00-登录页', '/index.html', '#loginBtn'],
  ['01-工作台', '/student/dashboard.html', '#statResumes'],
  ['02-我的简历', '/student/resumes.html', '#resumeGrid .card, #resumeGrid .empty'],
  ['03-简历编辑', '/student/resume-edit.html', '#resumeForm'],
  ['04-岗位管理', '/student/jobs.html', '#matchResumeSelect'],
  ['05-简历分析', '/student/analysis.html', '#resumeSelect, #resumePicker .picker-btn, #startBtn'],
  ['06-分析记录', '/student/records.html', '#recordsBody tr, #recordsBody .empty, #recordsBody'],
  ['07-版本管理', '/student/versions.html', 'body'],
  ['08-简历对比', '/student/compare.html', '#compareBtn'],
  ['09-API控制台', '/student/api-console.html', '#newBtn'],
  ['10-管理端概览', '/admin/dashboard.html', '#qualityStats .stat-card'],
  ['11-用户管理', '/admin/users.html', 'body'],
  ['12-任务监管', '/admin/tasks.html', 'body']
];

async function main() {
  fs.mkdirSync(OUT, { recursive: true });
  const proc = spawn(BROWSER, ['--headless=new', `--remote-debugging-port=${PORT}`, `--user-data-dir=${PROFILE}`,
    '--no-first-run', '--no-default-browser-check', '--disable-gpu', '--window-size=1440,900', '--hide-scrollbars', 'about:blank'], { stdio: 'ignore' });
  let ver = null;
  for (let i = 0; i < 40; i++) { try { ver = await (await fetch(`http://127.0.0.1:${PORT}/json/version`)).json(); break; } catch (e) { await sleep(300); } }
  if (!ver) throw new Error('浏览器 CDP 未就绪');
  const target = await (await fetch(`http://127.0.0.1:${PORT}/json/new?url=about:blank`, { method: 'PUT' })).json();
  const ws = new WebSocket(target.webSocketDebuggerUrl);
  await new Promise((res, rej) => { ws.onopen = res; ws.onerror = rej; });
  let seq = 0; const pending = new Map(); const pageErrors = [];
  ws.onmessage = (ev) => { const m = JSON.parse(ev.data);
    if (m.id && pending.has(m.id)) { const p = pending.get(m.id); pending.delete(m.id); m.error ? p.reject(new Error(m.error.message)) : p.resolve(m.result); }
    else if (m.method === 'Runtime.exceptionThrown') { const d = m.params.exceptionDetails || {}; pageErrors.push((d.exception && d.exception.description) || d.text || '未知异常'); } };
  const send = (method, params = {}) => new Promise((resolve, reject) => { const id = ++seq; pending.set(id, { resolve, reject }); ws.send(JSON.stringify({ id, method, params })); });
  await send('Page.enable'); await send('Runtime.enable');
  const evaluate = async (expression) => { const r = await send('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true }); if (r.exceptionDetails) throw new Error((r.exceptionDetails.text || 'JS 异常') + ' :: ' + expression); return r.result ? r.result.value : undefined; };
  const waitFor = async (fn, desc, timeout = 20000) => { const s = Date.now(); let last; while (Date.now() - s < timeout) { try { if (await fn()) return true; } catch (e) { last = e; } await sleep(300); } throw new Error(`超时等待：${desc}${last ? ' / ' + last.message : ''}`); };
  const goto = async (url) => { await send('Page.navigate', { url }); await waitFor(async () => { try { return await evaluate('document.readyState === "complete"'); } catch (e) { return false; } }, '页面加载 ' + url); };
  const shot = async (name, fullPage) => {
    if (fullPage) {
      const { cssContentSize } = await send('Page.getLayoutMetrics');
      await send('Emulation.setDeviceMetricsOverride', { width: 1440, height: Math.min(6000, Math.ceil(cssContentSize.height)), deviceScaleFactor: 1, mobile: false });
    }
    const { data } = await send('Page.captureScreenshot', { format: 'png', captureBeyondViewport: !!fullPage });
    fs.writeFileSync(path.join(OUT, name + (fullPage ? '-整页' : '') + '.png'), Buffer.from(data, 'base64'));
    if (fullPage) await send('Emulation.clearDeviceMetricsOverride');
  };

  // 登录页（未登录态）
  await goto(BASE + '/index.html');
  await sleep(1500); // 等玻璃背景与入场动画
  await shot('00-登录页', false);
  // 学生登录
  await evaluate(`document.querySelector('#fillStudent').click(); document.querySelector('#loginBtn').click();`);
  await waitFor(async () => (await evaluate('location.pathname')).includes('dashboard'), '登录跳转');
  for (const [name, p, sel] of PAGES.slice(1, 10)) {
    await goto(BASE + p);
    await waitFor(async () => await evaluate(`!!document.querySelector(${JSON.stringify(sel)})`), name + ' 渲染');
    await sleep(1600); // 等 reveal 动画与玻璃背景稳定
    await shot(name, false);
    await shot(name, true);
  }
  // 切管理员
  await evaluate(`(async () => { const r = await fetch('/api/auth/login', { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ account: 'admin', password: 'admin123' }) }).then(x => x.json()); if (r.code === 0) localStorage.setItem('ars_session', JSON.stringify(r.data)); return r.code; })()`);
  for (const [name, p, sel] of PAGES.slice(10)) {
    await goto(BASE + p);
    await waitFor(async () => await evaluate(`!!document.querySelector(${JSON.stringify(sel)})`), name + ' 渲染');
    await sleep(1600);
    await shot(name, false);
    await shot(name, true);
  }
  console.log('UI_SHOTS_DONE', JSON.stringify({ pages: PAGES.length, pageErrors }));
  ws.close(); proc.kill(); process.exit(0);
}
main().catch((e) => { console.error('FAILED', e.message); process.exit(1); });
