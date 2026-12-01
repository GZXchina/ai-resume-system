/* ============================================================
   app.js — 共享 UI 工具：图标、会话、Toast、Modal、页面初始化
   ============================================================ */

// 用 IIFE 包裹，只向全局暴露一个 window.App
window.App = (() => {
  // 图标库：键为图标名，值为 24×24 视口内的 SVG 路径片段（由 svg() 包上外层标签）
  const ICONS = {
    'layout-dashboard': '<rect width="7" height="9" x="3" y="3" rx="1"/><rect width="7" height="5" x="14" y="3" rx="1"/><rect width="7" height="9" x="14" y="12" rx="1"/><rect width="7" height="5" x="3" y="16" rx="1"/>',
    'file-text': '<path d="M15 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V7Z"/><path d="M14 2v4a2 2 0 0 0 2 2h4"/><path d="M10 9H8"/><path d="M16 13H8"/><path d="M16 17H8"/>',
    'briefcase': '<rect width="20" height="14" x="2" y="7" rx="2" ry="2"/><path d="M16 21V5a2 2 0 0 0-2-2h-4a2 2 0 0 0-2 2v16"/>',
    'sparkles': '<path d="m12 3-1.9 5.8a2 2 0 0 1-1.3 1.3L3 12l5.8 1.9a2 2 0 0 1 1.3 1.3L12 21l1.9-5.8a2 2 0 0 1 1.3-1.3L21 12l-5.8-1.9a2 2 0 0 1-1.3-1.3Z"/>',
    'history': '<path d="M3 12a9 9 0 1 0 9-9 9.75 9.75 0 0 0-6.74 2.74L3 8"/><path d="M3 3v5h5"/><path d="M12 7v5l4 2"/>',
    'git-compare': '<circle cx="18" cy="18" r="3"/><circle cx="6" cy="6" r="3"/><path d="M13 6h3a2 2 0 0 1 2 2v7"/><path d="M11 18H8a2 2 0 0 1-2-2V9"/>',
    'gauge': '<path d="m12 14 4-4"/><path d="M3.34 19a10 10 0 1 1 17.32 0"/>',
    'users': '<path d="M16 21v-2a4 4 0 0 0-4-4H6a4 4 0 0 0-4 4v2"/><circle cx="9" cy="7" r="4"/><path d="M22 21v-2a4 4 0 0 0-3-3.87"/><path d="M16 3.13a4 4 0 0 1 0 7.75"/>',
    'activity': '<path d="M22 12h-4l-3 9L9 3l-3 9H2"/>',
    'log-out': '<path d="M9 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h4"/><polyline points="16 17 21 12 16 7"/><line x1="21" x2="9" y1="12" y2="12"/>',
    'shield': '<path d="M20 13c0 5-3.5 7.5-7.66 8.95a1 1 0 0 1-.67-.01C7.5 20.5 4 18 4 13V6a1 1 0 0 1 1-1c2 0 4.5-1.2 6.24-2.72a1.17 1.17 0 0 1 1.52 0C14.51 3.81 17 5 19 5a1 1 0 0 1 1 1z"/>',
    'plus': '<path d="M5 12h14"/><path d="M12 5v14"/>',
    'search': '<circle cx="11" cy="11" r="8"/><path d="m21 21-4.3-4.3"/>',
    'chevron-right': '<path d="m9 18 6-6-6-6"/>',
    'chevron-down': '<path d="m6 9 6 6 6-6"/>',
    'check': '<path d="M20 6 9 17l-5-5"/>',
    'check-circle': '<path d="M21.801 10A10 10 0 1 1 17 3.335"/><path d="m9 11 3 3L22 4"/>',
    'x': '<path d="M18 6 6 18"/><path d="m6 6 12 12"/>',
    'alert-triangle': '<path d="m21.73 18-8-14a2 2 0 0 0-3.48 0l-8 14A2 2 0 0 0 4 21h16a2 2 0 0 0 1.73-3"/><path d="M12 9v4"/><path d="M12 17h.01"/>',
    'refresh-cw': '<path d="M3 12a9 9 0 0 1 9-9 9.75 9.75 0 0 1 6.74 2.74L21 8"/><path d="M21 3v5h-5"/><path d="M21 12a9 9 0 0 1-9 9 9.75 9.75 0 0 1-6.74-2.74L3 16"/><path d="M8 16H3v5"/>',
    'clock': '<circle cx="12" cy="12" r="10"/><polyline points="12 6 12 12 16 14"/>',
    'user': '<path d="M19 21v-2a4 4 0 0 0-4-4H9a4 4 0 0 0-4 4v2"/><circle cx="12" cy="7" r="4"/>',
    'edit-3': '<path d="M12 20h9"/><path d="M16.5 3.5a2.12 2.12 0 0 1 3 3L7 19l-4 1 1-4Z"/>',
    'copy': '<rect width="14" height="14" x="8" y="8" rx="2" ry="2"/><path d="M4 16c-1.1 0-2-.9-2-2V4c0-1.1.9-2 2-2h10c1.1 0 2 .9 2 2"/>',
    'eye': '<path d="M2.06 12.35a1 1 0 0 1 0-.7 10.75 10.75 0 0 1 19.88 0 1 1 0 0 1 0 .7 10.75 10.75 0 0 1-19.88 0"/><circle cx="12" cy="12" r="3"/>',
    'trash-2': '<path d="M3 6h18"/><path d="M19 6v14c0 1-1 2-2 2H7c-1 0-2-1-2-2V6"/><path d="M8 6V4c0-1 1-2 2-2h4c1 0 2 1 2 2v2"/><line x1="10" x2="10" y1="11" y2="17"/><line x1="14" x2="14" y1="11" y2="17"/>',
    'arrow-right': '<path d="M5 12h14"/><path d="m12 5 7 7-7 7"/>',
    'arrow-up-right': '<path d="M7 7h10v10"/><path d="M7 17 17 7"/>',
    'target': '<circle cx="12" cy="12" r="10"/><circle cx="12" cy="12" r="6"/><circle cx="12" cy="12" r="2"/>',
    'tag': '<path d="M12.586 2.586A2 2 0 0 0 11.172 2H4a2 2 0 0 0-2 2v7.172a2 2 0 0 0 .586 1.414l8.704 8.704a2.426 2.426 0 0 0 3.42 0l6.58-6.58a2.426 2.426 0 0 0 0-3.42z"/><circle cx="7.5" cy="7.5" r=".5" fill="currentColor"/>',
    'calendar': '<path d="M8 2v4"/><path d="M16 2v4"/><rect width="18" height="18" x="3" y="4" rx="2"/><path d="M3 10h18"/>',
    'loader': '<path d="M21 12a9 9 0 1 1-6.219-8.56"/>',
    'star': '<path d="M11.525 2.295a.53.53 0 0 1 .95 0l2.31 4.679a2.123 2.123 0 0 0 1.595 1.16l5.166.756a.53.53 0 0 1 .294.904l-3.736 3.638a2.123 2.123 0 0 0-.611 1.878l.882 5.14a.53.53 0 0 1-.771.56l-4.618-2.428a2.122 2.122 0 0 0-1.973 0L6.396 21.01a.53.53 0 0 1-.77-.56l.881-5.139a2.122 2.122 0 0 0-.611-1.879L2.16 9.795a.53.53 0 0 1 .294-.906l5.165-.755a2.122 2.122 0 0 0 1.597-1.16z"/>',
    'info': '<circle cx="12" cy="12" r="10"/><path d="M12 16v-4"/><path d="M12 8h.01"/>',
    'circle': '<circle cx="12" cy="12" r="10"/>',
    'phone': '<path d="M22 16.92v3a2 2 0 0 1-2.18 2 19.79 19.79 0 0 1-8.63-3.07 19.5 19.5 0 0 1-6-6 19.79 19.79 0 0 1-3.07-8.67A2 2 0 0 1 4.11 2h3a2 2 0 0 1 2 1.72c.13.96.36 1.9.7 2.81a2 2 0 0 1-.45 2.11L8.09 9.91a16 16 0 0 0 6 6l1.27-1.27a2 2 0 0 1 2.11-.45c.91.34 1.85.57 2.81.7A2 2 0 0 1 22 16.92z"/>',
    'mail': '<rect width="20" height="16" x="2" y="4" rx="2"/><path d="m22 7-8.97 5.7a1.94 1.94 0 0 1-2.06 0L2 7"/>',
    'building-2': '<path d="M6 22V4a2 2 0 0 1 2-2h8a2 2 0 0 1 2 2v18Z"/><path d="M6 12H4a2 2 0 0 0-2 2v6a2 2 0 0 0 2 2h2"/><path d="M18 9h2a2 2 0 0 1 2 2v9a2 2 0 0 1-2 2h-2"/><path d="M10 6h4"/><path d="M10 10h4"/><path d="M10 14h4"/><path d="M10 18h4"/>',
    'filter': '<path d="M22 3H2l8 9.46V19l4 2v-8.54L22 3z"/>',
    'sliders': '<line x1="4" x2="4" y1="21" y2="14"/><line x1="4" x2="4" y1="10" y2="3"/><line x1="12" x2="12" y1="21" y2="12"/><line x1="12" x2="12" y1="8" y2="3"/><line x1="20" x2="20" y1="21" y2="16"/><line x1="20" x2="20" y1="12" y2="3"/><line x1="2" x2="6" y1="14" y2="14"/><line x1="10" x2="14" y1="8" y2="8"/><line x1="18" x2="22" y1="16" y2="16"/>',
    'file-plus': '<path d="M15 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V7Z"/><path d="M14 2v4a2 2 0 0 0 2 2h4"/><path d="M9 15h6"/><path d="M12 12v6"/>',
    'pen-line': '<path d="M12 20h9"/><path d="M16.5 3.5a2.12 2.12 0 0 1 3 3L7 19l-4 1 1-4Z"/>',
    'server': '<rect width="20" height="8" x="2" y="2" rx="2"/><rect width="20" height="8" x="2" y="14" rx="2"/><line x1="6" x2="6.01" y1="6" y2="6"/><line x1="6" x2="6.01" y1="18" y2="18"/>',
    'play': '<polygon points="6 3 20 12 6 21 6 3"/>',
    'save': '<path d="M19 21H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2h11l5 5v11a2 2 0 0 1-2 2z"/><polyline points="17 21 17 13 7 13 7 21"/><polyline points="7 3 7 8 15 8"/>',
    'code': '<polyline points="16 18 22 12 16 6"/><polyline points="8 6 2 12 8 18"/>',
    'inbox': '<polyline points="22 12 16 12 14 15 10 15 8 12 2 12"/><path d="M5.45 5.11 2 12v6a2 2 0 0 0 2 2h16a2 2 0 0 0 2-2v-6l-3.45-6.89A2 2 0 0 0 16.76 4H7.24a2 2 0 0 0-1.79 1.11z"/>',
    // 扫描框 + 中线：OCR 识别入口图标
    'scan-line': '<path d="M3 7V5a2 2 0 0 1 2-2h2"/><path d="M17 3h2a2 2 0 0 1 2 2v2"/><path d="M21 17v2a2 2 0 0 1-2 2h-2"/><path d="M7 21H5a2 2 0 0 1-2-2v-2"/><path d="M7 12h10"/>'
  };

  // 按名称取图标并包成完整的 SVG 字符串；未知名称退回空心圆，避免渲染出空白
  function svg(name) {
    const body = ICONS[name] || ICONS.circle; // 取不到就用兜底图标
    // viewBox 固定 24×24，描边用 currentColor 以便跟随文字颜色；aria-hidden 让读屏器忽略纯装饰图标
    return `<svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${body}</svg>`;
  }
  // 把页面上所有 [data-icon] 占位元素替换成真实 SVG
  function renderIcons(root = document) {
    root.querySelectorAll('[data-icon]').forEach((el) => {
      if (el.dataset.rendered === '1') return; // 已渲染过就跳过，避免重复插入
      el.innerHTML = svg(el.dataset.icon); // 用图标名生成内容
      el.dataset.rendered = '1'; // 打标记，防止重复渲染
    });
  }

  /* ---------- Session ---------- */
  const Auth = {
    // 读本地会话，解析失败返回 null
    current() {
      try { return JSON.parse(localStorage.getItem('ars_session') || 'null'); }
      catch (e) { return null; }
    },
    // 写入会话（登录成功、token 刷新时调用）
    set(session) { localStorage.setItem('ars_session', JSON.stringify(session)); },
    // 清除会话（退出登录、凭证失效时调用）
    clear() { localStorage.removeItem('ars_session'); }
  };

  /* ---------- Toast ---------- */
  // 轻提示：自动消失，同一时刻的多条会堆在同一个容器里
  function toast(text, type = 'info') {
    let wrap = document.querySelector('.toast-wrap'); // 复用已有容器，保证多条提示纵向排列
    if (!wrap) {
      wrap = document.createElement('div');
      wrap.className = 'toast-wrap';
      document.body.appendChild(wrap);
    }
    const icon = type === 'success' ? 'check-circle' : type === 'error' ? 'alert-triangle' : 'info'; // 按类型选图标
    const el = document.createElement('div');
    el.className = `toast ${type}`; // type 同时作为样式类，控制配色
    el.innerHTML = `<span data-icon="${icon}"></span><span>${text}</span>`;
    wrap.appendChild(el);
    renderIcons(el); // 插入后再渲染图标
    setTimeout(() => {
      el.style.transition = 'opacity .2s ease, transform .2s ease'; // 淡出动画
      el.style.opacity = '0';
      el.style.transform = 'translateY(6px)'; // 同时轻微上移，观感更自然
      setTimeout(() => el.remove(), 220); // 动画结束后从 DOM 移除
    }, 2600);
  }

  /* ---------- Modal ---------- */
  // 通用弹窗：返回句柄，调用方可以拿 body 塞自定义内容
  function modal({ title = '', sub = '', body = '', footer = '', wide = false } = {}) {
    const back = document.createElement('div'); // 遮罩层，同时是弹窗的根节点
    back.className = 'modal-backdrop';
    back.innerHTML = `
      <div class="modal ${wide ? 'modal--wide' : ''}" role="dialog" aria-modal="true">
        <div class="modal-head">
          <div>
            <div class="modal-title">${title}</div>
            ${sub ? `<div class="modal-sub">${sub}</div>` : ''}
          </div>
          <button class="modal-close" type="button" aria-label="关闭"><span data-icon="x"></span></button>
        </div>
        <div class="modal-body">${body}</div>
        ${footer ? `<div class="modal-foot">${footer}</div>` : ''}
      </div>`;
    document.body.appendChild(back); // 挂到 body，避免被祖先的 overflow 裁剪
    renderIcons(back);
    // 关闭时同时移除节点与键盘监听，防止内存泄漏
    const close = () => { back.remove(); document.removeEventListener('keydown', onKey); };
    const onKey = (e) => { if (e.key === 'Escape') close(); }; // Esc 关闭
    document.addEventListener('keydown', onKey);
    back.addEventListener('click', (e) => { if (e.target === back) close(); }); // 点遮罩空白处关闭
    back.querySelector('.modal-close').addEventListener('click', close); // 右上角关闭按钮
    return { el: back, dialog: back.querySelector('.modal'), body: back.querySelector('.modal-body'), close };
  }

  // 确认框：用 Promise 包一层，调用方可以 await 得到 true/false
  function confirm({ title = '确认操作', text = '', okText = '确认', danger = false } = {}) {
    return new Promise((resolve) => {
      const m = modal({
        title,
        body: `<p class="muted" style="line-height:1.75">${text}</p>`,
        footer: `<button class="btn btn-ghost" type="button" data-act="cancel">取消</button>
                 <button class="btn ${danger ? 'btn-danger' : 'btn-primary'}" type="button" data-act="ok">${okText}</button>`
      });
      m.el.querySelector('[data-act="cancel"]').addEventListener('click', () => { m.close(); resolve(false); }); // 取消
      m.el.querySelector('[data-act="ok"]').addEventListener('click', () => { m.close(); resolve(true); }); // 确认
    });
  }

  /* ---------- Helpers ---------- */
  // HTML 转义：拼接 innerHTML 前必须过一遍，防止用户输入被当成标签执行
  const esc = (v) => String(v == null ? '' : v).replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));
  // 读地址栏参数，如 ?id=12 取 id
  const param = (name) => new URLSearchParams(location.search).get(name);
  // 只保留日期部分 yyyy-MM-dd
  const fmtDate = (v) => (v || '').slice(0, 10);
  // 截取「月-日 时:分」，用于列表里的紧凑时间展示
  const fmtShort = (v) => (v || '').slice(5, 16);
  // 取首字做头像文字，空值用问号
  const initials = (name) => (name || '?').slice(0, 1);

  // 任务状态标签：把后端枚举转成带图标与配色的标签
  function statusTag(status) {
    if (status === 'success') return '<span class="tag tag-success"><span data-icon="check"></span>成功</span>';
    if (status === 'failed') return '<span class="tag tag-danger"><span data-icon="alert-triangle"></span>失败</span>';
    if (status === 'analyzing') return '<span class="tag tag-info"><span data-icon="loader"></span>分析中</span>';
    return '<span class="tag tag-neutral">未知</span>'; // 兜底：枚举之外的取值
  }
  // 分析方式标签：规则模式与 AI 模式用不同配色区分
  function modeTag(mode) {
    return mode === 'rule'
      ? '<span class="tag tag-rule">规则模式</span>'
      : '<span class="tag tag-info">AI 模式</span>';
  }
  // 建议优先级标签：高/中/低三档
  function levelTag(level) {
    if (level === 'high') return '<span class="tag tag-danger">高优先级</span>';
    if (level === 'medium') return '<span class="tag tag-warn">中优先级</span>';
    return '<span class="tag tag-neutral">低优先级</span>';
  }

  /* ---------- 修改密码（所有页面共用） ---------- */
  function changePasswordDialog() {
    const body = `
      <div class="field">
        <label class="field-label" for="pwdOld">原密码</label>
        <input class="input" id="pwdOld" type="password" autocomplete="current-password" placeholder="请输入当前密码">
      </div>
      <div class="field" style="margin-top:12px">
        <label class="field-label" for="pwdNew">新密码</label>
        <input class="input" id="pwdNew" type="password" autocomplete="new-password" placeholder="至少 6 位">
      </div>
      <div class="field" style="margin-top:12px">
        <label class="field-label" for="pwdConfirm">确认新密码</label>
        <input class="input" id="pwdConfirm" type="password" autocomplete="new-password" placeholder="再次输入新密码">
      </div>
      <div class="field-hint" style="margin-top:12px">修改成功后，其他设备上的登录会失效，当前页面保持登录。</div>`;
    const footer = `
      <button class="btn btn-outline" type="button" data-cancel="1">取消</button>
      <button class="btn btn-primary" type="button" data-ok="1">确认修改</button>`;
    const m = modal({ title: '修改密码', sub: '下次登录请使用新密码', body, footer });
    const oldEl = m.el.querySelector('#pwdOld'); // 原密码输入框
    const newEl = m.el.querySelector('#pwdNew'); // 新密码输入框
    const againEl = m.el.querySelector('#pwdConfirm'); // 确认输入框
    const okBtn = m.el.querySelector('[data-ok]'); // 提交按钮
    m.el.querySelector('[data-cancel]').addEventListener('click', m.close); // 取消直接关闭

    okBtn.addEventListener('click', async () => {
      const oldPwd = oldEl.value; // 取原密码
      const newPwd = newEl.value; // 取新密码
      if (!oldPwd) { toast('请输入原密码', 'error'); oldEl.focus(); return; } // 前端先做基本校验，减少无效请求
      if (newPwd.length < 6) { toast('新密码至少 6 位', 'error'); newEl.focus(); return; }
      if (newPwd !== againEl.value) { toast('两次输入的新密码不一致', 'error'); againEl.focus(); return; }
      if (newPwd === oldPwd) { toast('新密码不能与原密码相同', 'error'); newEl.focus(); return; }

      okBtn.disabled = true; // 提交期间禁用按钮，防止重复点击
      const res = await Api.Auth.changePassword({ oldPassword: oldPwd, newPassword: newPwd });
      okBtn.disabled = false;
      if (res.code !== 0) { toast(res.message || '修改失败，请稍后重试', 'error'); return; } // 服务端校验失败
      const s = Auth.current(); // 取当前会话
      if (s && res.data && res.data.token) Auth.set(Object.assign({}, s, { token: res.data.token })); // 换上新 token，避免本人被踢下线
      m.close();
      toast('密码已修改', 'success');
    });
    oldEl.focus(); // 打开即聚焦第一个输入框
  }

  /* ---------- 通用「按钮 + 下拉列表」选择器 ---------- */
  /**
   * 按钮 + 下拉列表。用于模型选择等「选项不多但要能切换」的场景。
   *
   * cfg: {
   *   items: [{ id, label, hint, disabled }],   // id 为空串表示「默认」
   *   value: 当前 id,
   *   placeholder: 未选中时按钮文案，默认「默认」,
   *   emptyText: 只有一个（或没有）选项时列表底部的说明，默认「无其他模型」,
   *   note: 列表底部补充说明,
   *   allowEmptyOption: 是否在列表顶部提供「默认」项（多选项时默认 true）,
   *   onChange(id)
   * }
   * 规则：可选项 ≤1 时按钮显示「默认」，列表补一行「无其他模型」并禁用。
   *
   * 实现要点：展开时把菜单挂到 body 并用 fixed 定位。
   * 菜单若留在原位置（absolute），会被 .card 的 overflow:hidden 裁剪，
   * 也会被困在 .reveal 动画留下的层叠上下文里，被后面的卡片和按钮盖住。
   */
  let openPickerCloser = null; // 当前已展开菜单的关闭函数，保证同一时刻只有一个菜单打开

  // 在 host 容器内初始化一个下拉选择器，返回控制句柄
  function picker(host, cfg = {}) {
    if (!host) return null; // 宿主不存在时直接返回，避免后续空指针
    const state = { // 内部状态，全部挂在闭包里
      items: Array.isArray(cfg.items) ? cfg.items.slice() : [], // 复制一份，避免外部数组被改影响内部
      value: cfg.value == null ? '' : String(cfg.value), // 当前选中值统一按字符串处理
      placeholder: cfg.placeholder || '默认', // 未选中时的按钮文案
      emptyText: cfg.emptyText || '无其他模型', // 无可选项时的说明
      note: cfg.note || '', // 列表底部补充说明
      allowEmptyOption: cfg.allowEmptyOption !== false, // 默认允许多选场景出现「默认」项
      onChange: cfg.onChange || null // 选中变化回调
    };

    host.classList.add('picker'); // 打上样式钩子
    host.innerHTML = `
      <button class="picker-btn" type="button" aria-haspopup="listbox" aria-expanded="false">
        <span class="picker-label"></span>
        <span class="picker-caret" data-icon="chevron-down"></span>
      </button>
      <div class="picker-menu" role="listbox" hidden></div>`;
    const btn = host.querySelector('.picker-btn'); // 触发按钮
    const labelEl = host.querySelector('.picker-label'); // 按钮上的文字
    const menu = host.querySelector('.picker-menu'); // 下拉菜单（展开时会被移到 body）
    let hostWatch = null; // 宿主节点的移除监听

    // 过滤掉禁用项，得到真正可选的条目
    function realItems() {
      return state.items.filter((it) => !it.disabled);
    }
    // 按 id 查显示文案，找不到返回空串
    function labelOf(id) {
      const hit = state.items.find((it) => it.id === id);
      return hit ? (hit.label || hit.id) : '';
    }
    // 可选项（不含「默认」项）是否只有 0~1 个，此时下拉没有实际切换意义
    function isSingle() {
      return state.items.filter((it) => it.id !== '').length <= 1;
    }

    // 刷新按钮文案与悬停提示
    function renderLabel() {
      const text = isSingle() && !state.value
        ? state.placeholder
        : (labelOf(state.value) || state.placeholder);
      labelEl.textContent = text;
      btn.title = state.note || (isSingle() ? '当前没有可切换的其他模型' : '切换模型'); // 悬停说明当前为何不可切换
    }

    // 重建菜单内容
    function renderMenu() {
      const rows = []; // 逐行累加 HTML
      const single = isSingle();
      if (!single && state.allowEmptyOption) {
        const active = !state.value; // 当前值为空说明选中了「默认」
        rows.push(`<div class="picker-item${active ? ' is-active' : ''}" data-id="" role="option">
            <span>${esc(state.placeholder)}</span>${active ? '<span data-icon="check"></span>' : ''}
          </div>`);
      }
      for (const it of state.items) {
        if (it.id === '' && single) continue; // 单选场景不再重复渲染「默认」项
        const active = it.id === state.value; // 是否当前选中
        const cls = 'picker-item' + (active ? ' is-active' : '') + (it.disabled ? ' is-disabled' : '');
        const hint = it.hint ? `<span class="picker-hint">${esc(it.hint)}</span>` : ''; // 右侧补充说明
        rows.push(`<div class="${cls}" data-id="${esc(it.id)}" role="option"${it.disabled ? ' aria-disabled="true"' : ''}>
            <span class="picker-item-main"><span class="truncate">${esc(it.label || it.id)}</span>${hint}</span>
            ${active ? '<span data-icon="check"></span>' : ''}
          </div>`);
      }
      if (single) {
        rows.push(`<div class="picker-item is-disabled" aria-disabled="true"><span>${esc(state.emptyText)}</span></div>`); // 无可选项时占位说明
      }
      if (state.note) rows.push(`<div class="picker-note">${esc(state.note)}</div>`); // 底部补充说明
      menu.innerHTML = rows.join('');
      renderIcons(menu); // 渲染行内的勾选图标
    }

    // 收起菜单并清理监听
    function close() {
      if (menu.hidden) return; // 已经收起就无需处理
      menu.hidden = true;
      host.classList.remove('is-open'); // 去掉展开态样式
      btn.setAttribute('aria-expanded', 'false');
      if (hostWatch) { hostWatch.disconnect(); hostWatch = null; } // 停止监听宿主
      if (openPickerCloser === close) openPickerCloser = null; // 释放全局占用
    }

    /** 跟随按钮定位：默认向下展开，下方不够时向上翻；左右与上下都限制在视口内。 */
    function positionMenu() {
      const GAP = 6, PAD = 10, MAX_H = 300, MIN_H = 140; // 间距、边距、最大高度、判断翻转所需的最小高度
      const rect = btn.getBoundingClientRect(); // 按钮在视口中的位置
      const vw = window.innerWidth || document.documentElement.clientWidth;
      const vh = window.innerHeight || document.documentElement.clientHeight;

      menu.style.minWidth = Math.round(Math.max(rect.width, 220)) + 'px'; // 至少与按钮同宽，且不小于 220，避免文字换行
      menu.style.maxWidth = Math.min(360, vw - PAD * 2) + 'px'; // 窄屏时不超过视口
      menu.style.maxHeight = MAX_H + 'px'; // 先给一个上限，便于测量自然高度
      const natural = Math.min(menu.offsetHeight, MAX_H); // 内容的自然高度（受上限约束）

      const below = vh - rect.bottom - GAP - PAD; // 按钮下方可用空间
      const above = rect.top - GAP - PAD; // 按钮上方可用空间
      const placeBelow = below >= Math.min(natural, MIN_H) || below >= above; // 下方放得下或比上方更宽裕就向下展开
      menu.style.maxHeight = Math.min(MAX_H, Math.max(MIN_H, placeBelow ? below : above)) + 'px'; // 高度按可用空间收敛

      const mh = menu.offsetHeight; // 重新测量最终高度
      const mw = menu.offsetWidth; // 最终宽度
      let top = placeBelow ? rect.bottom + GAP : rect.top - GAP - mh; // 向下贴按钮底部，向上贴按钮顶部
      top = Math.max(PAD, Math.min(top, vh - mh - PAD)); // 纵向夹在视口内
      const left = Math.max(PAD, Math.min(rect.left, vw - mw - PAD)); // 横向与按钮左对齐并夹在视口内

      menu.style.top = Math.round(top) + 'px';
      menu.style.left = Math.round(left) + 'px';
    }

    // 展开菜单
    function open() {
      if (openPickerCloser && openPickerCloser !== close) openPickerCloser(); // 先关掉别的已展开菜单
      renderMenu(); // 每次展开都重建，保证数据最新
      if (menu.parentNode !== document.body) document.body.appendChild(menu); // 挂到 body，跳出卡片的裁剪与层叠上下文
      menu.hidden = false;
      host.classList.add('is-open');
      btn.setAttribute('aria-expanded', 'true');
      positionMenu(); // 先定位再显示视觉，避免闪一下
      openPickerCloser = close; // 登记为当前打开的菜单
      watchHost(); // 开始监听宿主是否被移除
    }

    /** 菜单挂在 body 上，按钮所在的弹窗被移除时不会跟着消失，这里兜底收起。 */
    function watchHost() {
      if (hostWatch || typeof MutationObserver === 'undefined') return; // 已监听或浏览器不支持则跳过
      hostWatch = new MutationObserver(() => {
        if (!document.contains(host)) close(); // 宿主已从文档中移除：跟着收起
      });
      hostWatch.observe(document.body, { childList: true, subtree: true }); // 监听整棵树的增删
    }

    // 视口变化时的处理：按钮滚出视口就收起，否则重新定位
    function onViewportChange() {
      if (menu.hidden) return;
      const r = btn.getBoundingClientRect();
      const vh = window.innerHeight || document.documentElement.clientHeight;
      if (r.bottom < 0 || r.top > vh) { close(); return; } // 按钮已不可见
      positionMenu();
    }
    // 滚动处理：菜单内部滚动不触发重排，否则列表会抖
    function onScroll(e) {
      // 菜单自身滚动时不要重排，否则列表会跟着抖
      if (!menu.hidden && e.target && e.target.nodeType === 1 && menu.contains(e.target)) return;
      onViewportChange();
    }

    btn.addEventListener('click', (e) => {
      e.stopPropagation(); // 阻止冒泡，否则会被全局点击处理器立即关掉
      if (menu.hidden) open(); else close(); // 点击切换
    });
    menu.addEventListener('click', (e) => {
      const item = e.target.closest('.picker-item'); // 找到被点的行
      if (!item || item.classList.contains('is-disabled')) return; // 禁用行不响应
      const next = item.dataset.id || ''; // 空 data-id 表示「默认」
      if (next === state.value) { close(); return; } // 选中的还是当前值：只收起
      state.value = next;
      renderLabel();
      close();
      if (state.onChange) state.onChange(next); // 通知调用方
    });
    document.addEventListener('click', (e) => {
      if (!host.contains(e.target) && !menu.contains(e.target)) close(); // 点击外部区域收起
    });
    document.addEventListener('keydown', (e) => { if (e.key === 'Escape') close(); }); // Esc 收起
    document.addEventListener('scroll', onScroll, true); // 捕获阶段监听，才能收到内部滚动容器的事件
    window.addEventListener('resize', onViewportChange); // 窗口尺寸变化重新定位

    renderLabel(); // 初始化按钮文案
    return {
      get value() { return state.value; }, // 读当前值
      setValue(v) { state.value = v == null ? '' : String(v); renderLabel(); }, // 外部设值
      // 外部更新选项或当前值；菜单展开时同步重绘
      update(next = {}) {
        if (Array.isArray(next.items)) state.items = next.items.slice();
        if (next.value !== undefined) state.value = next.value == null ? '' : String(next.value);
        if (next.note !== undefined) state.note = next.note || '';
        renderLabel();
        if (!menu.hidden) { renderMenu(); positionMenu(); }
      }
    };
  }

  // 页面初始化：校验会话与角色、点亮导航、注入修改密码入口、绑定退出
  function init({ role, page }) {
    const s = Auth.current(); // 取本地会话
    if (!s) { location.replace('../index.html'); return; } // 未登录：回登录页
    if (s.role !== role) {
      location.replace(s.role === 'admin' ? '../admin/dashboard.html' : '../student/dashboard.html'); // 角色不符：送到自己的首页
      return;
    }
    document.body.dataset.page = page; // 记录当前页，供样式按页定制
    document.querySelectorAll('.nav-item[data-nav]').forEach((a) => {
      const on = a.dataset.nav === page; // 是否当前页
      a.classList.toggle('active', on);
      if (on) a.setAttribute('aria-current', 'page'); else a.removeAttribute('aria-current'); // 无障碍标注当前页
    });
    const nameEl = document.getElementById('navUserName');
    if (nameEl) nameEl.textContent = s.name; // 侧边栏显示昵称
    const av = document.getElementById('navAvatar');
    if (av) av.textContent = initials(s.name); // 头像用昵称首字
    const out = document.getElementById('logoutBtn');
    if (out) {
      // 在「退出」旁边插入「修改密码」入口，所有页面共用同一实现
      if (!document.getElementById('pwdBtn')) {
        const pwdBtn = document.createElement('button');
        pwdBtn.className = 'icon-btn';
        pwdBtn.id = 'pwdBtn';
        pwdBtn.type = 'button';
        pwdBtn.title = '修改密码';
        pwdBtn.setAttribute('aria-label', '修改密码');
        pwdBtn.innerHTML = svg('shield'); // 用盾牌图标表达安全
        out.parentNode.insertBefore(pwdBtn, out); // 插在退出按钮前面
        pwdBtn.addEventListener('click', changePasswordDialog);
      }
      out.addEventListener('click', () => {
        if (window.Api && Api.Auth.logout) { try { Api.Auth.logout(); } catch (e) { /* 忽略网络异常 */ } } // 通知服务端吊销令牌
        Auth.clear(); // 清本地会话
        location.replace('../index.html'); // 回登录页
      });
    }
    renderIcons(); // 渲染页面里所有静态图标
  }

  return {
    init, renderIcons, svg, Auth, toast, modal, confirm, picker,
    esc, param, fmtDate, fmtShort, initials,
    statusTag, modeTag, levelTag,
    qs: (sel, root = document) => root.querySelector(sel), // 简写查询单个元素
    qsa: (sel, root = document) => Array.from(root.querySelectorAll(sel)) // 简写查询多个元素（转成数组便于 forEach）
  };
})();

/* ---------- 动态玻璃背景：加载 WebGL 背景模块，失败时保留静态背景图 ---------- */
(function () {
  const here = document.currentScript || document.querySelector('script[src$="app.js"]'); // 定位本脚本自身的地址
  if (!here || !here.src) return; // 拿不到地址就无法推算模块路径
  const el = document.createElement('script');
  el.type = 'module'; // 以 ES 模块方式加载
  el.src = new URL('glass-bg.js', here.src).href; // 与 app.js 同目录
  document.head.appendChild(el); // 加载失败时不报错，页面仍有静态背景兜底
})();

/* ---------- 玻璃效果调节器：右下角浮动面板，实时调整并记住偏好 ---------- */
(function () {
  const KEY = 'ars_glass_tuner'; // 本地存储键
  const DEFAULTS = { alpha: 52, blur: 9, sat: 148 }; // 默认参数：不透明度 52%、模糊 9px、饱和 148%
  const FIELDS = [ // 三个可调项及其取值范围
    { key: 'alpha', label: '玻璃不透明度', unit: '%', min: 15, max: 85 },
    { key: 'blur', label: '模糊度', unit: 'px', min: 0, max: 30 },
    { key: 'sat', label: '饱和度', unit: '%', min: 100, max: 220 }
  ];

  // 把数值夹到字段声明的范围内
  const clamp = (n, f) => Math.min(f.max, Math.max(f.min, n));

  // 读取本地偏好，损坏或越界时回退默认值
  function load() {
    try {
      const saved = JSON.parse(localStorage.getItem(KEY) || 'null');
      if (saved && typeof saved === 'object') {
        return FIELDS.reduce((acc, f) => {
          const n = Number(saved[f.key]); // 转数字，防止存成了字符串
          acc[f.key] = Number.isFinite(n) ? clamp(n, f) : DEFAULTS[f.key]; // 非法值用默认值
          return acc;
        }, {});
      }
    } catch (e) { /* 本地配置损坏时忽略，回退默认值 */ }
    return Object.assign({}, DEFAULTS);
  }

  const state = load(); // 当前参数

  // 把参数写成 CSS 变量，供样式表里的毛玻璃效果使用
  function apply() {
    const root = document.documentElement.style;
    root.setProperty('--glass-alpha', (state.alpha / 100).toFixed(2)); // 百分比转 0~1 的小数
    root.setProperty('--glass-blur', state.blur + 'px');
    root.setProperty('--glass-sat', state.sat + '%');
  }

  // 保存到本地，忽略隐私模式下的存储异常
  function save() {
    try { localStorage.setItem(KEY, JSON.stringify(state)); } catch (e) { /* 忽略存储异常 */ }
  }

  // 创建并挂载调节面板
  function mount() {
    const wrap = document.createElement('div');
    wrap.className = 'glass-tuner';
    wrap.innerHTML = `
      <section class="glass-tuner-panel" hidden aria-label="玻璃效果设置">
        <div class="glass-tuner-head">
          <div><strong>玻璃效果</strong><span>实时预览，自动保存</span></div>
          <button class="glass-tuner-close" type="button" data-act="close" aria-label="收起设置"><span data-icon="x"></span></button>
        </div>
        ${FIELDS.map((f) => `
          <label class="glass-tuner-row">
            <span class="glass-tuner-row-top"><span>${f.label}</span><span class="glass-tuner-val" data-val="${f.key}"></span></span>
            <input type="range" min="${f.min}" max="${f.max}" step="1" data-key="${f.key}">
          </label>`).join('')}
        <div class="glass-tuner-foot">
          <button class="btn btn-outline btn-sm" type="button" data-act="reset">恢复默认</button>
        </div>
      </section>
      <button class="glass-tuner-fab" type="button" aria-label="调整玻璃效果" aria-expanded="false" title="玻璃效果"><span data-icon="sliders"></span></button>`;
    document.body.appendChild(wrap);
    if (window.App) window.App.renderIcons(wrap); // 图标库由 App 提供

    const panel = wrap.querySelector('.glass-tuner-panel'); // 面板
    const fab = wrap.querySelector('.glass-tuner-fab'); // 右下角悬浮按钮

    // 把 state 同步到滑块位置与数值文字
    function sync() {
      FIELDS.forEach((f) => {
        panel.querySelector(`input[data-key="${f.key}"]`).value = state[f.key];
        panel.querySelector(`[data-val="${f.key}"]`).textContent = state[f.key] + f.unit;
      });
    }
    // 展开/收起面板，并同步无障碍状态
    function toggle(open) {
      panel.hidden = !open;
      fab.setAttribute('aria-expanded', String(open));
    }

    FIELDS.forEach((f) => {
      // 拖动滑块时即时生效并持久化
      panel.querySelector(`input[data-key="${f.key}"]`).addEventListener('input', (e) => {
        state[f.key] = clamp(Number(e.target.value), f);
        panel.querySelector(`[data-val="${f.key}"]`).textContent = state[f.key] + f.unit; // 同步数值文字
        apply();
        save();
      });
    });

    fab.addEventListener('click', () => toggle(panel.hidden)); // 点悬浮按钮切换
    panel.querySelector('[data-act="close"]').addEventListener('click', () => toggle(false)); // 面板内关闭
    panel.querySelector('[data-act="reset"]').addEventListener('click', () => {
      Object.assign(state, DEFAULTS); // 恢复默认值
      sync();
      apply();
      save();
    });
    document.addEventListener('keydown', (e) => {
      if (e.key === 'Escape' && !panel.hidden) toggle(false); // Esc 收起
    });
    document.addEventListener('click', (e) => {
      if (!panel.hidden && !wrap.contains(e.target)) toggle(false); // 点外部区域收起
    });

    sync(); // 初始化滑块位置
    apply(); // 初始化 CSS 变量
  }

  apply(); // 先应用一次，避免首屏闪一下默认效果
  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', mount, { once: true }); // 文档未就绪时等加载完
  else mount(); // 已就绪则立即挂载
})();
