/* ============================================================
   api.js — 前端 API 客户端（对接 Spring Boot 后端）
   - 统一返回：{ code: 0, data } 成功；{ code: 1, message } 失败
   - 认证：登录后 token 存入 localStorage(ars_session)，请求头 X-Token
   - 凭证失效（HTTP 401）：清理本地会话并跳转登录页
   - 页面路径：/student/*.html、/admin/*.html，接口统一前缀 /api
   ============================================================ */

// 用 IIFE 包裹，内部实现不污染全局，只向外部暴露一个 window.Api
window.Api = (() => {
  const BASE = '/api'; // 所有接口的公共前缀
  const SESSION_KEY = 'ars_session'; // 本地会话的存储键（含 token 与用户信息）
  const TIMEOUT = 40000; // 普通请求默认超时 40 秒

  const ok = (data) => ({ code: 0, data }); // 构造成功结果，与后端返回体结构保持一致
  const fail = (message) => ({ code: 1, message }); // 构造失败结果

  // 读取本地会话；解析失败（脏数据、被手工改坏）时返回 null
  function session() {
    try { return JSON.parse(localStorage.getItem(SESSION_KEY) || 'null'); }
    catch (e) { return null; }
  }

  // 取当前令牌，未登录时返回空串
  function token() {
    const s = session();
    return s && s.token ? s.token : '';
  }

  // 凭证失效时清理会话并跳回登录页
  function toLogin() {
    try { localStorage.removeItem(SESSION_KEY); } catch (e) { /* 忽略隐私模式异常 */ }
    const path = location.pathname;
    if (path.endsWith('/index.html') || path === '/' || path.endsWith('/')) return; // 已在登录页就不再跳转，避免死循环
    location.replace('/index.html'); // 用 replace 避免用户回退到失效页面
  }

  // 核心请求方法：拼头、序列化、超时控制、统一解析返回体
  async function request(method, path, body, options = {}) {
    const headers = {}; // 本次请求的头
    const headersOverride = options.headers || {}; // 调用方可覆盖默认头
    Object.assign(headers, headersOverride);
    let payload; // 请求体字符串
    if (body !== undefined && body !== null) {
      headers['Content-Type'] = 'application/json'; // 有请求体才声明 JSON
      payload = JSON.stringify(body);
    }
    const t = token();
    if (t) headers['X-Token'] = t; // 已登录则带上令牌

    const controller = typeof AbortController !== 'undefined' ? new AbortController() : null; // 老浏览器兜底
    const timeout = options.timeout || TIMEOUT; // 允许单次调用覆盖超时
    const timer = controller ? setTimeout(() => controller.abort(), timeout) : null; // 到点主动中断
    let res; // fetch 的响应对象
    try {
      res = await fetch(BASE + path, {
        method,
        headers,
        body: payload,
        signal: controller ? controller.signal : undefined // 未启用控制器则不传信号
      });
    } catch (e) {
      if (e && e.name === 'AbortError') return fail('请求超时，请稍后重试'); // 超时被中断
      return fail('无法连接服务器，请确认后端已启动'); // 网络层失败
    } finally {
      if (timer) clearTimeout(timer); // 无论成功失败都清掉定时器，避免泄漏
    }

    if (res.status === 401) {
      toLogin(); // 令牌无效：直接踢回登录页
      return fail('登录状态已失效，请重新登录');
    }

    let json = null; // 解析后的响应体
    try { json = await res.json(); }
    catch (e) { return fail('服务返回内容格式异常'); } // 非 JSON 说明服务端出了异常

    if (res.status === 403) return fail(json.message || '无权访问该功能'); // 越权访问：用后端给的提示
    if (json && json.code === 0) return ok(json.data); // 业务成功：只把 data 交给上层
    return fail((json && json.message) || '请求失败，请稍后重试'); // 业务失败：透传提示
  }

  // 各 HTTP 方法的语法糖，POST/PUT/PATCH 未传体时给空对象，避免后端解析空 body 报错
  const get = (path, options) => request('GET', path, undefined, options);
  const post = (path, body, options) => request('POST', path, body === undefined ? {} : body, options);
  const put = (path, body, options) => request('PUT', path, body === undefined ? {} : body, options);
  const patch = (path, body, options) => request('PATCH', path, body === undefined ? {} : body, options);
  const del = (path, options) => request('DELETE', path, undefined, options);

  // 拼查询串：过滤掉 undefined / null / 空串，其余做 URL 编码
  const qs = (params) => {
    const usable = Object.entries(params || {}).filter(([, v]) => v !== undefined && v !== null && String(v) !== '');
    if (!usable.length) return ''; // 没有有效参数就不加问号
    return '?' + usable.map(([k, v]) => `${encodeURIComponent(k)}=${encodeURIComponent(v)}`).join('&');
  };

  /** multipart 上传（不设置 Content-Type，交给浏览器生成 boundary）
   *  扫描件 OCR 是同步调用，多页时可达 1~2 分钟，因此给一个明确的上限并提示超时原因 */
  const UPLOAD_TIMEOUT_MS = 180000; // 上传/OCR 专用超时 3 分钟

  // 文件上传：单独实现，因为不能设 Content-Type（否则 boundary 会丢），且超时更长
  async function upload(path, formData, timeoutMs = UPLOAD_TIMEOUT_MS) {
    const headers = {}; // 上传只带头牌，不设内容类型
    const t = token();
    if (t) headers['X-Token'] = t;
    const controller = new AbortController(); // 上传一定需要中断能力
    const timer = setTimeout(() => controller.abort(), timeoutMs);
    let res;
    try {
      res = await fetch(BASE + path, { method: 'POST', headers, body: formData, signal: controller.signal });
    } catch (e) {
      if (e && e.name === 'AbortError') {
        return fail('解析超时（超过 ' + Math.round(timeoutMs / 1000)
          + ' 秒），扫描件页数较多时请重试，或改用可复制文字的 PDF/DOCX'); // 超时提示给出替代方案
      }
      return fail('无法连接服务器，请确认后端已启动');
    } finally {
      clearTimeout(timer); // 清理定时器
    }
    if (res.status === 401) {
      toLogin(); // 凭证失效
      return fail('登录状态已失效，请重新登录');
    }
    let json = null;
    try { json = await res.json(); }
    catch (e) { return fail('服务返回内容格式异常'); }
    if (json && json.code === 0) return ok(json.data); // 上传成功
    return fail((json && json.message) || '上传失败，请稍后重试'); // 上传失败
  }

  /* ---------------- Auth ---------------- */
  const AuthAPI = {
    // 登录：成功后把返回的用户信息与令牌一起写入本地会话
    async login({ account, password }) {
      const res = await post('/auth/login', { account, password });
      if (res.code === 0 && res.data && res.data.token) {
        localStorage.setItem(SESSION_KEY, JSON.stringify(res.data)); // 后续请求从会话里取 token
      }
      return res;
    },
    // 注册：只回显账号，不自动登录
    async register({ account, password, name }) {
      return post('/auth/register', { account, password, name });
    },
    // 登出：先通知服务端吊销令牌，再清本地会话；网络失败也要清，否则用户会卡在已登录态
    async logout() {
      try { await post('/auth/logout'); } catch (e) { /* 网络异常不阻塞退出 */ }
      try { localStorage.removeItem(SESSION_KEY); } catch (e) { /* 忽略 */ }
      return ok({});
    },
    // 刷新页面后恢复会话：用本地令牌换回最新用户信息
    async me() {
      return get('/auth/me');
    },
    /** 修改密码：成功后服务端吊销旧凭证并返回新 token，需写回本地会话 */
    async changePassword({ oldPassword, newPassword }) {
      return post('/auth/password', { oldPassword, newPassword }); // 调用方负责把新 token 写回 session
    }
  };

  /* ---------------- Resume ---------------- */
  const ResumeAPI = {
    // 简历列表，q 为可选关键词
    async list({ q = '' } = {}) {
      return get('/resumes' + qs({ q }));
    },
    // 简历详情（含技能、教育、项目与敏感信息提醒）
    async get(id) {
      return get('/resumes/' + encodeURIComponent(id)); // id 做编码，防止特殊字符破坏路径
    },
    // 保存：有 id 走 PUT 更新，无 id 走 POST 新建
    async save(payload) {
      const body = Object.assign({}, payload); // 复制一份，避免修改调用方的对象
      if (body.id) {
        const id = body.id;
        delete body.id; // 更新时 id 走路径，请求体里不重复带
        return put('/resumes/' + encodeURIComponent(id), body);
      }
      delete body.id; // 新建时清掉可能的空 id
      return post('/resumes', body);
    },
    // 版本历史
    async listVersions(resumeId) {
      return get('/resumes/' + encodeURIComponent(resumeId) + '/versions');
    },
    /** 从 PDF/DOCX/TXT 导入简历草稿（FR-RESUME-04），不直接保存
     *  opts.ocr=true 走「OCR 识别」入口（FR-RESUME-05）：图片与 PDF 一律交给视觉模型识别 */
    async importFile(file, opts = {}) {
      const form = new FormData(); // multipart 表单
      form.append('file', file);
      const query = opts && opts.ocr ? '?ocr=true' : ''; // 入口标识放在查询串，multipart 体不动
      return upload('/resumes/import' + query, form);
    },
    /** OCR 能力状态（FR-RESUME-05）：{ available, enabled, model, maxPages, message }，不含密钥 */
    async ocrStatus() {
      return get('/resumes/ocr/status');
    },
    /** 删除简历：单份也走批量接口，减少一个后端端点 */
    async remove(id) {
      return post('/resumes/batch-delete', { ids: [id] });
    },
    // 批量删除
    async removeMany(ids) {
      return post('/resumes/batch-delete', { ids });
    },
    /** 导出简历：返回 { fileName, format, content }，由页面生成 Blob 触发下载 */
    async exportFile(id, format = 'md') {
      return get('/resumes/' + encodeURIComponent(id) + '/export' + qs({ format }));
    }
  };

  /* ---------------- Job ---------------- */
  const JobAPI = {
    // 岗位列表
    async list({ q = '' } = {}) {
      return get('/jobs' + qs({ q }));
    },
    // 岗位详情
    async get(id) {
      return get('/jobs/' + encodeURIComponent(id));
    },
    // 保存：有 id 走更新，无 id 走新建
    async save(payload) {
      const body = Object.assign({}, payload); // 复制后操作
      if (body.id) {
        const id = body.id;
        delete body.id;
        return put('/jobs/' + encodeURIComponent(id), body);
      }
      delete body.id;
      return post('/jobs', body);
    },
    /** 按简历匹配度排序（FR-JOB-02）；未选择简历时等同于普通列表 */
    async match({ resumeId, q = '' } = {}) {
      if (!resumeId) return this.list({ q }); // 没有基准简历就退回普通列表
      return get('/jobs/match' + qs({ resumeId, q }));
    },
    /** 多简历对比（FR-JOB-03）：同一岗位下 2~3 份简历 */
    async compare({ jobId, resumeIds } = {}) {
      return get('/jobs/' + encodeURIComponent(jobId) + '/resumes/compare'
        + qs({ resumeIds: (resumeIds || []).join(',') })); // 简历 id 列表拼成逗号串传后端
    }
  };

  /* ---------------- Analysis ---------------- */
  const AnalysisAPI = {
    // 发起分析任务：绑定简历与岗位，demo 可附带演示数据
    async create({ resumeId, jobId, demo = {} }) {
      return post('/analyses', { resumeId, jobId, demo });
    },
    // 查询任务状态与结果（前端轮询用）
    async get(id) {
      return get('/analyses/' + encodeURIComponent(id));
    },
    // 任务列表，可按状态与关键词过滤
    async list({ status = '', q = '' } = {}) {
      return get('/analyses' + qs({ status, q }));
    },
    // 提交反馈：有用/无用与文字备注
    async feedback(id, { type, note }) {
      return post('/analyses/' + encodeURIComponent(id) + '/feedback', { type, note });
    },
    // 采纳建议生成新版本
    async createVersion(id, { note, summary, skills, projects }) {
      return post('/analyses/' + encodeURIComponent(id) + '/versions', { note, summary, skills, projects });
    },
    /** 生成模拟面试题（FR-INTERVIEW-01，需成功的分析任务） */
    async interview(id) {
      return post('/analyses/' + encodeURIComponent(id) + '/interview');
    }
  };

  /* ---------------- Version ---------------- */
  const VersionAPI = {
    // 对比同一简历的两个版本
    async compare(resumeId, a, b) {
      return get('/resumes/' + encodeURIComponent(resumeId) + '/versions/compare' + qs({ a, b }));
    }
  };

  /* ---------------- AI ---------------- */
  const AiAPI = {
    /** 可选模型清单（学生端）：{ models:[{id,name}], current, available, note } */
    async models() {
      return get('/ai/models'); // 学生只能看清单，配置与密钥在后台
    }
  };

  /* ---------------- Admin ---------------- */
  const AdminAPI = {
    // 用户列表（仅学生），可按关键词搜索
    async users({ q = '' } = {}) {
      return get('/admin/users' + qs({ q }));
    },
    // 启用/禁用账号
    async toggleUser(id) {
      return patch('/admin/users/' + encodeURIComponent(id) + '/status');
    },
    // 全平台任务列表
    async tasks({ status = '', q = '' } = {}) {
      return get('/admin/analyses' + qs({ status, q }));
    },
    // 概览统计
    async stats() {
      return get('/admin/stats');
    },
    // 质量与反馈统计
    async quality() {
      return get('/admin/quality');
    },
    /** AI 模型清单（服务端代理网关，密钥不出后端）；refresh=true 强制刷新缓存 */
    async aiModels({ refresh = false } = {}) {
      return get('/admin/ai/models' + (refresh ? '?refresh=true' : ''));
    },
    /** 当前分析模型设置 */
    async aiSettings() {
      return get('/admin/ai/settings');
    },
    /** 预置 AI 厂商清单（默认地址、默认模型、密钥格式与获取指引） */
    async aiVendors() {
      return get('/admin/ai/vendors');
    },
    /** 连通性测试：只探测，不保存 */
    async testAiSettings(payload) {
      return post('/admin/ai/test', payload || {});
    },
    /** 保存厂商配置（vendor/endpoint/apiKey/model，可带 skipTest/force/clearApiKey） */
    async saveAiSettings(payload) {
      return put('/admin/ai/settings', payload || {});
    },
    /** 切换模型；model 传空字符串表示恢复配置文件默认值 */
    async saveAiModel(model) {
      return put('/admin/ai/settings', { model: model || '' });
    }
  };

  /* ---------------- Custom API（v2.0） ----------------
     学生自定义 API：配置 CRUD、测试与调用。
     - 调用统一走服务端代理（避免浏览器跨域），服务端负责超时/重试/响应截断
     - 前端统一拦截：传输失败自动重试，401 照常跳登录，结果统一 {code,data|message}
     - 持久化：服务端 user_api_config 为准，localStorage 保留镜像与离线待同步队列
     ---------------------------------------------------- */
  const CUSTOM_CACHE = 'ars_custom_apis'; // 列表镜像缓存键
  const CUSTOM_PENDING = 'ars_custom_apis_pending'; // 离线待同步队列键
  const CUSTOM_LIMIT = 100; // 与后端一致的数量上限

  // 安全读取 JSON：解析失败返回兜底值
  function readJSON(key, fallback) {
    try {
      const raw = localStorage.getItem(key);
      return raw ? JSON.parse(raw) : fallback;
    } catch (e) {
      return fallback; // 脏数据不影响页面
    }
  }

  // 安全写入 JSON：隐私模式下 setItem 可能抛异常，直接忽略
  function writeJSON(key, value) {
    try { localStorage.setItem(key, JSON.stringify(value)); } catch (e) { /* 隐私模式忽略 */ }
  }

  /** 是否为网络层失败（可重试）；业务校验失败不重试。 */
  function isTransportError(res) {
    return !!res && res.code !== 0 && /请求超时|无法连接服务器/.test(res.message || ''); // 按提示文案识别传输层错误
  }

  // 传输失败时按退避策略重试，最多 retries 次
  async function withRetry(fn, retries) {
    let res; // 最近一次结果
    for (let i = 0; i <= retries; i += 1) {
      res = await fn(i); // 把当前轮次传给回调，便于回调内调整参数
      if (!isTransportError(res) || i === retries) return res; // 非传输错误或已用完重试：直接返回
      await new Promise((resolve) => setTimeout(resolve, 200 * (i + 1))); // 200ms、400ms 递增等待
    }
    return res; // 理论上不会走到这里
  }

  // 在本地镜像上模拟后端的筛选语义（云端不可用时使用）
  function matchLocal(item, q, group, tag) {
    const keyword = (q || '').trim().toLowerCase(); // 关键词统一小写
    if (keyword) {
      const extra = item.extra || {};
      const hit = [item.name, item.url, (item.tags || []).join(','), extra.displayName, extra.modelId]
        .some((v) => String(v || '').toLowerCase().includes(keyword)); // 名称、地址、标签、模型名任一命中即可
      if (!hit) return false;
    }
    if (group && item.group !== group) return false; // 分组必须完全一致
    if (tag && !(item.tags || []).includes(tag)) return false; // 标签需包含指定项
    return true;
  }

  const CustomAPI = {
    /** 列表：优先云端；云端不可用时回落到本地镜像并标记 offline */
    async list({ q = '', group = '', tag = '' } = {}) {
      const res = await get('/user-apis' + qs({ q, group, tag }));
      if (res.code === 0) {
        if (!q && !group && !tag) writeJSON(CUSTOM_CACHE, res.data); // 只有全量列表才刷新镜像，避免筛选结果覆盖
        return res;
      }
      const cache = readJSON(CUSTOM_CACHE, null);
      if (!cache) return res; // 没有镜像只能报错
      const items = (cache.items || []).filter((it) => matchLocal(it, q, group, tag)); // 在本地镜像上做筛选
      return ok(Object.assign({}, cache, {
        items, total: items.length, offline: true, offlineMessage: res.message // 标记离线态，前端可提示
      }));
    },

    // 待同步的离线操作数量，前端可显示角标
    async pendingCount() {
      return readJSON(CUSTOM_PENDING, []).length;
    },

    /** 本地镜像快照（用于「导出/查看备份」） */
    cache() {
      return readJSON(CUSTOM_CACHE, { items: [], total: 0, groups: [], tags: [] });
    },

    // 把单条配置写入镜像：存在则替换，不存在则插到最前面
    _upsertCache(item) {
      if (!item || !item.id) return; // 没有主键无法定位
      const cache = readJSON(CUSTOM_CACHE, { items: [], total: 0, groups: [], tags: [] });
      const items = cache.items || [];
      const index = items.findIndex((it) => String(it.id) === String(item.id)); // id 统一按字符串比较
      if (index >= 0) items[index] = item; else items.unshift(item);
      const groups = Array.from(new Set(items.map((it) => it.group).filter(Boolean))).sort(); // 重算分组并排序
      const tags = Array.from(new Set(items.flatMap((it) => it.tags || []))); // 重算标签并去重
      writeJSON(CUSTOM_CACHE, { items, total: items.length, groups, tags, limit: CUSTOM_LIMIT });
    },

    // 详情：云端失败时从镜像里找
    async get(id) {
      const res = await get('/user-apis/' + encodeURIComponent(id));
      if (res.code === 0) return res;
      const cache = readJSON(CUSTOM_CACHE, null);
      const hit = cache && (cache.items || []).find((it) => String(it.id) === String(id)); // 在镜像中按 id 查找
      return hit ? ok(hit) : res; // 镜像里也没有就返回原始错误
    },

    /** 保存：有 id 走更新，否则新建；网络失败时写入本地待同步队列 */
    async save(payload) {
      const body = Object.assign({}, payload); // 复制，避免改到调用方对象
      const id = body.id;
      delete body.id; // id 走路径
      const res = id
        ? await put('/user-apis/' + encodeURIComponent(id), body)
        : await post('/user-apis', body);
      if (res.code === 0) {
        this._upsertCache(res.data); // 成功后同步镜像
        return res;
      }
      if (isTransportError(res)) {
        const pending = readJSON(CUSTOM_PENDING, []);
        pending.push({ op: id ? 'update' : 'create', id: id || null, payload: body, at: Date.now() }); // 记录待同步操作
        writeJSON(CUSTOM_PENDING, pending);
        return { code: 1, message: res.message, queued: true }; // 告诉页面「已排队，稍后自动同步」
      }
      return res; // 业务错误直接返回，不排队
    },

    // 删除：云端失败时同样进入待同步队列
    async remove(id) {
      const res = await del('/user-apis/' + encodeURIComponent(id));
      if (res.code === 0) {
        const cache = readJSON(CUSTOM_CACHE, { items: [] });
        const items = (cache.items || []).filter((it) => String(it.id) !== String(id)); // 从镜像里移除
        writeJSON(CUSTOM_CACHE, Object.assign({}, cache, { items, total: items.length }));
        return res;
      }
      if (isTransportError(res)) {
        const pending = readJSON(CUSTOM_PENDING, []);
        pending.push({ op: 'delete', id, at: Date.now() });
        writeJSON(CUSTOM_PENDING, pending);
        return { code: 1, message: res.message, queued: true };
      }
      return res;
    },

    // 复制配置：后端生成副本名称，前端只同步镜像
    async duplicate(id) {
      const res = await post('/user-apis/' + encodeURIComponent(id) + '/duplicate');
      if (res.code === 0) this._upsertCache(res.data);
      return res;
    },

    /** 测试表单当前配置（不保存） */
    async test(payload) {
      const timeout = Number(payload && payload.timeoutMs) || 15000; // 用配置里的超时作为基准
      return withRetry(() => post('/user-apis/test', payload || {}, { timeout: timeout + 10000 }), 1); // 前端多等 10 秒再中断
    },

    /** 侦测网关 /models（临时请求，不保存配置与密钥） */
    async discoverModels(payload) {
      return post('/user-apis/discover-models', payload || {}, { timeout: 30000 }); // 拉模型列表可能要久一点
    },

    /** 调用已保存配置；overrides 支持 {params, headers, body} */
    async invoke(id, overrides) {
      return withRetry(
        () => post('/user-apis/' + encodeURIComponent(id) + '/invoke', overrides || {}, { timeout: 75000 }),
        1 // 传输层失败重试一次
      );
    },

    /** 前端业务代码按名称直接调用已配置的自定义 API */
    async invokeByName(name, overrides) {
      const list = await this.list(); // 先取列表
      if (list.code !== 0) return list; // 列表都失败就没法继续
      const item = (list.data.items || []).find((it) => it.name === name); // 按名称精确匹配
      if (!item) return fail('未找到名为「' + name + '」的自定义 API');
      return this.invoke(item.id, overrides); // 命中后按 id 调用
    },

    /** 把离线暂存的增删改推送到云端 */
    async syncPending() {
      const pending = readJSON(CUSTOM_PENDING, []);
      if (!pending.length) return ok({ synced: 0, failed: 0, remaining: 0 }); // 没有待同步项直接返回
      const rest = []; // 本次仍未成功的操作
      let synced = 0; // 成功条数
      for (const op of pending) {
        let res;
        if (op.op === 'delete') res = await del('/user-apis/' + encodeURIComponent(op.id)); // 删除
        else if (op.op === 'update') res = await put('/user-apis/' + encodeURIComponent(op.id), op.payload); // 更新
        else res = await post('/user-apis', op.payload); // 新建
        if (res.code === 0) synced += 1; else rest.push(op); // 失败的留到下次
      }
      writeJSON(CUSTOM_PENDING, rest); // 用剩余项覆盖队列
      return ok({ synced, failed: rest.length, remaining: rest.length });
    }
  };

  /* 兼容旧页面：本地格式化工具（无网络语义） */
  const pad = (n) => String(n).padStart(2, '0'); // 补两位，1 → 01
  // 当前时间字符串，格式 yyyy-MM-dd HH:mm
  const nowStr = () => {
    const d = new Date();
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`; // 月份从 0 开始，需加 1
  };
  // 今天日期字符串，格式 yyyy-MM-dd
  const todayStr = () => {
    const d = new Date();
    return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`;
  };
  // 生成带前缀的临时 id：时间戳 36 进制 + 4 位随机串，足够避免前端本地冲突
  const uid = (prefix) => prefix + Date.now().toString(36) + Math.random().toString(36).slice(2, 6);

  return {
    Auth: AuthAPI, Resume: ResumeAPI, Job: JobAPI,
    Analysis: AnalysisAPI, Version: VersionAPI, Admin: AdminAPI,
    Ai: AiAPI, Custom: CustomAPI,
    nowStr, todayStr, uid // 同时暴露几个小工具，页面里不用重复实现
  };
})();
