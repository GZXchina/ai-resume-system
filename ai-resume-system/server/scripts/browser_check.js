/* 浏览器走查：Edge headless + CDP，验证登录、工作台、岗位匹配、敏感提醒、模拟面试、导入、对比、API 控制台 */
const { spawn } = require('child_process'); // 启动 Edge 子进程
const fs = require('fs'); // 写截图与临时样例文件
const path = require('path'); // 拼路径

const EDGE = process.env.EDGE_PATH || 'C:\\Program Files (x86)\\Microsoft\\Edge\\Application\\msedge.exe'; // 可用环境变量覆盖浏览器路径
const PROFILE = path.join(process.env.TEMP || '/tmp', 'edge-cdp-airesume-' + Date.now()); // 每次用独立临时配置目录，避免复用旧状态
const PORT = 9333; // 调试端口，避开常用端口
const BASE = 'http://localhost:8080'; // 被测服务地址
// 截图输出到项目根目录 docs/screenshots，避免硬编码本机绝对路径
const SHOT_DIR = path.resolve(__dirname, '../../../docs/screenshots');

// 简易延时，配合轮询使用
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// 主流程：起浏览器 → 连 CDP → 逐项走查并截图
async function main() {
  fs.mkdirSync(SHOT_DIR, { recursive: true }); // 截图目录不存在就创建
  const proc = spawn(EDGE, [
    '--headless=new', // 新版无头模式，支持完整渲染
    `--remote-debugging-port=${PORT}`, // 打开 CDP 调试端口
    `--user-data-dir=${PROFILE}`, // 独立配置目录
    '--no-first-run', // 跳过首次运行引导
    '--no-default-browser-check', // 跳过默认浏览器检查弹窗
    '--disable-gpu', // 无头环境关掉 GPU，避免驱动问题
    '--window-size=1440,1000', // 与页面设计宽度一致，截图更接近真实效果
    'about:blank' // 先开个空白页占位
  ], { stdio: 'ignore' }); // 不接管浏览器输出

  let ver = null; // 版本信息，拿到说明 CDP 已就绪
  for (let i = 0; i < 40; i++) { // 最多等约 12 秒
    try {
      ver = await (await fetch(`http://127.0.0.1:${PORT}/json/version`)).json();
      break; // 成功即跳出
    } catch (e) { await sleep(300); } // 还没起来就等一会再试
  }
  if (!ver) throw new Error('Edge CDP 未就绪'); // 超时未就绪直接失败

  const target = await (await fetch(`http://127.0.0.1:${PORT}/json/new?url=about:blank`, { method: 'PUT' })).json(); // 新建一个标签页
  const ws = new WebSocket(target.webSocketDebuggerUrl); // 用 Node 内置 WebSocket 连 CDP
  await new Promise((res, rej) => { ws.onopen = res; ws.onerror = rej; }); // 等连接建立

  let seq = 0; // 请求序号
  const pending = new Map(); // 未返回的请求：id → {resolve, reject}
  const events = []; // 收到的事件方法名
  const pageErrors = []; // 页面内未捕获的异常
  ws.onmessage = (ev) => {
    const msg = JSON.parse(ev.data);
    if (msg.id && pending.has(msg.id)) {
      const { resolve, reject } = pending.get(msg.id); // 取回该请求的回调
      pending.delete(msg.id);
      msg.error ? reject(new Error(msg.error.message)) : resolve(msg.result); // 有 error 字段即协议层失败
    } else if (msg.method) {
      events.push(msg.method); // 记录事件名，便于排查
      if (msg.method === 'Runtime.exceptionThrown') {
        const d = msg.params.exceptionDetails || {};
        pageErrors.push((d.exception && d.exception.description) || d.text || '未知异常'); // 收集异常描述
      }
    }
  };
  // 发一条 CDP 命令并等待对应响应
  const send = (method, params = {}) => new Promise((resolve, reject) => {
    const id = ++seq;
    pending.set(id, { resolve, reject });
    ws.send(JSON.stringify({ id, method, params }));
  });

  await send('Page.enable'); // 开启页面事件
  await send('Runtime.enable'); // 开启运行时事件（才能收到异常通知）

  // 在页面里执行表达式并取回值
  const evaluate = async (expression) => {
    const r = await send('Runtime.evaluate', { expression, returnByValue: true, awaitPromise: true }); // 等 Promise 结果并转成普通值
    if (r.exceptionDetails) throw new Error((r.exceptionDetails.text || 'JS 异常') + ' :: ' + expression); // 执行报错直接抛出并带上表达式
    return r.result ? r.result.value : undefined;
  };

  // 轮询等待条件成立，超时抛错
  const waitFor = async (fn, desc, timeout = 20000) => {
    const start = Date.now();
    let lastErr; // 记录最后一次异常，便于报错时定位
    while (Date.now() - start < timeout) {
      try {
        if (await fn()) return true; // 条件成立
      } catch (e) { lastErr = e; } // 页面还没准备好时的异常先记下，继续等
      await sleep(300);
    }
    throw new Error(`超时等待：${desc}${lastErr ? ' / ' + lastErr.message : ''}`);
  };

  // 打开指定地址并等待加载完成
  const goto = async (url) => {
    events.length = 0; // 清空上一页的事件记录
    await send('Page.navigate', { url });
    await waitFor(async () => {
      try { return await evaluate('document.readyState === "complete"'); } catch (e) { return false; } // 导航中执行可能报错，视为未完成
    }, '页面加载 ' + url);
  };

  // 截图并写入文件
  const shot = async (name, fullPage = false) => {
    const { data } = await send('Page.captureScreenshot', {
      format: 'png',
      captureBeyondViewport: fullPage // 是否截整页
    });
    const file = path.join(SHOT_DIR, name + '.png');
    fs.writeFileSync(file, Buffer.from(data, 'base64')); // CDP 返回 base64，需解码
    console.log('SHOT', file);
  };

  const out = {}; // 各处断言结果的汇总，最后打印

  // 1) 登录
  await goto(BASE + '/index.html');
  await evaluate(`document.querySelector('#fillStudent').click(); document.querySelector('#loginBtn').click();`); // 一键填充学生账号并登录
  await waitFor(async () => {
    try { return (await evaluate('location.pathname')).includes('/student/dashboard.html'); } catch (e) { return false; }
  }, '登录跳转');
  await waitFor(async () => /^\d+$/.test(String(await evaluate(`(document.querySelector('#statResumes')||{}).textContent||''`)).trim()), '工作台统计加载'); // 统计数字出来说明接口已回
  out.dashboard = {
    resumes: await evaluate(`document.querySelector('#statResumes').textContent`), // 简历数
    jobs: await evaluate(`document.querySelector('#statJobs').textContent`), // 岗位数
    analyses: await evaluate(`document.querySelector('#statAnalyses').textContent`), // 分析数
    recentRows: await evaluate(`document.querySelectorAll('#recentAnalyses tbody tr').length`) // 最近分析行数
  };
  await sleep(1400); // 等待 reveal 入场动画结束再截图
  await shot('01-工作台');

  // 2) 岗位管理：按简历匹配度排序
  await goto(BASE + '/student/jobs.html');
  await waitFor(async () => await evaluate(`(() => { const s=document.querySelector('#matchResumeSelect'); return s && !s.disabled && s.options.length>1; })()`), '简历下拉加载');
  // 优先选 id 为 1 的简历，没有就选第一个有值的选项，并触发 change 让页面重新匹配
  const resumeId = await evaluate(`(() => { const s=document.querySelector('#matchResumeSelect'); const o=[...s.options].find(x=>x.value==='1') || [...s.options].find(x=>x.value); s.value=o.value; s.dispatchEvent(new Event('change')); return o.value; })()`);
  await waitFor(async () => await evaluate(`document.querySelector('#jobsBody').textContent.includes('覆盖')`), '匹配度渲染');
  out.jobs = {
    resumeId, // 实际使用的简历 id
    countText: await evaluate(`document.querySelector('#jobCount').innerText`), // 计数文案
    countHTML: await evaluate(`document.querySelector('#jobCount').outerHTML.slice(0,300)`), // 结构片段，便于核对高亮
    rows: await evaluate(`[...document.querySelectorAll('#jobsBody tr')].map(tr => tr.querySelector('.cell-main').textContent.trim() + '|' + (tr.children[2] ? tr.children[2].textContent.trim().replace(/\\s+/g,' ') : ''))`) // 每行的岗位名与匹配度
  };
  await shot('02-岗位匹配度');

  // 3) 敏感信息提醒（按名称查找演示简历，避免硬编码主键）
  const sensitiveId = await evaluate(`(async () => {
    const s = JSON.parse(localStorage.getItem('ars_session') || '{}');
    const r = await fetch('/api/resumes', { headers: { 'X-Token': s.token } }).then(x => x.json());
    const hit = (r.data || []).find(x => x.name.includes('敏感信息示例'));
    return hit ? hit.id : null;
  })()`);
  if (sensitiveId) {
    await goto(BASE + '/student/resume-edit.html?id=' + sensitiveId);
    await waitFor(async () => await evaluate(`document.querySelector('#sensitiveBox').textContent.includes('敏感信息')`), '敏感信息提示');
    out.sensitive = await evaluate(`document.querySelector('#sensitiveBox').textContent.replace(/\\s+/g,' ').slice(0,200)`); // 取提示文案前 200 字
    await shot('03-敏感信息提醒');
  } else {
    out.sensitive = 'SKIP：未找到「敏感信息示例」简历'; // 数据缺失时记录跳过原因，不视为失败
    console.log(out.sensitive);
  }

  // 4) 分析结果 + 模拟面试题
  await goto(BASE + '/student/analysis.html?task=a1');
  await waitFor(async () => await evaluate(`!!document.querySelector('[data-act="interview"]')`), '分析结果渲染');
  out.analysis = await evaluate(`({ score: (document.querySelector('.score-num')||{}).textContent, missing: document.querySelectorAll('.chip--missing').length })`); // 得分与缺失关键词数量
  await evaluate(`document.querySelector('[data-act="interview"]').click()`); // 点「模拟面试」
  await waitFor(async () => await evaluate(`!!document.querySelector('.modal') && document.querySelectorAll('.modal .list-item').length > 5`), '面试题弹窗');
  out.interview = {
    count: await evaluate(`document.querySelectorAll('.modal .list-item').length`), // 题目数量
    first: await evaluate(`document.querySelector('.modal .list-item-title').textContent.trim().slice(0,80)`) // 第一题标题
  };
  await shot('04-模拟面试题');

  // 5) 文件导入（FR-RESUME-04）：通过 CDP 设置文件后触发 change
  const sampleFile = path.join(process.env.TEMP || '/tmp', 'browser-import-sample.txt'); // 临时样例文件
  fs.writeFileSync(sampleFile, [
    '林知远',
    '求职意向：Java 后端开发实习生',
    '电话：13812345678 邮箱：linzhiyuan@example.com',
    '个人简介',
    '软件工程本科在读，熟悉 Java、Spring Boot 与 MySQL，参与校园二手交易平台开发。',
    '技能清单',
    'Java、Spring Boot、MySQL、Redis',
    '项目经历',
    '校园二手交易平台',
    '2025.03 - 2025.09 负责订单模块，使用 Spring Boot。',
    '教育经历',
    '江南大学 软件工程 本科'
  ].join('\n'), 'utf8'); // 内容覆盖姓名、意向、联系方式、简介、技能、项目，便于验证识别效果
  await goto(BASE + '/student/resume-edit.html');
  await waitFor(async () => await evaluate(`!!document.querySelector('#importFile')`), '导入按钮渲染');
  await send('DOM.enable'); // 开启 DOM 域，才能按节点设置文件
  const doc = await send('DOM.getDocument'); // 取文档根节点
  const fileNode = await send('DOM.querySelector', { nodeId: doc.root.nodeId, selector: '#importFile' }); // 定位文件输入框
  await send('DOM.setFileInputFiles', { files: [sampleFile], nodeId: fileNode.nodeId }); // 绕过系统文件对话框直接塞文件
  await evaluate(`document.querySelector('#importFile').dispatchEvent(new Event('change'))`); // 手动触发 change 让页面处理
  await waitFor(async () => await evaluate(`!!document.querySelector('.modal') && document.querySelector('.modal').textContent.includes('导入简历草稿')`), '导入草稿弹窗');
  out.importDraft = {
    hasName: await evaluate(`document.querySelector('.modal').textContent.includes('林知远')`), // 是否识别出姓名
    hasProject: await evaluate(`document.querySelector('.modal').textContent.includes('校园二手交易平台')`) // 是否识别出项目
  };
  await sleep(400);
  await shot('05-简历导入');
  await evaluate(`document.querySelector('.modal [data-act="apply"]').click()`); // 点「填入表单」
  await waitFor(async () => await evaluate(`document.querySelector('#fullName').value === '林知远'`), '导入结果填入表单');
  out.importApplied = await evaluate(`({
    name: document.querySelector('#fullName').value,
    target: document.querySelector('#jobTarget').value,
    skills: document.querySelector('#skillsInput').value
  })`); // 回读表单，确认真的填进去了

  // 6) 多简历对比（FR-JOB-03）
  await goto(BASE + '/student/compare.html?job=1&resumeIds=1,2');
  await waitFor(async () => await evaluate(`(() => { const s=document.querySelector('#jobSelect'); return s && !s.disabled && document.querySelectorAll('.pick-box').length >= 2; })()`), '对比页加载岗位与简历');
  await evaluate(`document.querySelector('#compareBtn').click()`); // 触发对比
  await waitFor(async () => await evaluate(`document.querySelectorAll('#compareResult tbody tr').length >= 2`), '对比结果渲染');
  out.compare = {
    rows: await evaluate(`[...document.querySelectorAll('#compareResult tbody tr')].map(tr => tr.querySelector('.cell-main').textContent.trim().replace(/\\s+/g,' '))`), // 各简历行
    summary: await evaluate(`document.querySelector('#compareResult .banner').textContent.replace(/\\s+/g,' ').slice(0,120)`) // 结论横幅文案
  };
  await evaluate(`document.querySelector('#compareResult').scrollIntoView({ block: 'start' })`); // 滚到结果区，截图才拍得到
  await sleep(500);
  await shot('06-简历对比');

  // 7) API 控制台（v2.0）：新建 → 测试请求 → 保存 → 调用 → 截图 → 清理
  await goto(BASE + '/student/api-console.html');
  await waitFor(async () => await evaluate(`!!document.querySelector('#newBtn') && !!document.querySelector('#apiBody')`), 'API 控制台加载');
  await evaluate(`document.querySelector('#newBtn').click()`); // 打开新建弹窗
  await waitFor(async () => await evaluate(`!!document.querySelector('#edName')`), '配置弹窗打开');
  await evaluate(`(() => {
    document.querySelector('#edName').value = '走查-站点首页';
    document.querySelector('#edUrl').value = 'http://localhost:8080/index.html';
    document.querySelector('#edGroup').value = '走查';
    return true;
  })()`); // 填一条最简配置：请求本站首页
  await evaluate(`document.querySelector('.modal [data-act="test"]').click()`); // 先测试连通性
  await waitFor(async () => await evaluate(`(() => { const r = document.querySelector('#modalResult');
    return r && !r.classList.contains('hidden') && r.textContent.includes('状态码'); })()`), '测试请求结果');
  out.apiConsole = {
    tested: await evaluate(`document.querySelector('#modalResult').textContent.replace(/\\s+/g,' ').slice(0,140)`) // 测试结果摘要
  };
  await evaluate(`document.querySelector('.modal [data-act="save"]').click()`); // 保存配置
  await waitFor(async () => await evaluate(`!document.querySelector('.modal')
    && document.querySelector('#apiBody').textContent.includes('走查-站点首页')`), '保存后列表刷新');
  await evaluate(`document.querySelector('#apiBody tr [data-act="test"]').click()`); // 在列表里直接调用
  await waitFor(async () => await evaluate(`(() => { const r = document.querySelector('#invokeResult');
    return r && !r.classList.contains('hidden') && r.textContent.includes('状态码'); })()`), '调用结果渲染');
  out.apiConsole.invoked = await evaluate(`document.querySelector('#invokeResult').textContent.replace(/\\s+/g,' ').slice(0,160)`); // 调用结果摘要
  out.apiConsole.snippet = await evaluate(`document.querySelector('#snippet').textContent.includes('invokeByName')`); // 代码片段是否给出按名称调用的示例
  await evaluate(`document.querySelector('#invokeResult').scrollIntoView({ block: 'center' })`);
  await sleep(3000); // 等提示条（2.6s）淡出后再截图
  await shot('09-API控制台');
  // 清理走查数据，避免污染演示环境
  out.apiConsole.cleaned = await evaluate(`(async () => {
    const s = JSON.parse(localStorage.getItem('ars_session') || '{}');
    const r = await fetch('/api/user-apis', { headers: { 'X-Token': s.token } }).then(x => x.json());
    const hit = (r.data.items || []).find(x => x.name === '走查-站点首页');
    if (!hit) return 'NOT_FOUND';
    const d = await fetch('/api/user-apis/' + hit.id, { method: 'DELETE', headers: { 'X-Token': s.token } })
      .then(x => x.json());
    return d.code === 0 ? 'OK' : d.message;
  })()`);

  // 8) 其余页面扫一遍，收集 JS 异常（含管理员三页）
  for (const p of ['/student/resumes.html', '/student/resume-edit.html', '/student/jobs.html',
                   '/student/analysis.html', '/student/records.html', '/student/versions.html',
                   '/student/compare.html', '/student/api-console.html']) {
    await goto(BASE + p);
    await sleep(900); // 留出时间让页面脚本跑起来，异常才能被捕获
  }
  // 切到管理员会话，再扫后台页面
  await evaluate(`(async () => {
    const r = await fetch('/api/auth/login', { method: 'POST', headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify({ account: 'admin', password: 'admin123' }) }).then(x => x.json());
    if (r.code === 0) localStorage.setItem('ars_session', JSON.stringify(r.data));
    return r.code;
  })()`);
  await goto(BASE + '/admin/dashboard.html');
  await waitFor(async () => await evaluate(`document.querySelectorAll('#qualityStats .stat-card').length === 4
    && !document.querySelector('#qualityBadge').textContent.includes('统计中')`), '管理端质量看板'); // 四个统计卡都渲染完且状态角标不再是「统计中」
  out.adminQuality = {
    badge: await evaluate(`document.querySelector('#qualityBadge').textContent.trim()`), // 状态角标
    usefulRate: await evaluate(`document.querySelector('#qualityStats .stat-value').textContent.trim()`), // 第一个统计值（有用率）
    topMissing: await evaluate(`document.querySelectorAll('#topMissing .chip').length`), // Top 缺失关键词数量
    system: await evaluate(`document.querySelector('#systemBody').textContent.replace(/\\s+/g,' ').slice(0,140)`) // 系统信息片段
  };
  await sleep(1400);
  await shot('07-管理端质量看板', true); // 整页截图

  // 9) AI 模型设置（FR-ADMIN-03）：清单加载、自定义模式切换、截图
  //    规则模式（未配置密钥 / 网关不可达）下页面会回落「自定义模型…」，此处按回落分支断言，不算失败
  await waitFor(async () => await evaluate(`(() => {
    const s = document.querySelector('#modelSelect');
    const badge = (document.querySelector('#modelBadge') || {}).textContent || '';
    return s && !s.disabled && (s.options.length > 5 || /未启用|未配置密钥|读取失败|自定义模型/.test(badge + s.textContent));
  })()`), '模型清单加载或回落');
  out.adminModel = {
    options: await evaluate(`document.querySelector('#modelSelect').options.length`), // 下拉选项数
    selected: await evaluate(`document.querySelector('#modelSelect').value`), // 当前选中值
    badge: await evaluate(`document.querySelector('#modelBadge').textContent.trim()`), // 状态角标
    hint: await evaluate(`document.querySelector('#modelHint').textContent.replace(/\\s+/g,' ').slice(0,120)`) // 提示文案
  };
  const initialState = await evaluate(`document.querySelector('#modelSelect').value`); // 记住初始值，后面还原
  out.adminModel.customVisible = await evaluate(`(() => {
    const s = document.querySelector('#modelSelect');
    s.value = '__custom__';
    s.dispatchEvent(new Event('change'));
    return !document.querySelector('#customField').classList.contains('hidden');
  })()`); // 切到「自定义模型」应显示输入框
  out.adminModel.customInputFilled = await evaluate(`document.querySelector('#customModelInput').value`); // 输入框是否已带默认值
  await evaluate(`(() => {
    const s = document.querySelector('#modelSelect');
    s.value = ${JSON.stringify(initialState)};
    s.dispatchEvent(new Event('change'));
    s.closest('.card').scrollIntoView({ block: 'center' });
  })()`); // 还原选择并滚到卡片位置
  await sleep(700);
  await shot('08-AI模型设置');
  for (const p of ['/admin/users.html', '/admin/tasks.html']) {
    await goto(BASE + p);
    await sleep(900); // 同样留时间跑脚本，收集异常
  }
  out.pageErrors = pageErrors; // 全程捕获的页面异常

  console.log('RESULT ' + JSON.stringify(out, null, 2)); // 输出汇总结果
  ws.close(); // 断开 CDP
  proc.kill(); // 关掉浏览器
}

// 顶层兜底：任何未捕获错误都以非零码退出，便于 CI 判定失败
main().catch(async (e) => {
  console.error('FAILED', e.message);
  try { process.exit(1); } catch (e2) { /* ignore */ }
});
