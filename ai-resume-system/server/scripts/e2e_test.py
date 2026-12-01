# -*- coding: utf-8 -*-
"""AI 简历优化系统 端到端验收测试（对应需求文档 AC-USER/RESUME/JOB/ANALYSIS/VERSION/ADMIN/STAT）。
运行前提：服务已在 http://localhost:8080 启动，数据库已导入种子数据。
用法：python e2e_test.py
"""
# 依赖全部来自标准库：无需 pip 安装第三方包即可在任意一台装了 Python 的机器上跑
import json
# time 用于生成唯一账号、轮询间隔与超时判定
import time
# io 用于在内存中拼装 DOCX 的 zip 字节流
import io
# threading 用于并发发起分析（验证 FOR UPDATE 串行化）与后台启动 Mock 服务
import threading
# zipfile 用于构造最小 DOCX 文件
import zipfile
# urllib.request 发送 HTTP 请求
import urllib.request
# urllib.error 捕获 HTTPError，读取非 2xx 的响应体
import urllib.error
# 标准库 HTTP 服务，用来起一个被测的「自定义 API 目标服务」
from http.server import BaseHTTPRequestHandler, HTTPServer
# urlparse 拆路径/查询串；parse_qs 解析参数；quote 对中文参数做 URL 编码
from urllib.parse import urlparse, parse_qs, quote
# escape 对写入 DOCX 的文本做 XML 转义，避免 & < > 破坏文档结构
from xml.sax.saxutils import escape
# Path 以对象方式拼接 fixtures 素材路径
from pathlib import Path

# 被测服务的基地址：脚本按「应用已在 8080 启动」的前提执行
BASE = "http://localhost:8080"
# 每次运行用时间戳后 8 位拼一个唯一账号，保证脚本可重复执行而不撞唯一键
ACCOUNT = "e2e" + str(int(time.time()))[-8:]  # 每次运行使用唯一账号，保证可重复执行
results = []


# 统一 HTTP 调用封装：始终返回 (状态码, 解析后的字典)，4xx/5xx 也不抛异常
def call(method, path, body=None, token=None):
    # 拼接完整 URL
    url = BASE + path
    # 有请求体才序列化，GET 时为 None（urllib 会据此改用无体请求）
    data = json.dumps(body).encode("utf-8") if body is not None else None
    # 构造请求并显式指定方法，才能发送 PATCH/PUT/DELETE
    req = urllib.request.Request(url, data=data, method=method)
    # 统一按 JSON 提交
    req.add_header("Content-Type", "application/json")
    # 需要鉴权时附加 X-Token 头（后端从该头还原当前用户）
    if token:
        req.add_header("X-Token", token)
    try:
        # 2xx 正常分支：读体并解析 JSON
        with urllib.request.urlopen(req, timeout=40) as res:
            return res.status, json.loads(res.read().decode("utf-8"))
    # 4xx/5xx 会抛 HTTPError，但响应体里通常带业务错误码，仍要解析出来
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode("utf-8"))
        except Exception:
            # 响应体不是 JSON 时给空字典兜底，避免脚本因解析异常中断
            return e.code, {}


# 断言并记录一条用例结果；detail 只在失败时打印，保持正常输出干净
def check(name, cond, detail=""):
    # 统一转 bool 存表，便于最后统计通过率
    results.append((name, bool(cond)))
    # PASS/FAIL + 用例名，失败时追加详情
    print(("PASS " if cond else "FAIL ") + name + ((" | " + str(detail)) if detail and not cond else ""))


# 直接取原始文本响应（校验前端静态资源、页面内容时用，不做 JSON 解析）
def raw(path):
    with urllib.request.urlopen(BASE + path, timeout=20) as res:
        # 静态资源较小，一次性读完并解码
        return res.status, res.read().decode("utf-8")


def upload(filename, content, token=None, query=""):
    """构造 multipart/form-data 上传文件（FR-RESUME-04 测试用）；query="?ocr=true" 走 OCR 识别入口（FR-RESUME-05）。"""
    # random boundary 用毫秒时间戳生成，避免同一次运行内多个上传请求撞边界
    boundary = "----e2e" + str(int(time.time() * 1000))
    # 手工拼 multipart 头部：声明字段名 file、文件名与内容类型
    head = (f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{filename}\"\r\n"
            "Content-Type: application/octet-stream\r\n\r\n").encode("utf-8")
    # 头 + 文件字节 + 结束边界，组成完整 multipart 体
    body = head + content + f"\r\n--{boundary}--\r\n".encode()
    # 上传接口固定为 /api/resumes/import，入口标识放在查询串
    req = urllib.request.Request(BASE + "/api/resumes/import" + query, data=body, method="POST")
    # Content-Type 必须带 boundary，后端据此切分表单
    req.add_header("Content-Type", "multipart/form-data; boundary=" + boundary)
    if token:
        req.add_header("X-Token", token)
    try:
        # 2xx：解析后端返回的解析结果（姓名/意向/技能等）
        with urllib.request.urlopen(req, timeout=40) as res:
            return res.status, json.loads(res.read().decode("utf-8"))
    # 4xx/5xx：解析错误体，失败用例需要看 message
    except urllib.error.HTTPError as e:
        try:
            return e.code, json.loads(e.read().decode("utf-8"))
        except Exception:
            return e.code, {}


# 手工构造一个最小 DOCX：本质是 zip 包，核心只有 word/document.xml
def make_docx(paras):
    # XML 声明 + 文档根节点（w:document → w:body）
    xml = ('<?xml version="1.0" encoding="UTF-8" standalone="yes"?>'
           '<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body>'
           # 每个段落包成 w:p/w:r/w:t，文本先做 XML 转义
           + "".join(f"<w:p><w:r><w:t>{escape(p)}</w:t></w:r></w:p>" for p in paras)
           # 闭合文档根节点
           + "</w:body></w:document>")
    # 用内存缓冲承载 zip，避免落盘产生临时文件
    buf = io.BytesIO()
    # 以 deflate 压缩写入，模拟真实 DOCX 的压缩格式
    with zipfile.ZipFile(buf, "w", zipfile.ZIP_DEFLATED) as z:
        # 写入唯一的必需成员 document.xml
        z.writestr("word/document.xml", xml)
    # 取出完整字节流，交给 upload() 发送
    return buf.getvalue()


def make_pdf(lines):
    """生成只含 Helvetica 文本的最小合法 PDF（无需第三方依赖）。"""
    # PDF 字符串转义：反斜杠与圆括号在内容流里有语法含义，必须转义
    def esc(s):
        # 先转义反斜杠，再转义左右括号（顺序不能反）
        return s.replace("\\", r"\\").replace("(", r"\(").replace(")", r"\)")

    # 内容流指令：BT 开始文本块，Tf 设字体与字号，Td 设置起始坐标
    ops = ["BT", "/F1 12 Tf", "72 720 Td"]
    # 逐行输出文本，第一行不移动坐标，后续行用 Td 换行
    for i, line in enumerate(lines):
        # 非首行才需要下移，否则文字会重叠在同一位置
        if i:
            # 相对当前文本位置下移 20 单位（约一行）
            ops.append("0 -20 Td")
        # Tj 显示一行文本，内容用圆括号包裹
        ops.append(f"({esc(line)}) Tj")
    # ET 结束文本块
    ops.append("ET")
    # 内容流按 latin-1 编码（PDF 标准编码，避免中文导致字节数失真）
    stream = ("\n".join(ops)).encode("latin-1")
    # 五个间接对象：目录 / 页树 / 页面 / 字体 / 内容流；顺序即对象号 1-5
    objs = [
        b"<< /Type /Catalog /Pages 2 0 R >>",
        b"<< /Type /Pages /Kids [3 0 R] /Count 1 >>",
        b"<< /Type /Page /Parent 2 0 R /MediaBox [0 0 612 792] "
        b"/Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>",
        b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>",
        # 内容流对象带 /Length，长度必须与实际字节数一致
        b"<< /Length " + str(len(stream)).encode() + b" >>\nstream\n" + stream + b"\nendstream",
    ]
    # 文件以 PDF 版本头开始
    out = bytearray(b"%PDF-1.4\n")
    # 记录每个对象的字节偏移，供 xref 表使用
    offsets = []
    # 对象号从 1 开始，与上面 objs 的下标 +1 对应
    for i, obj in enumerate(objs, 1):
        # 当前偏移即该对象起点
        offsets.append(len(out))
        # 写入「对象号 0 obj + 内容 + endobj」
        out += f"{i} 0 obj\n".encode() + obj + b"\nendobj\n"
    # xref 表的起始偏移，写入 trailer 的 startxref
    xref = len(out)
    # xref 头：从对象 0 开始共 6 条（含一条空闲链首项）
    out += b"xref\n0 6\n0000000000 65535 f \n"
    # 逐条写入 20 字节定长的偏移记录
    for off in offsets:
        # 偏移左补 0 至 10 位，是 PDF 规范的硬性要求
        out += f"{off:010d} 00000 n \n".encode()
    # trailer 指向目录对象，并给出 xref 偏移与文件结束标记
    out += b"trailer\n<< /Size 6 /Root 1 0 R >>\nstartxref\n" + str(xref).encode() + b"\n%%EOF\n"
    # 返回完整 PDF 字节流
    return bytes(out)


# 轮询任务直到终态（success/failed），超时返回空字典让用例判失败
def wait_done(task_id, token, timeout=40):
    # 循环次数 = 秒数 × 2，即每 0.5 秒查一次
    for _ in range(timeout * 2):
        # 查任务详情；状态码不参与判断，终态以 body 里的 status 为准
        _, r = call("GET", "/api/analyses/" + task_id, token=token)
        # 业务数据在 data 字段下
        t = r.get("data", {})
        # 到终态即可返回
        if t.get("status") in ("success", "failed"):
            return t
        # 未到终态则等待半秒再查
        time.sleep(0.5)
    # 超时未达终态：返回空字典，后续断言自然失败并打印空详情
    return {}


# Mock 目标服务端口，与 mock_ai_server.py 的默认 8099 区分用途（此处是被调用的「第三方接口」）
MOCK_PORT = 8099
MOCK_BASE = "http://127.0.0.1:%d" % MOCK_PORT
# /flaky 的调用计数：前两次返回 500、第三次成功，用于验证失败重试
_flaky_count = {"n": 0}


# 自定义 API 调用用例的目标服务：覆盖 200/404/500 重试/慢响应/大响应五种返回
class MockTarget(BaseHTTPRequestHandler):
    """自定义 API 调用用例的目标服务：覆盖 200 / 404 / 500 重试 / 慢响应 / 大响应。"""

    def log_message(self, *args):
        pass
# 每个响应体只发一次，客户端断开后写失败属正常，静默忽略

    # 统一发送：payload 支持 str 与 bytes，content_type 可覆盖（纯文本场景）
    def _send(self, status, payload, content_type="application/json; charset=UTF-8"):
        # bytes 原样发送，str 按 UTF-8 编码
        body = payload if isinstance(payload, bytes) else payload.encode("utf-8")
        # 写状态行
        self.send_response(status)
        # 声明内容类型，默认 JSON
        self.send_header("Content-Type", content_type)
        # 显式长度，便于客户端判断读完
        self.send_header("Content-Length", str(len(body)))
        # 结束响应头
        self.end_headers()
        try:
            self.wfile.write(body)
        # 客户端已超时断开时写体会抛这两类异常，属预期情况，直接忽略
        except (BrokenPipeError, ConnectionAbortedError):
            # 标记：客户端已断开
            pass  # 客户端已超时断开

    # 按路径分发到不同行为：本类就是「各种异常返回」的集合
    def _handle(self):
        # 只取路径部分，查询串单独解析
        path = urlparse(self.path).path
        # 同名参数出现多次时保留列表，只出现一次时降级为标量，便于断言
        query = {k: v[0] if len(v) == 1 else v for k, v in parse_qs(urlparse(self.path).query).items()}
        # /echo：把请求原样回显，用于验证方法/头/查询串/请求体拼接是否正确
        if path == "/echo":
            # 回显内容包含方法、路径、查询串、鉴权头、内容类型与请求体
            self._send(200, json.dumps({
                "method": self.command,
                "path": path,
                "query": query,
                "authorization": self.headers.get("Authorization"),
                "contentType": self.headers.get("Content-Type"),
                # 请求体单独读取，需在构造响应前拿到
                "body": self._read_body(),
            }, ensure_ascii=False))
        # /flaky：前两次 500、第三次 200，用于验证「失败后按配置重试」
        elif path == "/flaky":
            # 全局计数器自增（单线程 HTTPServer，无并发写竞争）
            _flaky_count["n"] += 1
            # 前两次返回 500，第三次开始返回 200
            self._send(500 if _flaky_count["n"] < 3 else 200,
                       json.dumps({"attempt": _flaky_count["n"]}))
        # /slow：固定延迟 2 秒，用于验证客户端超时是否按配置中断
        elif path == "/slow":
            # 阻塞 2 秒后返回
            time.sleep(2)
            self._send(200, "slow ok", "text/plain; charset=UTF-8")
        # /big：返回 80KB 文本，用于验证响应体截断（后端上限 64KB）
        elif path == "/big":
            # 80KB > 64KB，触发截断标记
            self._send(200, b"x" * 80000, "text/plain; charset=UTF-8")
        else:
            # 其他路径统一 404，验证「4xx 不重试」
            self._send(404, json.dumps({"error": "not found"}))

    # 读取请求体：没有 Content-Length 时返回空串
    def _read_body(self):
        # 头里可能为 None，用 or 0 兜底再转 int
        length = int(self.headers.get("Content-Length") or 0)
        # 有长度才读，避免阻塞等待
        return self.rfile.read(length).decode("utf-8") if length else ""

    do_GET = _handle
    do_POST = _handle
    do_PUT = _handle
    do_DELETE = _handle


# 启动 Mock 目标服务：端口被占用时返回 None，相关用例按 SKIP 处理
def start_mock():
    """启动目标服务；端口被占用时返回 None，用例按 SKIP 处理。"""
    # 绑定失败（端口占用）不应让整份测试崩溃
    try:
        srv = HTTPServer(("127.0.0.1", MOCK_PORT), MockTarget)
    except OSError as e:
        # 明确提示 SKIP 及原因，便于判断是环境问题还是断言失败
        print("SKIP 自定义 API 调用用例：%d 端口不可用（%s）" % (MOCK_PORT, e))
        return None
    # 后台守护线程跑服务循环，主线程继续执行用例；daemon 保证进程退出时不被阻塞
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    return srv


def main():
    # ---------- 前端接入检查 ----------
    # 直接取 api.js 原文：它必须是真实 fetch 封装，不能残留前端本地桩数据
    status, js = raw("/api.js")
    # 验收点：返回 200、含 fetch( 调用、不含 Store.db（旧本地桩）
    check("前端 API 层已对接后端（fetch，无本地桩）",
          status == 200 and "fetch(" in js and "Store.db" not in js)
    # 取首页 HTML
    status, html = raw("/")
    # 验收点：首页可访问且引用了 api.js
    check("首页可访问且加载 api.js", status == 200 and "api.js" in html)
    # 取对比页 HTML
    status, compare_page = raw("/student/compare.html")
    # 验收点：页面可访问、标题正确、同样加载 api.js
    check("简历对比页面可访问", status == 200 and "简历对比" in compare_page and "api.js" in compare_page)
    # 验收点：api.js 里确实有导入与对比两个方法（说明前端已接后端接口）
    check("前端 API 含导入与对比方法", "importFile" in js and "resumes/compare" in js)
    # 取简历编辑页与列表页 HTML：验证前端提供 OCR 识别入口（按钮、拖放区、独立文件框）
    _, edit_page = raw("/student/resume-edit.html")
    _, resumes_page = raw("/student/resumes.html")
    check("前端提供 OCR 识别入口（编辑页按钮 + 拖放区 + 列表页链接）",
          status == 200 and 'id="ocrBtn"' in edit_page and 'id="ocrZone"' in edit_page
          and 'id="ocrFile"' in edit_page and "entry=ocr" in resumes_page and "ocrStatus" in js)
    # 取 API 控制台页面
    status, console_page = raw("/student/api-console.html")
    check("API 控制台页面可访问且加载 api.js",
          status == 200 and "API 控制台" in console_page and "api.js" in console_page)
    # 验收点：控制台页面加载 api.js，且 api.js 提供自定义 API 调用与离线补偿方法
    check("前端 API 含自定义 API 调用方法",
          "invokeByName" in js and "user-apis" in js and "syncPending" in js)

    # ---------- AC-USER-01 正常登录 ----------
    # 用种子账号登录，验证正常登录路径
    _, r = call("POST", "/api/auth/login", {"account": "linzhiyuan", "password": "123456"})
    # 验收点：code=0 且角色为 student（后端角色按小写返回）
    check("AC-USER-01 学生正常登录", r.get("code") == 0 and r["data"]["role"] == "student")
    # 保存学生令牌，后续学生侧用例复用
    student = r["data"]["token"]

    # 错误密码
    _, r = call("POST", "/api/auth/login", {"account": "linzhiyuan", "password": "wrong"})
    # 验收点：统一提示「账号或密码错误」，不暴露账号是否存在
    check("登录：错误密码统一提示", r.get("code") == 1 and r.get("message") == "账号或密码错误", r)

    # 种子数据中 heyutong 状态为 DISABLED
    _, r = call("POST", "/api/auth/login", {"account": "heyutong", "password": "123456"})
    # 验收点：禁用账号不能登录，且提示中包含「禁用」
    check("AC-USER-03 禁用账号无法登录", r.get("code") == 1 and "禁用" in r.get("message", ""), r)

    # ---------- BR-USER-01 未登录拦截 ----------
    # 不带 X-Token 访问需要登录的接口
    status, r = call("GET", "/api/resumes")
    # 验收点：HTTP 401 且业务码为 1
    check("BR-USER-01 未登录返回 401", status == 401 and r.get("code") == 1)

    # ---------- 注册 ----------
    # 用本次运行的唯一账号注册
    _, r = call("POST", "/api/auth/register", {"account": ACCOUNT, "password": "123456", "name": "端到端测试"})
    # 验收点：注册成功
    check("FR-USER-01 注册新账号", r.get("code") == 0, r)
    # 同一账号再注册一次
    _, r = call("POST", "/api/auth/register", {"account": ACCOUNT, "password": "123456", "name": "重复"})
    # 验收点：账号唯一性生效，提示「账号已存在」
    check("FR-USER-01 账号唯一性", r.get("code") == 1 and r.get("message") == "账号已存在", r)
    # 2 位账号低于最小长度限制
    _, r = call("POST", "/api/auth/register", {"account": "ab", "password": "123456", "name": "短账号"})
    # 验收点：长度校验拦截
    check("FR-USER-01 账号长度校验", r.get("code") == 1, r)

    # 注册后登录，拿到新用户令牌与 id
    _, r = call("POST", "/api/auth/login", {"account": ACCOUNT, "password": "123456"})
    # 新用户令牌：用于后续所有「本人数据」用例
    token = r["data"]["token"]
    # 新用户 id：管理端禁用/启用用例需要它
    new_uid = r["data"]["id"]

    # ---------- AC-RESUME-01/02 简历 ----------
    # 构造一份「求职意向为空」的非法简历：其余字段齐备，只留 target 为空
    bad = {"name": "测试简历", "personName": "测试", "target": "", "summary": "", "skills": [],
           "education": [{"school": "江南大学", "major": "软件工程", "degree": "本科", "period": "2023-2027", "gpa": ""}],
           "projects": [{"title": "二手平台", "role": "后端", "period": "2025", "desc": "使用 Spring Boot 实现订单模块"}]}
    # 提交非法简历
    _, r = call("POST", "/api/resumes", bad, token)
    # 验收点：被拒绝且提示定位到「求职意向」，错误信息要能指导用户改哪一项
    check("AC-RESUME-01 求职意向为空拒绝保存", r.get("code") == 1 and "求职意向" in r.get("message", ""), r)

    # 在非法简历基础上补齐意向、简介与技能，得到一份合法简历
    good = dict(bad, target="Java 后端开发实习生", summary="软件工程本科在读，熟悉 Java 与 Spring Boot，寻找后端实习。",
                skills=["Java", "Spring Boot", "MySQL", "Git"])
    # 提交合法简历
    _, r = call("POST", "/api/resumes", good, token)
    # 验收点：保存成功
    check("AC-RESUME-02 简历保存成功", r.get("code") == 0, r)
    # 保存简历 id，后续分析/导出/版本用例都基于它
    resume_id = r["data"]["id"]
    # 验收点：完整度按已填字段计算，应大于 0
    check("新建简历完整度>0", r["data"]["completeness"] > 0)

    # 技能里混入大小写与尾部空格重复项，验证去重规则（DR-007）
    dup = dict(good, name="重复技能简历", skills=["Java", "Java ", "java", "MySQL"])
    # 提交带重复技能的简历
    _, r = call("POST", "/api/resumes", dup, token)
    # 统一转小写后比对，屏蔽大小写差异
    saved_skills = [s.lower() for s in r.get("data", {}).get("skills", [])]
    # 验收点：只保留 java 与 mysql 两项（Java/Java /java 视为同一项）
    check("DR-007 技能大小写不敏感去重",
          r.get("code") == 0 and saved_skills == ["java", "mysql"], r)

    # 查简历列表
    _, r = call("GET", "/api/resumes", token=token)
    # 验收点：新建简历的 versionCount 为 1（采纳优化后才会增长）
    check("FR-RESUME-02 列表含版本数", r["data"][0]["versionCount"] == 1, r)

    # ---------- 导出与删除（扩展） ----------
    # 新建一份一次性简历，专门用于导出与删除，避免污染主简历
    _, r = call("POST", "/api/resumes", dict(good, name="导出与删除测试"), token)
    # 临时简历 id
    tmp_id = r["data"]["id"]
    # 导出 Markdown
    _, r = call("GET", "/api/resumes/" + tmp_id + "/export?format=md", token=token)
    # 取业务数据
    d = r.get("data", {})
    # 验收点：导出内容以「# 测试」开头（Markdown 一级标题），文件名以 .md 结尾
    check("FR-RESUME-06 导出 Markdown 含标题与文件名",
          r.get("code") == 0 and d.get("content", "").startswith("# 测试")
          and d.get("fileName", "").endswith(".md"), d.get("fileName"))
    # 导出纯文本
    _, r = call("GET", "/api/resumes/" + tmp_id + "/export?format=txt", token=token)
    # 验收点：纯文本用【专业技能】这类分节标题组织内容
    check("FR-RESUME-06 导出纯文本含分节标题",
          r.get("code") == 0 and "【专业技能】" in r["data"]["content"], r)
    # 批量删除接口传单个 id
    _, r = call("POST", "/api/resumes/batch-delete", {"ids": [tmp_id]}, token)
    # 验收点：deleted=1，返回删除条数便于前端提示
    check("FR-RESUME-06 删除简历成功", r.get("code") == 0 and r["data"]["deleted"] == 1, r)
    # 删除后再查该简历
    _, r = call("GET", "/api/resumes/" + tmp_id, token=token)
    # 验收点：已删除的简历不可再访问（业务码 1）
    check("FR-RESUME-06 删除后不可再访问", r.get("code") == 1, r)
    # 传空 id 列表
    _, r = call("POST", "/api/resumes/batch-delete", {"ids": []}, token)
    # 验收点：空列表被拒绝，防止误删全量数据
    check("FR-RESUME-06 空列表删除被拒绝", r.get("code") == 1, r)

    # ---------- AC-USER-02 越权 ----------
    # 简历 1 属于种子用户 linzhiyuan，这里用新用户令牌访问
    _, r = call("GET", "/api/resumes/1", token=token)  # 简历 1 属于 linzhiyuan
    # 验收点：越权被拒绝且提示「无权」，而不是返回他人数据
    check("AC-USER-02 越权访问他人简历被拒绝", r.get("code") == 1 and "无权" in r.get("message", ""), r)
    # 换回简历所有者的令牌再访问同一份简历
    _, r = call("GET", "/api/resumes/1", token=student)
    # 验收点：本人可正常访问，证明上一条拒绝是权限判断而非数据不存在
    check("本人可访问本人简历", r.get("code") == 0)

    # ---------- AC-JOB-01 岗位 ----------
    # 岗位名称为空、JD 长度合法
    _, r = call("POST", "/api/jobs", {"title": "", "jd": "x" * 60}, token)
    # 验收点：被拒绝且提示定位到「岗位名称」
    check("岗位名称为空拒绝", r.get("code") == 1 and "岗位名称" in r.get("message", ""), r)
    # 提交一份合法岗位：JD 关键词与简历技能部分重叠，便于后续算匹配度
    _, r = call("POST", "/api/jobs", {"title": "Java 后端开发实习生", "company": "测试公司",
                                      "jd": "负责后端服务开发，要求熟悉 Java、Spring Boot、MySQL 与 Redis，了解消息队列。",
                                      "keywords": ["Java", "Spring Boot", "MySQL", "Redis", "消息队列"]}, token)
    # 验收点：岗位保存成功
    check("AC-JOB-01 岗位保存成功", r.get("code") == 0, r)
    # 岗位 id，后续分析/匹配度/对比用例都基于它
    job_id = r["data"]["id"]

    # ---------- AC-ANALYSIS-01/04 规则模式分析 ----------
    # 固定 demo.mode=rule：无论服务是否启用 AI，本脚本都走规则路径，保证结果可重复；
    # AI 成功/失败路径由 ai_e2e_test.py（Mock）与 ai_real_test.py（真实供应商）覆盖。
    # 用 demo.mode=rule 强制走规则路径：无论服务是否启用 AI 都能得到确定结果
    _, r = call("POST", "/api/analyses", {"resumeId": resume_id, "jobId": job_id, "demo": {"mode": "rule"}}, token)
    # 验收点：任务创建后状态为 analyzing（异步执行）
    check("FR-ANALYSIS-01 任务创建为分析中", r.get("code") == 0 and r["data"]["status"] == "analyzing", r)
    # 任务 id，用于轮询结果
    task_id = r["data"]["id"]

    # 同一简历 + 同一岗位再次发起：应被「进行中」限制拦住
    # AC-ANALYSIS-02 重复发起
    # 重复发起分析
    _, r = call("POST", "/api/analyses", {"resumeId": resume_id, "jobId": job_id, "demo": {"mode": "rule"}}, token)
    # 验收点：拒绝且提示包含「进行中」，防止同一份简历被反复分析
    check("AC-ANALYSIS-02 进行中任务重复发起被拒绝", r.get("code") == 1 and "进行中" in r.get("message", ""), r)

    # 轮询等待规则分析完成
    t = wait_done(task_id, token)
    # 验收点：状态成功且 mode=rule，说明确实走的是规则降级路径
    check("AC-ANALYSIS-04 规则模式降级完成", t.get("status") == "success" and t.get("mode") == "rule", t)
    # 验收点：分数为整数、建议非空、缺失关键词里包含 JD 有而简历无的 Redis
    check("分析结果含匹配度/建议/缺失关键词",
          isinstance(t.get("score"), int) and len(t.get("suggestions", [])) > 0 and "Redis" in t.get("missing", []), t)

    # 简历原文未被分析修改
    # 重新读取简历原文
    _, r = call("GET", "/api/resumes/" + resume_id, token=token)
    # 验收点：分析只读不写，简历的意向与版本号都未变化
    check("分析后简历内容未改变", r["data"]["target"] == "Java 后端开发实习生" and r["data"]["version"] == 1)

    # ---------- AC-ANALYSIS-03 失败与重试 ----------
    # 用 demo.fail 强制制造一次失败任务
    _, r = call("POST", "/api/analyses", {"resumeId": resume_id, "jobId": job_id, "demo": {"fail": True}}, token)
    # 失败任务 id
    fail_id = r["data"]["id"]
    # 等失败任务到达终态
    ft = wait_done(fail_id, token)
    # 验收点：失败任务必须带 reason，前端要向用户展示失败原因
    check("AC-ANALYSIS-03 失败任务含原因", ft.get("status") == "failed" and ft.get("reason"), ft)
    # 尝试对失败任务采纳建议
    _, r = call("POST", "/api/analyses/" + fail_id + "/versions", {"note": "x"}, token)
    # 验收点：失败任务没有建议可采纳，应被拒绝
    check("失败任务不能直接采纳", r.get("code") == 1, r)
    # 重新发起一次分析（重试）
    _, r = call("POST", "/api/analyses", {"resumeId": resume_id, "jobId": job_id, "demo": {"mode": "rule"}}, token)
    # 验收点：生成的是新任务 id，而不是复用失败任务
    check("AC-ANALYSIS-03 重试生成新任务", r.get("code") == 0 and r["data"]["id"] != fail_id)
    # 重试任务 id，后续反馈/采纳/面试题用例都以它为基础
    retry_id = r["data"]["id"]
    # 等重试任务完成
    rt = wait_done(retry_id, token)
    # 验收点：重试成功，证明失败不影响后续流程
    check("重试任务成功", rt.get("status") == "success", rt)

    # ---------- FR-ANALYSIS-04 反馈（覆盖式） ----------
    # 第一次提交反馈：有用
    _, r = call("POST", "/api/analyses/" + retry_id + "/feedback", {"type": "useful", "note": "有帮助"}, token)
    # 验收点：提交成功且类型为 useful
    check("反馈提交成功", r.get("code") == 0 and r["data"]["type"] == "useful", r)
    # 第二次提交反馈：无用（覆盖式更新，不新增记录）
    _, r = call("POST", "/api/analyses/" + retry_id + "/feedback", {"type": "useless", "note": "一般"}, token)
    # 验收点：类型被覆盖为 useless，说明同一任务只保留一条反馈
    check("反馈重复提交覆盖", r.get("code") == 0 and r["data"]["type"] == "useless", r)

    # ---------- AC-ANALYSIS-05 记录仅本人可见 ----------
    # 查当前用户的分析记录列表
    _, r = call("GET", "/api/analyses", token=token)
    # 验收点：列表里不出现种子用户的任务 a1/a2，证明按用户隔离
    check("AC-ANALYSIS-05 分析记录仅本人", all(x["id"] not in ("a1", "a2") for x in r["data"]))
    # 直接按 id 查他人的任务 a1
    _, r = call("GET", "/api/analyses/a1", token=token)
    # 验收点：越权查看被拒绝
    check("越权查看他人分析被拒绝", r.get("code") == 1 and "无权" in r.get("message", ""), r)

    # ---------- AC-VERSION-01/02 采纳与对比 ----------
    # 先试一次「修改说明为空」的采纳请求
    _, r = call("POST", "/api/analyses/" + retry_id + "/versions",
                # 传入空的 note 与空技能/项目，只保留 summary
                {"note": "", "summary": "s", "skills": [], "projects": []}, token)
    # 验收点：修改说明必填，被拒绝并提示「修改说明」
    check("修改说明必填", r.get("code") == 1 and "修改说明" in r.get("message", ""), r)

    # 读取当前简历，取现有内容作为采纳的基线
    _, r = call("GET", "/api/resumes/" + resume_id, token=token)
    # 当前简历详情（含教育/项目/技能）
    current = r["data"]
    # 构造新项目列表：在原描述后追加量化结果，模拟「按建议优化」
    new_projects = [dict(current["projects"][0], desc="使用 Spring Boot 实现订单模块；引入 Redis 缓存，接口平均响应从 420ms 降至 130ms。")]
    # 正式采纳：带修改说明、原 summary、追加 Redis 技能、替换项目描述
    _, r = call("POST", "/api/analyses/" + retry_id + "/versions",
                {"note": "按 JD 补充 Redis 与量化结果", "summary": current["summary"],
                 "skills": current["skills"] + ["Redis"], "projects": new_projects}, token)
    # 验收点：生成版本 2（原版本号 1 递增）
    check("AC-VERSION-01 采纳生成版本 2", r.get("code") == 0 and r["data"]["version"] == 2, r)

    # 查版本列表
    _, r = call("GET", "/api/resumes/" + resume_id + "/versions", token=token)
    # 验收点：共 2 个版本，且最新版本记录了来源任务（sourceTask）
    check("版本列表含 2 个版本且关联来源任务", len(r["data"]["versions"]) == 2 and r["data"]["versions"][0]["sourceTask"], r)

    # 对比版本 1 与版本 2
    _, r = call("GET", "/api/resumes/" + resume_id + "/versions/compare?a=1&b=2", token=token)
    # 取版本 a（即 1）的技能快照
    a_skills = r["data"]["a"]["snapshot"]["skills"]
    # 取版本 b（即 2）的技能快照
    b_skills = r["data"]["b"]["snapshot"]["skills"]
    # 验收点：v1 无 Redis、v2 有 Redis，证明对比取到的是两份快照的真实差异
    check("AC-VERSION-02 版本对比可取两版本差异", r.get("code") == 0 and "Redis" not in a_skills and "Redis" in b_skills, r)

    # 对比一个不存在的版本 9
    _, r = call("GET", "/api/resumes/" + resume_id + "/versions/compare?a=1&b=9", token=token)
    # 验收点：明确提示版本不存在，而不是静默返回空
    check("不存在的版本提示", r.get("code") == 1 and "不存在" in r.get("message", ""), r)

    # ---------- FR-JOB-02 岗位匹配度排序 ----------
    # 再建一个与简历几乎无交集的 Go 岗位，用于验证排序与 0 分情况
    _, r = call("POST", "/api/jobs", {"title": "Go 服务端实习生", "company": "另一家公司",
                                      "jd": "负责 Go 服务开发，要求熟悉 Kubernetes、分布式系统与 gRPC。",
                                      "keywords": ["Go", "Kubernetes", "分布式"]}, token)
    # 验收点：第二个岗位创建成功
    check("FR-JOB-02 第二个岗位创建", r.get("code") == 0, r)
    # 第二个岗位 id
    job2_id = r["data"]["id"]

    # 按简历计算所有岗位的匹配度
    _, r = call("GET", "/api/jobs/match?resumeId=" + resume_id, token=token)
    # 取岗位列表；失败时用空列表，让后续断言给出更直观的失败信息
    jobs = r.get("data", {}).get("jobs", []) if r.get("code") == 0 else []
    # 以 id 为键建索引，便于按岗位断言
    by_id = {j["id"]: j for j in jobs}
    # 验收点：返回 2 个岗位、排序后第一个是匹配度更高的 job_id、其分数为 80（5 个关键词命中 4 个）
    check("FR-JOB-02 匹配度按覆盖率计算并排序",
          r.get("code") == 0 and len(jobs) == 2 and jobs[0]["id"] == job_id
          and by_id.get(job_id, {}).get("matchScore") == 80, jobs)
    # 验收点：返回命中与缺失关键词明细，缺失里含「消息队列」，命中里含 Java，且 Go 岗位为 0 分
    check("FR-JOB-02 返回命中与缺失关键词",
          "消息队列" in by_id.get(job_id, {}).get("missing", [])
          and "Java" in by_id.get(job_id, {}).get("matched", [])
          and by_id.get(job2_id, {}).get("matchScore") == 0, jobs)
    # 用他人简历计算匹配度
    _, r = call("GET", "/api/jobs/match?resumeId=1", token=token)
    # 验收点：被拒绝且提示「无权」
    check("FR-JOB-02 不能用他人简历计算匹配度", r.get("code") == 1 and "无权" in r.get("message", ""), r)

    # ---------- FR-JOB-03 多简历对比 ----------
    # 构造第二份简历：技能更少，匹配度应低于主简历
    second = dict(good, name="第二版简历", summary="Java 后端方向，熟悉 MySQL 与 Git，项目经验较少。",
                  skills=["Java", "MySQL", "Git"])
    # 提交第二份简历
    _, r = call("POST", "/api/resumes", second, token)
    # 第二份简历 id
    second_id = r["data"]["id"]
    # 验收点：第二份简历创建成功
    check("FR-JOB-03 准备第二份简历", r.get("code") == 0, r)

    # 对同一岗位对比两份简历（resumeIds 逗号分隔）
    _, r = call("GET", "/api/jobs/" + job_id + "/resumes/compare?resumeIds=" + resume_id + "," + second_id,
                token=token)
    # 取业务数据
    data = r.get("data", {})
    # 对比条目列表
    items = data.get("items", [])
    # 验收点：返回 2 条对比结果，且岗位关键词总数为 5
    check("FR-JOB-03 返回两份简历的对比结果",
          r.get("code") == 0 and len(items) == 2 and data["job"]["keywordCount"] == 5, r)
    # 验收点：按匹配度倒序、首位标记 bestMatch、首位分数高于次位
    check("FR-JOB-03 按匹配度倒序并标记最匹配",
          items and items[0]["resumeId"] == resume_id and items[0]["matchScore"] == 80
          and items[0]["bestMatch"] is True and items[0]["matchScore"] > items[1]["matchScore"], items)
    # 验收点：标记完整度最高项，且每条都带 missing 字段（前端要展示缺失项）
    check("FR-JOB-03 标记完整度最高且含缺失关键词",
          any(x["bestCompleteness"] for x in items) and all("missing" in x for x in items), items)

    # 只传 1 份简历
    _, r = call("GET", "/api/jobs/" + job_id + "/resumes/compare?resumeIds=" + resume_id, token=token)
    # 验收点：少于 2 份被拒绝，提示里给出 2~3 的区间
    check("FR-JOB-03 少于 2 份拒绝", r.get("code") == 1 and "2~3" in r.get("message", ""), r)
    # 传 4 份简历
    _, r = call("GET", "/api/jobs/" + job_id + "/resumes/compare?resumeIds=1,2,3,4", token=token)
    # 验收点：超过 3 份被拒绝，提示里带「3 份」
    check("FR-JOB-03 超过 3 份拒绝", r.get("code") == 1 and "3 份" in r.get("message", ""), r)
    # 传两份相同的简历
    _, r = call("GET", "/api/jobs/" + job_id + "/resumes/compare?resumeIds=" + resume_id + "," + resume_id,
                # 验收点：重复简历被拒绝，避免出现无意义的自我对比
                token=token)
    check("FR-JOB-03 重复简历拒绝", r.get("code") == 1 and "重复" in r.get("message", ""), r)
    # 混入他人简历 1
    _, r = call("GET", "/api/jobs/" + job_id + "/resumes/compare?resumeIds=" + resume_id + ",1", token=token)
    # 验收点：越权被拒绝，对比接口也要做归属校验
    check("FR-JOB-03 不能用他人简历对比", r.get("code") == 1 and "无权" in r.get("message", ""), r)

    # ---------- FR-RESUME-03 敏感信息脱敏提醒 ----------
    # 读取主简历（内容不含敏感信息）
    _, r = call("GET", "/api/resumes/" + resume_id, token=token)
    # 验收点：没有敏感信息时警告列表为空，不能误报
    check("FR-RESUME-03 无敏感信息时不误报",
          r.get("code") == 0 and r["data"].get("sensitiveWarnings") == [], r)

    # 构造含手机号、身份证号、银行卡号三种敏感信息的简历
    risky = dict(good, name="含敏感信息简历", phone="13812345678",
                 summary="身份证 110101199003071234，银行卡 6222020200112233445，联系电话 13900001111。")
    # 提交含敏感信息的简历
    _, r = call("POST", "/api/resumes", risky, token)
    # 取后端返回的脱敏警告列表
    warnings = r.get("data", {}).get("sensitiveWarnings", [])
    # 用集合收集命中的类型，便于「包含」判断
    types = {w["type"] for w in warnings}
    # 验收点：三类敏感信息都命中
    check("FR-RESUME-03 命中手机号/身份证号/银行卡号",
          r.get("code") == 0 and {"手机号", "身份证号", "银行卡号"} <= types, r)
    # 把所有脱敏后的文本拼起来检查
    masked_text = " ".join(w["masked"] for w in warnings)
    # 验收点：返回值里不能出现任何原始号码，只允许掩码形式
    check("FR-RESUME-03 只返回脱敏结果",
          "110101199003071234" not in masked_text and "6222020200112233445" not in masked_text
          and "13812345678" not in masked_text, masked_text)
    # 验收点：只是提醒，不阻断保存（仍返回简历 id）
    check("FR-RESUME-03 提醒不阻断保存", r.get("code") == 0 and bool(r["data"].get("id")), r)

    # ---------- FR-RESUME-04 文件导入 ----------
    # 构造一份结构清晰的 TXT 简历：姓名/意向/联系方式/简介/技能/项目/教育按行分节
    txt = ("林知远\n求职意向：Java 后端开发实习生\n电话：13812345678 邮箱：linzhiyuan@example.com\n"
           "个人简介\n软件工程本科在读，熟悉 Java、Spring Boot 与 MySQL。\n"
           "技能清单\nJava、Spring Boot、MySQL、Redis\n"
           "项目经历\n校园二手交易平台\n2025.03 - 2025.09 负责订单模块，使用 Spring Boot。\n"
           "实验室设备预约系统\n2025.10 - 2026.01 负责权限模块，使用 Redis。\n"
           "教育经历\n江南大学 软件工程 本科")
    # 上传 TXT 简历
    _, r = upload("导入测试.txt", txt.encode("utf-8"), token)
    # 取解析结果
    d = r.get("data", {})
    # 验收点：解析出姓名、意向含 Java、手机号原样保留
    check("FR-RESUME-04 TXT 解析姓名/意向/联系方式",
          r.get("code") == 0 and d.get("personName") == "林知远"
          and "Java" in d.get("target", "") and d.get("phone") == "13812345678", r)
    # 验收点：技能按分隔符拆开、项目解析出 2 条
    check("FR-RESUME-04 TXT 解析技能与项目",
          r.get("code") == 0 and "Spring Boot" in d.get("skills", [])
          and len(d.get("projects", [])) == 2, d)
    # 验收点：返回草稿提示（warnings）与文本预览（textPreview），前端据此提示用户核对
    check("FR-RESUME-04 返回草稿提示与文本预览",
          r.get("code") == 0 and bool(d.get("warnings")) and bool(d.get("textPreview")), d)

    # Windows 记事本保存的 UTF-8 文本带 BOM，首个字段不应残留不可见字符
    _, r = upload("bom.txt", ("\ufeff" + txt).encode("utf-8"), token)
    # 取解析结果
    d = r.get("data", {})
    # 验收点：BOM 被清理，姓名不含不可见字符
    check("FR-RESUME-04 TXT 带 BOM 时姓名不含不可见字符",
          r.get("code") == 0 and d.get("personName") == "林知远", d)

    # 构造 DOCX：按段落数组生成，与 TXT 内容等价
    docx = make_docx(["林知远", "求职意向：Java 后端开发实习生", "电话：13812345678 邮箱：linzhiyuan@example.com",
                      "个人简介", "软件工程本科在读，熟悉 Java、Spring Boot 与 MySQL。",
                      "技能清单", "Java、Spring Boot、MySQL、Redis",
                      "项目经历", "校园二手交易平台", "负责订单模块，使用 Spring Boot 与 MySQL。"])
    # 上传 DOCX
    _, r = upload("导入测试.docx", docx, token)
    # 验收点：姓名解析正确、技能中含 MySQL
    check("FR-RESUME-04 DOCX 解析",
          r.get("code") == 0 and r["data"]["personName"] == "林知远"
          and "MySQL" in r["data"]["skills"], r)

    # 构造最小 PDF：英文文本 + 手机号，验证 PDF 文本抽取能力
    pdf = make_pdf(["Lin Zhiyuan", "Java Spring Boot MySQL Redis", "Phone 13812345678"])
    # 上传 PDF
    _, r = upload("导入测试.pdf", pdf, token)
    # 验收点：技能含 Java、手机号解析正确
    check("FR-RESUME-04 PDF 解析",
          r.get("code") == 0 and "Java" in r["data"]["skills"]
          and r["data"]["phone"] == "13812345678", r)

    # .doc（Word 97-2003 二进制）：真实文件解析 + 损坏文件拒绝
    # fixtures/sample.doc 是真实 Word 97-2003 二进制文件，路径相对本脚本目录
    doc_path = Path(__file__).parent / "fixtures" / "sample.doc"
    # 素材存在才跑该用例，缺失时单独报一条失败，而不是让整组用例静默跳过
    if doc_path.exists():
        # 上传真实 DOC
        _, r = upload("陈明远简历.doc", doc_path.read_bytes(), token)
        # 取解析结果
        d = r.get("data", {})
        # 验收点：姓名/意向/手机号解析正确
        check("FR-RESUME-04 DOC 解析姓名/意向/联系方式",
              r.get("code") == 0 and d.get("personName") == "陈明远"
              and "Java" in d.get("target", "") and d.get("phone") == "13912345678", d)
        # 验收点：技能解析正确（大小写与空格已归一）
        check("FR-RESUME-04 DOC 解析技能",
              r.get("code") == 0 and "Spring Boot" in d.get("skills", []), d.get("skills"))
    # 素材缺失分支
    else:
        # 显式记为失败并说明缺哪个文件，避免「假通过」
        check("FR-RESUME-04 DOC 测试素材存在", False, "fixtures/sample.doc 缺失")

    # 构造一个只有 OLE 头、其余全零的损坏文件
    _, r = upload("损坏.doc", b"\xd0\xcf\x11\xe0\xa1\xb1\x1a\xe1" + b"\x00" * 200, token)
    # 验收点：损坏的 DOC 被拒绝，不能返回半成品草稿
    check("FR-RESUME-04 损坏的 DOC 被拒绝", r.get("code") == 1, r)

    # ---------- FR-RESUME-05 扫描件与图片 OCR ----------
    # 图片简历素材（PNG）
    png_path = Path(__file__).parent / "fixtures" / "resume_photo.png"
    # 素材存在才跑 OCR 用例
    if png_path.exists():
        # 上传图片简历
        _, r = upload("张伟简历.png", png_path.read_bytes(), token)
        # 取失败/提示信息；成功时为空串
        msg = r.get("message", "") or ""
        # OCR 需要视觉模型：未以 AI 模式启动时后端会明确拒绝，这两句提示即该情形
        ocr_skip = r.get("code") == 1 and ("扫描件识别需要视觉模型" in msg or "扫描件识别已关闭" in msg)
        # 属环境不满足而非功能缺陷
        if ocr_skip:
            # 打印 SKIP 并说明原因，保持通过率统计不被环境问题污染
            print("SKIP FR-RESUME-05 OCR 用例：服务未以 AI 模式启动（" + msg[:40] + "）")
        # 否则进入正常断言
        else:
            # 取解析结果
            d = r.get("data", {})
            # 验收点：OCR 识别出姓名与手机号
            check("FR-RESUME-05 图片简历 OCR 识别基本信息",
                  r.get("code") == 0 and d.get("personName") == "张伟"
                  and d.get("phone") == "13800138000", d)
            # 验收点：OCR 识别出技能清单，含 Spring Boot 与消息队列
            check("FR-RESUME-05 图片 OCR 识别技能",
                  "Spring Boot" in d.get("skills", []) and "消息队列" in d.get("skills", []),
                  d.get("skills"))
            # 验收点：warnings 中有 OCR 相关提示，告知用户结果来自图片识别、需人工复核
            check("FR-RESUME-05 图片 OCR 提示已识别",
                  any("OCR" in w for w in d.get("warnings", [])), d.get("warnings"))

            # JPG 走独立分支：MIME 必须是 image/jpeg，不能被当作 PNG 发送
            # JPG 素材：验证独立分支
            jpg_path = Path(__file__).parent / "fixtures" / "resume_photo.jpg"
            # JPG 素材存在才跑
            if jpg_path.exists():
                # 上传 JPG（MIME 必须按 image/jpeg 发送，不能被当成 PNG）
                _, r = upload("张伟简历.jpg", jpg_path.read_bytes(), token)
                # 取解析结果
                d = r.get("data", {})
                # 验收点：JPG 同样能识别出姓名，证明格式分支与 MIME 一致
                check("FR-RESUME-05 JPG 图片 OCR 识别（MIME 与格式一致）",
                      r.get("code") == 0 and d.get("personName") == "张伟", d)

            # 扫描件 PDF 素材：整页是图片，需走 OCR 而非文本抽取
            scan_path = Path(__file__).parent / "fixtures" / "scan_resume.pdf"
            # 上传扫描件 PDF
            _, r = upload("扫描简历.pdf", scan_path.read_bytes(), token)
            # 取解析结果
            d = r.get("data", {})
            # 验收点：识别出姓名，且 warnings 标注该结果来自扫描件识别
            check("FR-RESUME-05 扫描件 PDF OCR 识别",
                  r.get("code") == 0 and d.get("personName") == "张伟"
                  and any("扫描件" in w for w in d.get("warnings", [])), d)
    # PNG 素材缺失分支
    else:
        # 记为失败并提示缺哪个文件
        check("FR-RESUME-05 OCR 测试素材存在", False, "fixtures/resume_photo.png 缺失")

    # ---------- FR-RESUME-05 OCR 识别入口（v2.8） ----------
    # OCR 入口只收图片与 PDF：TXT 直接拒绝，提示改用「从文件导入」
    _, r = upload("简历.txt", txt.encode("utf-8"), token, "?ocr=true")
    check("FR-RESUME-05 OCR 入口拒绝 Word/文本文件并提示替代入口",
          r.get("code") == 1 and "OCR" in r.get("message", "") and "从文件导入" in r.get("message", ""), r)
    # 普通导入返回文字来源说明：文字版 PDF 的 engine 应为 text-layer 且未调用 OCR
    _, r = upload("导入测试.pdf", pdf, token)
    meta = (r.get("data") or {}).get("ocr") or {}
    check("FR-RESUME-05 普通导入返回识别方式（PDF 文字层，未调用 OCR）",
          r.get("code") == 0 and meta.get("engine") == "text-layer"
          and meta.get("used") is False and meta.get("requested") is False, meta)
    # 普通导入 TXT：engine=txt
    _, r = upload("简历.txt", txt.encode("utf-8"), token)
    meta = (r.get("data") or {}).get("ocr") or {}
    check("FR-RESUME-05 普通导入 TXT 的识别方式为本地读取", r.get("code") == 0 and meta.get("engine") == "txt", meta)
    # OCR 入口上传同一份文字版 PDF：入口语义是「强制识别」，不再读取文字层
    _, r = upload("导入测试.pdf", pdf, token, "?ocr=true")
    msg = r.get("message", "") or ""
    # 规则模式下 OCR 不可用：后端明确拒绝并给出原因，属环境限制而非缺陷
    if r.get("code") == 1 and ("扫描件识别需要视觉模型" in msg or "扫描件识别已关闭" in msg):
        check("FR-RESUME-05 OCR 入口在 OCR 不可用时给出明确原因", "OCR" in msg, msg)
        print("SKIP FR-RESUME-05 OCR 入口真机识别用例：服务未以 AI 模式启动（" + msg[:40] + "）")
    # AI 模式：应强制走 OCR，返回模型名与识别页数
    else:
        meta = (r.get("data") or {}).get("ocr") or {}
        check("FR-RESUME-05 OCR 入口强制识别 PDF 并返回模型与页数",
              r.get("code") == 0 and meta.get("requested") is True and meta.get("used") is True
              and meta.get("engine") == "ocr" and int(meta.get("pages") or 0) >= 1 and meta.get("model"), meta)
    # OCR 能力状态接口：可用性、开关、模型、页数与原因；不含密钥
    _, r = call("GET", "/api/resumes/ocr/status", None, token)
    st = r.get("data") or {}
    check("FR-RESUME-05 OCR 状态接口返回可用性与原因（不含密钥）",
          r.get("code") == 0 and isinstance(st.get("available"), bool) and isinstance(st.get("enabled"), bool)
          and bool(st.get("message")) and "apiKey" not in st and "endpoint" not in st, st)
    # 未登录访问 OCR 状态接口同样被拦截
    status, r = call("GET", "/api/resumes/ocr/status", None)
    check("FR-RESUME-05 OCR 状态接口需登录", status == 401, (status, r))

    # PNG 头正确但内容非法（后接垃圾字节）
    _, r = upload("伪造.png", b"\x89ABC" + b"x" * 100, token)
    # 验收点：伪造的 PNG 被拒绝，说明后端做了文件头/内容校验而非只看扩展名
    check("FR-RESUME-05 伪造 PNG 文件头被拒绝", r.get("code") == 1, r)

    # 扩展名不在白名单（.exe）
    _, r = upload("简历.exe", b"MZ" + b"0" * 100, token)
    # 验收点：被拒绝且提示「格式」
    check("FR-RESUME-05 不支持的扩展名被拒绝",
          r.get("code") == 1 and "格式" in r.get("message", ""), r)

    # 扩展名是 .pdf 但内容不是 PDF
    _, r = upload("伪造.pdf", b"not a pdf" * 100, token)
    # 验收点：伪造文件头被拒绝
    check("FR-RESUME-04 伪造文件头被拒绝", r.get("code") == 1, r)

    # 不带令牌上传
    status, r = upload("未登录.txt", txt.encode("utf-8"))
    # 验收点：HTTP 401 拦截，上传接口同样要求登录
    check("FR-RESUME-04 未登录上传被拒绝", status == 401 and r.get("code") == 1, r)

    # 构造 5MB + 10 字节的文件，刚好越界
    _, r = upload("超大文件.txt", b"a" * (5 * 1024 * 1024 + 10), token)
    # 验收点：超限被拒绝且提示中包含「5MB」这个具体上限
    check("FR-RESUME-04 超过 5MB 拒绝", r.get("code") == 1 and "5MB" in r.get("message", ""), r)

    # ---------- FR-INTERVIEW-01 模拟面试题 ----------
    # 对成功任务生成面试题
    _, r = call("POST", "/api/analyses/" + retry_id + "/interview", {}, token)
    # 取题目列表
    qs = r.get("data", {}).get("questions", [])
    # 收集题目类别，用于校验类别覆盖度
    cats = {q["category"] for q in qs}
    # 验收点：至少 6 题，且覆盖项目经历/技术深挖/岗位匹配/反问环节四类
    check("FR-INTERVIEW-01 生成结构化面试题",
          r.get("code") == 0 and len(qs) >= 6
          and {"项目经历", "技术深挖", "岗位匹配", "反问环节"} <= cats, r)
    # 验收点：每题都有问题正文与回答提示（tip）
    check("FR-INTERVIEW-01 每题含问题与提示",
          bool(qs) and all(q.get("question") and q.get("tip") for q in qs), qs)
    # 对失败任务生成面试题
    _, r = call("POST", "/api/analyses/" + fail_id + "/interview", {}, token)
    # 验收点：失败任务没有分析结果，应被拒绝
    check("FR-INTERVIEW-01 失败任务不能生成", r.get("code") == 1, r)
    # 对他人任务 a1 生成面试题
    _, r = call("POST", "/api/analyses/a1/interview", {}, token)
    # 验收点：越权被拒绝
    check("FR-INTERVIEW-01 他人任务不可用", r.get("code") == 1 and "无权" in r.get("message", ""), r)

    # ---------- DR-001 并发发起分析（FOR UPDATE 串行化） ----------
    # 收集两个并发请求的结果
    concurrent = []

    # 线程体：发起一次规则分析
    def fire():
        concurrent.append(call("POST", "/api/analyses",
                               {"resumeId": resume_id, "jobId": job_id, "demo": {"mode": "rule"}}, token))

    # 起 2 个线程同时发起，制造并发竞争
    threads = [threading.Thread(target=fire) for _ in range(2)]
    # 同时启动，尽量让两个请求重叠
    for th in threads:
        th.start()
    # 等待两个线程都结束
    for th in threads:
        th.join()
    # 按业务码排序，便于直接比较 [0, 1]
    codes = sorted(item[1].get("code") for item in concurrent)
    # 验收点：一个成功一个被拒，证明后端用 FOR UPDATE 串行化了「进行中」判断
    check("DR-001 并发发起仅一个成功", codes == [0, 1], concurrent)
    # 取成功的那次请求
    winners = [item for item in concurrent if item[1].get("code") == 0]
    # 有成功请求才需要等它跑完，避免残留进行中任务影响后续统计
    if winners:
        # 等成功任务完成
        wait_done(winners[0][1]["data"]["id"], token)
    # 再查分析列表
    _, r = call("GET", "/api/analyses", token=token)
    # 统计该简历仍在 analyzing 的任务数
    running = sum(1 for x in r.get("data", [])
                  # resumeId 类型可能是字符串或数字，统一转字符串比较
                  if x.get("status") == "analyzing" and str(x.get("resumeId")) == str(resume_id))
    # 验收点：同一简历最多 1 条进行中任务
    check("DR-001 同一简历最多 1 条进行中", running <= 1, running)

    # ---------- 管理端 ----------
    # 用学生令牌访问管理端接口
    _, r = call("GET", "/api/admin/users", token=token)
    # 记录状态码与响应（保留变量便于排查，当前仅作记录）
    status_student_admin, _ = (r.get("code"), r)
    # 验收点：学生访问后台被拒绝
    check("AC-ADMIN-01 学生访问后台被拒绝(403 或业务拒绝)", r.get("code") == 1, r)

    # 管理员种子账号登录（密码 admin123）
    _, r = call("POST", "/api/auth/login", {"account": "admin", "password": "admin123"})
    # 验收点：登录成功且角色为 admin
    check("管理员登录", r.get("code") == 0 and r["data"]["role"] == "admin")
    # 管理员令牌
    admin = r["data"]["token"]
    # 管理员 id，用于验证「不能禁用自身」
    admin_id = r["data"]["id"]

    # 查用户列表
    _, r = call("GET", "/api/admin/users", token=admin)
    # 验收点：列表中能找到本次注册的测试账号
    check("FR-ADMIN-01 用户列表", r.get("code") == 0 and any(u["account"] == ACCOUNT for u in r["data"]), r)

    # 用管理员 id 调用禁用接口
    _, r = call("PATCH", "/api/admin/users/" + admin_id + "/status", token=admin)
    # 验收点：拒绝并提示「不能」，防止管理员把自己锁在门外
    check("BR-ADMIN-02 不能禁用自身", r.get("code") == 1 and "不能" in r.get("message", ""), r)

    # 禁用本次注册的学生账号
    _, r = call("PATCH", "/api/admin/users/" + new_uid + "/status", token=admin)
    # 验收点：状态变为 disabled
    check("禁用学生账号", r.get("code") == 0 and r["data"]["status"] == "disabled", r)
    # 被禁用账号尝试登录
    _, r = call("POST", "/api/auth/login", {"account": ACCOUNT, "password": "123456"})
    # 验收点：立即无法登录，提示含「禁用」
    check("禁用后立即无法登录", r.get("code") == 1 and "禁用" in r.get("message", ""), r)
    # 被禁用账号用旧令牌访问
    _, r = call("GET", "/api/resumes", token=token)
    # 验收点：旧令牌立即失效（禁用会清理该用户的凭证）
    check("禁用后旧 Token 立即失效", r.get("code") == 1, r)
    # 重新启用该账号
    _, r = call("PATCH", "/api/admin/users/" + new_uid + "/status", token=admin)
    # 验收点：状态回到 active，恢复可用
    check("重新启用账号", r.get("code") == 0 and r["data"]["status"] == "active", r)

    # 查管理端任务列表
    _, r = call("GET", "/api/admin/analyses", token=admin)
    # 验收点：只返回元信息，不含 suggestions/missing 全文（保护内容与带宽）
    check("FR-ADMIN-02 任务列表仅元信息（无建议全文）",
          r.get("code") == 0 and all("suggestions" not in x and "missing" not in x for x in r["data"]), r)

    # 查统计数据
    _, stats = call("GET", "/api/admin/stats", token=admin)
    # 取统计业务数据
    s = stats["data"]
    # 验收点：总数 = 成功 + 失败 + 分析中，三个分项必须自洽
    check("AC-STAT-01 统计一致性", s["analyses"] == s["success"] + s["failed"] + s["analyzing"], s)
    # 验收点：包含规则模式占比与近 7 天趋势（chart 正好 7 项）
    check("统计含规则占比与近7天趋势", "ruleShare" in s and len(s["chart"]) == 7, s)

    # ---------- FR-STAT-02 质量与反馈统计 ----------
    # 重新登录刚才被启用回来的学生账号，拿一个新令牌
    _, r = call("POST", "/api/auth/login", {"account": ACCOUNT, "password": "123456"})
    # 学生令牌（第二个），用于验证统计接口的权限边界
    student_token2 = r["data"]["token"]
    # 学生访问质量统计
    status, r = call("GET", "/api/admin/quality", token=student_token2)
    # 验收点：HTTP 403 且业务码 1，统计属管理端专属
    check("FR-STAT-02 学生无权访问质量统计",
          status == 403 and r.get("code") == 1, r)

    # 管理员访问质量统计
    _, q = call("GET", "/api/admin/quality", token=admin)
    # 取业务数据
    d = q.get("data", {})
    # 反馈统计块
    fb = d.get("feedback", {})
    # 验收点：反馈口径自洽——有用+无用=总数，未反馈=成功总数-总数，有用率为 0~100 的百分比
    check("FR-STAT-02 反馈口径自洽",
          q.get("code") == 0 and fb.get("total") == fb.get("useful", 0) + fb.get("useless", 0)
          and fb.get("none") == fb.get("successTotal", 0) - fb.get("total", 0)
          and 0 <= fb.get("usefulRate", -1) <= 100, fb)
    # 方式分布（AI / 规则）
    modes = d.get("modes", [])
    # 验收点：各方式任务数之和等于成功任务数，且两种方式都出现
    check("FR-STAT-02 方式分布与成功任务一致",
          sum(m.get("count", 0) for m in modes) == s["success"]
          and {m.get("mode") for m in modes} == {"ai", "rule"}, modes)
    # 验收点：缺失关键词聚合非空，每项都有关键词与大于 0 的次数
    check("FR-STAT-02 缺失关键词聚合有效",
          bool(d.get("topMissing")) and all(x.get("keyword") and x.get("count", 0) > 0
                                            for x in d["topMissing"]), d.get("topMissing"))
    # 查管理端任务列表
    _, tasks = call("GET", "/api/admin/analyses", token=admin)
    # 以任务 reason 中是否含「降级」为准，独立统计降级次数
    expected_fallback = sum(1 for x in tasks["data"] if "降级" in (x.get("reason") or ""))
    # 验收点：统计接口的降级次数与任务明细算出的次数一致（避免两套口径）
    check("FR-STAT-02 降级次数与任务原因一致",
          d.get("fallbackCount") == expected_fallback, (d.get("fallbackCount"), expected_fallback))
    # 系统信息块
    system = d.get("system", {})
    # 验收点：数据库版本以 5.5 开头、存储写「本机 MySQL」、aiEnabled 为布尔、启用时 aiUsable 也必须是布尔
    check("FR-STAT-02 系统信息来自真实配置",
          system.get("dbVersion", "").startswith("5.5") and system.get("storage") == "本机 MySQL"
          and isinstance(system.get("aiEnabled"), bool)
          and (not system.get("aiEnabled") or isinstance(system.get("aiUsable"), bool)), system)
    # 验收点：数据库中存在有效登录凭证（tokenActive ≥ 1），证明凭证已持久化而非仅存内存
    check("TOKEN-01 登录凭证已持久化到数据库",
          isinstance(system.get("tokenActive"), int) and system["tokenActive"] >= 1, system)

    # ---------- FR-ADMIN-03 AI 模型设置 ----------
    # 学生访问模型设置接口
    status, r = call("GET", "/api/admin/ai/settings", token=student_token2)
    # 验收点：403 拒绝，AI 设置属管理端权限
    check("FR-ADMIN-03 学生无权访问模型设置", status == 403 and r.get("code") == 1, r)

    # 管理员读取模型设置
    _, r = call("GET", "/api/admin/ai/settings", token=admin)
    # 取设置数据
    ds = r.get("data", {})
    # 验收点：能读到当前模型，且来源是 config（配置文件）或 db（数据库覆盖）
    check("FR-ADMIN-03 读取当前模型设置",
          r.get("code") == 0 and bool(ds.get("model")) and ds.get("source") in ("config", "db"), ds)

    # 保存一个临时自定义模型
    _, r = call("PUT", "/api/admin/ai/settings", {"model": "cn:e2e-temp-model"}, token=admin)
    # 验收点：保存成功、模型为刚提交的值、来源切换为 db
    check("FR-ADMIN-03 自定义模型可保存",
          r.get("code") == 0 and r["data"].get("model") == "cn:e2e-temp-model"
          and r["data"].get("source") == "db", r)
    # 再次读取设置
    _, r = call("GET", "/api/admin/ai/settings", token=admin)
    # 验收点：切换立即生效且已持久化（重新读取仍是新值）
    check("FR-ADMIN-03 切换后立即生效且持久化",
          r.get("code") == 0 and r["data"].get("model") == "cn:e2e-temp-model", r)

    # 提交含空格与感叹号的非法模型 ID
    _, r = call("PUT", "/api/admin/ai/settings", {"model": "bad model!"}, token=admin)
    # 验收点：非法模型 ID 被拒绝
    check("FR-ADMIN-03 非法模型 ID 被拒绝", r.get("code") == 1, r)

    # 提交空模型 ID，表示恢复默认
    _, r = call("PUT", "/api/admin/ai/settings", {"model": ""}, token=admin)
    # 验收点：来源回到 config，且模型等于默认模型
    check("FR-ADMIN-03 恢复默认模型",
          r.get("code") == 0 and r["data"].get("source") == "config"
          and r["data"].get("model") == r["data"].get("defaultModel"), r)

    # 查网关可用模型清单
    _, r = call("GET", "/api/admin/ai/models", token=admin)
    # 网关可用时才断言内容
    if r.get("code") == 0:
        # 取模型数组
        model_list = r.get("data", {}).get("models", [])
        # 验收点：清单超过 10 个且每项都有 id
        check("FR-ADMIN-03 模型清单来自网关",
              len(model_list) > 10 and all(m.get("id") for m in model_list), len(model_list))
    # 网关不可用分支
    else:
        # 打印 SKIP 并说明原因（属环境问题）
        print("SKIP FR-ADMIN-03 模型清单用例：AI 网关不可用（"
              # 拼接错误信息并截断，避免刷屏
              + (r.get("message") or "")[:40] + "）")

    # ---------- v2.0 学生端自定义 API ----------
    # 不带令牌访问自定义 API 列表
    status, r = call("GET", "/api/user-apis")
    # 验收点：401 拦截
    check("CUSTOM-API-01 未登录返回 401", status == 401 and r.get("code") == 1, r)

    # 学生访问自己的配置列表
    _, r = call("GET", "/api/user-apis", token=student)
    # 验收点：返回成功、数量上限 100、items 为数组
    check("CUSTOM-API-01 列表可用且返回上限",
          r.get("code") == 0 and r["data"]["limit"] == 100 and isinstance(r["data"]["items"], list), r)

    # 启动 Mock 目标服务；端口不可用时返回 None，后续调用类用例整体 SKIP
    mock = start_mock()
    # 构造一份完整的合法配置草稿：GET 回显接口，带 2 个请求头（1 个禁用）、2 个参数
    draft = {
        "name": "e2e-回声接口", "method": "GET", "url": MOCK_BASE + "/echo",
        "headers": [{"name": "Authorization", "value": "Bearer e2e-secret-token", "enabled": True},
                    {"name": "X-Disabled", "value": "1", "enabled": False}],
        "params": [{"name": "q", "type": "string", "value": "Java 后端", "enabled": True},
                   {"name": "page", "type": "number", "defaultValue": "2", "enabled": True}],
        "group": "端到端", "tags": ["冒烟", "回声"], "timeoutMs": 8000, "retries": 0, "enabled": True,
    }
    # 新建配置
    _, r = call("POST", "/api/user-apis", draft, student)
    # 取新建 id
    api_id = (r.get("data") or {}).get("id")
    # 记录本组创建的所有 id，末尾统一清理
    created_api_ids = [api_id] if api_id else []
    # 验收点：新建成功并返回 id
    check("CUSTOM-API-01 新建配置成功", r.get("code") == 0 and bool(api_id), r)
    # 验收点：分组、标签、请求头数量都按提交内容落库
    check("CUSTOM-API-01 分组、标签、请求头正确落库",
          (r.get("data") or {}).get("group") == "端到端"
          and (r.get("data") or {}).get("tags") == ["冒烟", "回声"]
          and len((r.get("data") or {}).get("headers") or []) == 2, r.get("data"))
    # 取保存后的请求头（顺序与提交一致）
    saved_headers = (r.get("data") or {}).get("headers") or []
    # 第一个头是 Authorization，属于敏感头
    auth_display = saved_headers[0].get("value") if saved_headers else ""
    # 验收点：回显值已掩码成 ****，不含原始密钥
    check("CUSTOM-API-01 敏感请求头回显为掩码",
          "****" in auth_display and "e2e-secret-token" not in auth_display, auth_display)
    # 验收点：敏感头标记 masked=true，普通头标记 false，前端据此决定是否可编辑
    check("CUSTOM-API-01 敏感头标记 masked、普通头不标记",
          saved_headers[0].get("masked") is True and saved_headers[1].get("masked") is False,
          saved_headers)

    # 用同名草稿再建一次
    _, r = call("POST", "/api/user-apis", draft, student)
    # 验收点：同一学生下配置名不允许重复
    check("CUSTOM-API-01 同一学生不允许重名", r.get("code") == 1 and "同名" in (r.get("message") or ""), r)

    # 逐条验证后端的入参校验：每项给一个非法载荷与期望的提示关键词
    for label, bad_payload, keyword in [
        ("非法请求方法", dict(draft, name="e2e-a", method="TRACE"), "请求方法"),
        ("非 http 地址", dict(draft, name="e2e-b", url="ftp://127.0.0.1/x"), "http"),
        ("系统托管请求头", dict(draft, name="e2e-c",
                          headers=[{"name": "Host", "value": "x"}]), "系统管理"),
        ("number 参数非数字", dict(draft, name="e2e-d",
                               params=[{"name": "n", "type": "number", "value": "abc"}]), "必须是数字"),
        ("JSON 请求体非法", dict(draft, name="e2e-e", method="POST", bodyType="json",
                             body="{bad json"), "合法 JSON"),
        ("标签超过 10 个", dict(draft, name="e2e-f", tags=["t%d" % i for i in range(11)]), "标签最多"),
    ]:
        # 提交非法载荷
        _, r = call("POST", "/api/user-apis", bad_payload, student)
        # 验收点：被拒绝且提示中包含期望关键词
        check("CUSTOM-API-01 校验拒绝：" + label,
              r.get("code") == 1 and keyword in (r.get("message") or ""), r)

    # 按关键字搜索（中文参数需 URL 编码）
    _, r = call("GET", "/api/user-apis?q=" + quote("回声"), token=student)
    # 取命中 id
    hit_ids = [it["id"] for it in r.get("data", {}).get("items", [])]
    # 验收点：关键字过滤能命中刚建的配置
    check("CUSTOM-API-01 关键字过滤", r.get("code") == 0 and str(api_id) in hit_ids, r.get("data"))
    # 按分组过滤
    _, r = call("GET", "/api/user-apis?group=" + quote("端到端"), token=student)
    # 取命中 id
    hit_ids = [it["id"] for it in r.get("data", {}).get("items", [])]
    # 验收点：分组过滤命中，且返回的分组清单里包含该分组
    check("CUSTOM-API-01 分组过滤与分组清单",
          r.get("code") == 0 and str(api_id) in hit_ids and "端到端" in r["data"]["groups"], r.get("data"))
    # 按标签过滤（后端用 FIND_IN_SET 处理逗号串）
    _, r = call("GET", "/api/user-apis?tag=" + quote("冒烟"), token=student)
    # 取命中 id
    hit_ids = [it["id"] for it in r.get("data", {}).get("items", [])]
    # 验收点：标签过滤命中，且返回的标签清单里包含「回声」
    check("CUSTOM-API-01 标签过滤（FIND_IN_SET）",
          r.get("code") == 0 and str(api_id) in hit_ids and "回声" in r["data"]["tags"], r.get("data"))

    # Mock 已启动时才跑真实调用类用例
    if mock:
        # 调用前先记录总数，用于验证「草稿测试不落库」
        _, before = call("GET", "/api/user-apis", token=student)
        # 测试未保存的草稿（只发请求，不存配置）
        _, r = call("POST", "/api/user-apis/test", draft, student)
        # 取调用结果
        d = r.get("data") or {}
        # 验收点：返回 ok、200 状态码与整数耗时
        check("CUSTOM-API-02 草稿测试返回状态码与耗时",
              r.get("code") == 0 and d.get("ok") and d.get("status") == 200
              and isinstance(d.get("durationMs"), int), d)
        # 验收点：中文查询参数按 UTF-8 编码拼接，回显体里能看到原文
        check("CUSTOM-API-02 查询参数按 UTF-8 编码拼接",
              "Java 后端" in (d.get("body") or ""), (d.get("body") or "")[:120])
        # 调用后再取总数
        _, after = call("GET", "/api/user-apis", token=student)
        # 验收点：总数不变，证明草稿测试没有写入数据库
        check("CUSTOM-API-02 草稿测试不落库",
              before.get("data", {}).get("total") == after.get("data", {}).get("total"),
              (before.get("data", {}).get("total"), after.get("data", {}).get("total")))

        # 调用已保存的配置
        _, r = call("POST", "/api/user-apis/%s/invoke" % api_id, {}, student)
        # 取调用结果
        d = r.get("data") or {}
        # 验收点：调用成功、200、且只尝试 1 次（retries=0）
        check("CUSTOM-API-02 调用已保存配置成功",
              r.get("code") == 0 and d.get("ok") and d.get("status") == 200 and d.get("attempts") == 1, d)
        # 验收点：参数默认值参与拼接（page 的 defaultValue=2 生效）
        check("CUSTOM-API-02 默认值参与拼接",
              '"page": "2"' in (d.get("body") or ""), (d.get("body") or "")[:160])
        # 取回显的请求头里的 Authorization
        auth_header = (d.get("requestHeaders") or {}).get("Authorization") or ""
        # 验收点：回显给前端的请求头必须是掩码形式
        check("CUSTOM-API-02 敏感请求头回显已掩码",
              "****" in auth_header and "e2e-secret-token" not in auth_header, auth_header)
        # 但实际发出的请求带的是解密后的原值（回显体里能看到明文）
        check("CUSTOM-API-02 调用时解密并真实发送敏感头",
              "Bearer e2e-secret-token" in (d.get("body") or ""), (d.get("body") or "")[:160])

        # 掩码沿用：只提交 keep=true，服务端解密原密文后重新加密，值不丢失
        # 掩码沿用：仅提交 keep=true，服务端解密原密文后重新加密，值不丢失
        # 更新配置：Authorization 的 value 留空并置 keep=true
        _, kept = call("PUT", "/api/user-apis/%s" % api_id,
                       dict(draft, headers=[{"name": "Authorization", "value": "", "keep": True,
                                             "enabled": True}]), student)
        # 取更新后的请求头
        kept_headers = (kept.get("data") or {}).get("headers") or []
        # 验收点：仍标记 masked 且 hasValue=true（说明密文被保留而非被清空）
        check("CUSTOM-API-01 掩码留空沿用原值（keep）",
              kept.get("code") == 0 and bool(kept_headers)
              and kept_headers[0].get("masked") is True
              and kept_headers[0].get("hasValue") is True, kept.get("data"))
        # 再次调用该配置
        _, r2 = call("POST", "/api/user-apis/%s/invoke" % api_id, {}, student)
        # 验收点：沿用的敏感头在真实请求里仍然生效
        check("CUSTOM-API-02 沿用后调用仍带原敏感头",
              "Bearer e2e-secret-token" in ((r2.get("data") or {}).get("body") or ""), r2.get("data"))

        # 调用结果的四种典型情形：404 不重试、500 重试后成功、超时中断、大响应截断
        cases = [
            ("404 不重试", {"name": "e2e-404", "url": MOCK_BASE + "/nope", "retries": 2},
             lambda x: x.get("status") == 404 and x.get("attempts") == 1 and not x.get("ok")),
            ("500 重试后成功", {"name": "e2e-500", "url": MOCK_BASE + "/flaky", "retries": 2},
             lambda x: x.get("ok") and x.get("attempts") == 3),
            ("超时按配置中断", {"name": "e2e-慢", "url": MOCK_BASE + "/slow", "timeoutMs": 1000},
             lambda x: x.get("status") == 0 and "超时" in (x.get("message") or "")),
            ("大响应截断至 64KB", {"name": "e2e-大", "url": MOCK_BASE + "/big"},
             lambda x: x.get("ok") and x.get("bodyTruncated") is True),
        ]
        # 逐条建配置并调用，用 judge 函数判断返回是否符合预期
        for label, cfg, judge in cases:
            # 在草稿基础上覆盖 name/url/retries 等字段
            _, c = call("POST", "/api/user-apis", dict(draft, tags=[], **cfg), student)
            # 取新建配置 id
            cid = (c.get("data") or {}).get("id")
            # 建成功则记入待清理列表
            if cid:
                created_api_ids.append(cid)
            # 调用该配置
            _, r = call("POST", "/api/user-apis/%s/invoke" % cid, {}, student)
            # 验收点：接口返回成功且 judge 判定通过
            check("CUSTOM-API-02 " + label, r.get("code") == 0 and judge(r.get("data") or {}), r)
    # Mock 未启动分支
    else:
        # 打印 SKIP 说明原因
        print("SKIP CUSTOM-API-02 调用类用例（目标 Mock 未启动）")

    # 更新配置：改名、改分组、停用
    _, r = call("PUT", "/api/user-apis/%s" % api_id,
                dict(draft, name="e2e-回声接口改", group="端到端改", enabled=False), student)
    # 验收点：名称/分组/enabled 三处修改都生效
    check("CUSTOM-API-01 更新配置生效",
          r.get("code") == 0 and r["data"]["name"] == "e2e-回声接口改"
          and r["data"]["group"] == "端到端改" and r["data"]["enabled"] is False, r)

    # 调用已停用的配置
    _, r = call("POST", "/api/user-apis/%s/invoke" % api_id, {}, student)
    # 验收点：被拒绝且提示「停用」，停用即不可调用
    check("CUSTOM-API-02 停用配置调用被拒绝",
          r.get("code") == 1 and "停用" in (r.get("message") or ""), r)

    # 复制配置
    _, r = call("POST", "/api/user-apis/%s/duplicate" % api_id, None, student)
    # 取副本 id
    dup_id = (r.get("data") or {}).get("id")
    # 副本也计入待清理列表
    if dup_id:
        created_api_ids.append(dup_id)
    # 验收点：副本名称自动追加「副本」后缀
    check("CUSTOM-API-01 复制配置自动命名",
          r.get("code") == 0 and (r.get("data") or {}).get("name", "").endswith("副本"), r)

    # 用另一个学生账号读取该配置
    _, r = call("GET", "/api/user-apis/%s" % api_id, token=student_token2)
    # 验收点：无权读取
    check("CUSTOM-API-03 他人配置不可读取",
          r.get("code") == 1 and "无权" in (r.get("message") or ""), r)
    # 尝试修改他人配置
    _, r = call("PUT", "/api/user-apis/%s" % api_id, {"name": "hack", "url": MOCK_BASE}, student_token2)
    # 验收点：无权修改
    check("CUSTOM-API-03 他人配置不可修改", r.get("code") == 1 and "无权" in (r.get("message") or ""), r)
    # 尝试删除他人配置
    _, r = call("DELETE", "/api/user-apis/%s" % api_id, None, student_token2)
    # 验收点：无权删除
    check("CUSTOM-API-03 他人配置不可删除", r.get("code") == 1 and "无权" in (r.get("message") or ""), r)
    # 查另一个学生自己的列表
    _, r = call("GET", "/api/user-apis", token=student_token2)
    # 验收点：列表按账号隔离，看不到他人的配置
    check("CUSTOM-API-03 列表按账号隔离", r.get("code") == 0 and r["data"]["total"] == 0, r.get("data"))

    # 统计删除失败的数量
    left = 0
    # 逐个删除本组创建的配置，做数据清理
    for cid in created_api_ids:
        # 删除接口
        _, r = call("DELETE", "/api/user-apis/%s" % cid, None, student)
        # 删除失败会计数，末条断言据此判断清理是否彻底
        if r.get("code") != 0:
            left += 1
    # 再查列表
    _, r = call("GET", "/api/user-apis", token=student)
    # 剩余 id 列表
    remain = [it["id"] for it in r.get("data", {}).get("items", [])]
    # 验收点：全部删除成功且列表中不再包含本组创建的任何一个 id
    check("CUSTOM-API-01 删除后列表同步清理",
          left == 0 and not (set(created_api_ids) & set(remain)), (left, remain))
    # Mock 已启动才需要关闭
    if mock:
        # 关闭 Mock 服务，释放 8099 端口
        mock.shutdown()

    # ---------- 修改密码（扩展） ----------
    # 为改密用例单独注册一个账号，避免影响前面用例的令牌
    pwd_account = "pwd" + str(int(time.time()))[-8:]
    # 注册（忽略返回值，下面用登录来确认可用）
    call("POST", "/api/auth/register", {"account": pwd_account, "password": "origin123", "name": "改密测试"})
    # 用初始密码登录
    _, r = call("POST", "/api/auth/login", {"account": pwd_account, "password": "origin123"})
    # 取改密前的令牌
    pwd_token = r["data"]["token"]
    # 原密码错误时改密
    _, r = call("POST", "/api/auth/password",
                # 新密码长度合法，只把原密码写错
                {"oldPassword": "wrong-pass", "newPassword": "changed123"}, token=pwd_token)
    # 验收点：被拒绝且提示定位到「原密码」
    check("FR-USER-03 原密码错误时拒绝改密", r.get("code") == 1 and "原密码" in r.get("message", ""), r)
    # 新密码只有 3 位
    _, r = call("POST", "/api/auth/password",
                # 原密码正确，新密码过短
                {"oldPassword": "origin123", "newPassword": "123"}, token=pwd_token)
    # 验收点：长度校验拦截
    check("FR-USER-03 新密码过短被拒绝", r.get("code") == 1, r)
    # 正常改密
    _, r = call("POST", "/api/auth/password",
                # 原密码正确、新密码 10 位
                {"oldPassword": "origin123", "newPassword": "changed123"}, token=pwd_token)
    # 验收点：改密成功并返回新令牌（旧令牌应失效）
    check("FR-USER-03 修改密码成功并返回新 token",
          r.get("code") == 0 and bool(r["data"].get("token")), r)
    # 取改密后返回的新令牌
    new_pwd_token = r.get("data", {}).get("token")
    # 用旧令牌访问当前用户信息
    status, _ = call("GET", "/api/auth/me", token=pwd_token)
    # 验收点：HTTP 401，改密后旧凭证立即失效
    check("FR-USER-03 改密后旧凭证失效", status == 401)
    # 用新令牌访问
    _, r = call("GET", "/api/auth/me", token=new_pwd_token)
    # 验收点：新凭证可用
    check("FR-USER-03 新凭证可用", r.get("code") == 0, r)
    # 用旧密码登录
    _, r = call("POST", "/api/auth/login", {"account": pwd_account, "password": "origin123"})
    # 验收点：旧密码已不可用
    check("FR-USER-03 旧密码无法再登录", r.get("code") == 1, r)
    # 用新密码登录
    _, r = call("POST", "/api/auth/login", {"account": pwd_account, "password": "changed123"})
    # 验收点：新密码可登录，改密闭环成立
    check("FR-USER-03 新密码可登录", r.get("code") == 0, r)

    # 汇总：通过数/总数
    print("\n==== %d/%d 通过 ====" % (sum(1 for _, ok in results if ok), len(results)))
    # 收集未通过的用例名，便于一次定位所有问题
    failed = [n for n, ok in results if not ok]
    if failed:
        # 一次性打印全部失败用例，避免逐条翻日志
        print("未通过：" + "; ".join(failed))
    # 有失败返回 1，全通过返回 0，便于 CI 判断结果
    return 0 if not failed else 1


if __name__ == "__main__":
    raise SystemExit(main())
