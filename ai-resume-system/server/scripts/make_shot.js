/* 生成 OCR 测试素材：用 Edge CDP 将简历 HTML 截图为 PNG */
const { spawn } = require('child_process'); // 启动浏览器进程
const fs = require('fs'); // 写截图文件
const path = require('path'); // 拼路径

const EDGE = 'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe'; // 浏览器可执行文件路径
const PROFILE = path.join(process.env.TEMP || '/tmp', 'edge-cdp-shot-' + Date.now()); // 独立临时配置目录，避免复用旧状态
const PORT = 9337; // 调试端口，与 browser_check.js 的 9333 错开
const OUT = process.argv[2]; // 第一个参数：输出图片路径
const SRC = process.argv[3]; // 第二个参数：待截图的 HTML（本地路径或 http 地址）

// 简易延时
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// 立即执行的主流程
(async () => {
  if (!OUT || !SRC) throw new Error('usage: node make_shot.js <out.png> <source.html>'); // 参数不全时给出用法
  const proc = spawn(EDGE, [
    '--headless=new', `--remote-debugging-port=${PORT}`, `--user-data-dir=${PROFILE}`, // 无头模式 + 调试端口 + 独立配置
    '--no-first-run', '--no-default-browser-check', '--disable-gpu', // 跳过引导与 GPU
    '--window-size=1000,560', 'about:blank' // 初始窗口尺寸
  ], { stdio: 'ignore' });
  try {
    let ver = null; // CDP 就绪标记
    for (let i = 0; i < 40; i++) { // 最多等约 12 秒
      try { ver = await (await fetch(`http://127.0.0.1:${PORT}/json/version`)).json(); break; }
      catch (e) { await sleep(300); } // 未就绪就等一会
    }
    if (!ver) throw new Error('Edge CDP 未就绪'); // 超时失败
    const target = await (await fetch(`http://127.0.0.1:${PORT}/json/new?url=about:blank`, { method: 'PUT' })).json(); // 新开标签页
    const ws = new WebSocket(target.webSocketDebuggerUrl); // 连 CDP
    await new Promise((res, rej) => { ws.onopen = res; ws.onerror = rej; });
    let seq = 0; // 请求序号
    const pending = new Map(); // 未返回请求的回调表
    ws.onmessage = (ev) => {
      const msg = JSON.parse(ev.data);
      if (msg.id && pending.has(msg.id)) {
        const { resolve, reject } = pending.get(msg.id); // 取回回调
        pending.delete(msg.id);
        msg.error ? reject(new Error(msg.error.message)) : resolve(msg.result); // 协议错误转异常
      }
    };
    // 发送 CDP 命令并等响应
    const send = (method, params = {}) => new Promise((resolve, reject) => {
      const id = ++seq;
      pending.set(id, { resolve, reject });
      ws.send(JSON.stringify({ id, method, params }));
    });
    await send('Page.enable'); // 开启页面事件
    await send('Emulation.setDeviceMetricsOverride', { width: 960, height: 540, deviceScaleFactor: 1, mobile: false }); // 固定视口，保证每次截图尺寸一致
    const url = /^https?:\/\//.test(SRC) ? SRC : 'file:///' + SRC.replace(/\\/g, '/'); // 本地路径转成 file:// URL，并把反斜杠换成斜杠
    await send('Page.navigate', { url });
    await sleep(1200); // 等页面渲染与字体加载完成
    const { data } = await send('Page.captureScreenshot', { format: 'png' }); // 截取当前视口
    fs.writeFileSync(OUT, Buffer.from(data, 'base64')); // base64 解码后写文件
    console.log('SHOT', OUT, fs.statSync(OUT).size, 'bytes'); // 打印结果与文件大小
    ws.close(); // 断开 CDP
  } finally {
    proc.kill(); // 无论成败都要关掉浏览器
  }
})().catch((e) => { console.error(e.message); process.exit(1); }); // 失败时打印原因并以非零码退出
