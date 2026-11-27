# -*- coding: utf-8 -*-
"""真实 AI 供应商端到端验证（使用环境变量中的密钥，不写入仓库）。

环境变量：
    AI_API_KEY   必填，供应商密钥
    AI_ENDPOINT  可选，默认 http://ai-gateway.example.com/v1
    AI_MODEL     可选，默认 cn:deepseek-v4.1-flash

用法：
    python ai_real_test.py [--skip-build]

流程：打包 jar → 启动 8081 应用（profile=ai）→ 注册测试账号 → 创建简历/岗位 →
发起分析 → 轮询结果 → 校验成功、mode=ai、分数/建议有效 → 关闭进程。
"""
import json                # 序列化请求体、解析响应体
import os                  # 读取环境变量与拼接路径
import shutil              # 用 which 定位 mvn / java 可执行文件
import subprocess          # 执行 mvn 打包、启动与终止 jar 进程
import sys                 # 读取命令行参数（--skip-build）
import time                # 计时、轮询间隔、生成唯一账号
import urllib.error        # 捕获 HTTPError 以读取非 2xx 的响应体
import urllib.request      # 发送 HTTP 请求（标准库，免依赖）

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))  # 项目 server 目录（脚本在 server/scripts 下）
BASE = "http://127.0.0.1:8081"                                       # 测试专用端口，避开 8080 上的手动调试实例
ACCOUNT = "real" + str(int(time.time()))[-8:]                        # 用时间戳后 8 位拼账号，避免重复注册冲突
LOG_FILE = os.path.join(ROOT, "target", "ai_real_server.log")        # 应用日志落盘位置，启动失败时用于排障
results = []                                                         # 收集 (用例名, 是否通过)，最后统一汇总


def http(method, url, body=None, token=None, timeout=30):
    # 发送一次 HTTP 请求，始终返回 (状态码, 解析后的字典)，不抛业务异常。
    data = json.dumps(body).encode("utf-8") if body is not None else None  # 有请求体才序列化，GET 时为 None
    req = urllib.request.Request(url, data=data, method=method)            # 构造请求对象并指定方法
    req.add_header("Content-Type", "application/json")                     # 统一按 JSON 提交
    if token:                                                              # 需要鉴权时带上 X-Token
        req.add_header("X-Token", token)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as res:          # 正常 2xx 分支
            return res.status, json.loads(res.read().decode("utf-8"))      # 返回码 + 解析后的 JSON
    except urllib.error.HTTPError as e:                                    # 4xx/5xx 会抛 HTTPError
        try:
            return e.code, json.loads(e.read().decode("utf-8"))            # 尽量解析错误响应体，保留业务提示
        except Exception:
            return e.code, {}                                              # 体不是 JSON 时给空字典兜底


def check(name, cond, detail=""):
    # 记录并打印一条断言结果；失败时附带详情，便于定位。
    results.append((name, bool(cond)))                                     # 统一转 bool，避免 None/'' 干扰统计
    print(("PASS " if cond else "FAIL ") + name + ((" | " + str(detail)) if detail and not cond else ""))  # 仅失败时打印详情


def wait_http(url, timeout=120):
    # 轮询等待服务可访问，返回是否在超时前拿到 200。
    start = time.time()                                                    # 记录起始时刻，用于计算已等待时长
    while time.time() - start < timeout:                                   # 超时前持续重试
        try:
            with urllib.request.urlopen(url, timeout=3) as res:            # 单次探测超时 3 秒，避免长时间挂住
                if res.status == 200:                                      # 首页可访问即认为 Spring Boot 已就绪
                    return True
        except Exception:                                                  # 启动中连接被拒属正常，吞掉异常继续等
            time.sleep(1)
    return False                                                           # 超时仍未就绪


def wait_task(task_id, token, timeout=90):
    # 轮询分析任务直到终态（success/failed），返回任务详情；超时返回空字典。
    for _ in range(timeout * 2):                                           # 循环次数 = 秒数 × 2，即每 0.5 秒一次
        _, r = http("GET", BASE + "/api/analyses/" + task_id, token=token)  # 查询任务详情（忽略状态码，靠 body 判断）
        task = r.get("data", {})                                           # 业务数据在 data 字段下
        if task.get("status") in ("success", "failed"):                    # 到达终态即可返回
            return task
        time.sleep(0.5)
    return {}                                                              # 超时未达终态，调用方按失败处理


def main():
    # 主流程：准备环境 → 启动应用 → 造数据 → 跑分析 → 断言 → 清理进程。
    api_key = os.environ.get("AI_API_KEY", "").strip()                     # 密钥只从环境变量取，不落仓库
    endpoint = os.environ.get("AI_ENDPOINT", "http://ai-gateway.example.com/v1").strip()  # 接口地址，可被环境变量覆盖
    model = os.environ.get("AI_MODEL", "cn:deepseek-v4.1-flash").strip()    # 模型标识，可被环境变量覆盖
    if not api_key:                                                        # 没有密钥就无法跑真实调用
        print("缺少环境变量 AI_API_KEY，已中止（不会读取仓库内密钥）")
        return 2                                                           # 2 表示环境不满足，区别于断言失败

    skip_build = "--skip-build" in sys.argv                                # 调试时跳过打包可省时间
    jar = os.path.join(ROOT, "target", "ai-resume-server-1.0.0.jar")       # 打包产物路径，与 pom 版本对应
    if not skip_build or not os.path.exists(jar):                          # 未指定跳过、或 jar 不存在时都必须打包
        print("==> mvn package -DskipTests")
        mvn = shutil.which("mvn") or shutil.which("mvn.cmd")               # 兼容 Linux/macOS 的 mvn 与 Windows 的 mvn.cmd
        if not mvn:
            print("未找到 mvn")
            return 2
        subprocess.run([mvn, "-q", "-DskipTests", "package"], cwd=ROOT, check=True)  # check=True：打包失败直接抛错退出
    java = shutil.which("java")                                            # 启动用 java 命令
    if not java:
        print("未找到 java")
        return 2

    print(f"==> endpoint={endpoint} model={model}")
    env = dict(os.environ)                                                 # 复制当前环境，避免污染父进程
    env["AI_API_KEY"] = api_key                                            # 显式注入密钥，供 Spring 读取
    log = open(LOG_FILE, "w", encoding="utf-8")                            # 打开日志文件，覆盖写入
    app = subprocess.Popen(                                                # 后台启动应用，不阻塞主流程
        [java, "-jar", jar, "--server.port=8081", "--spring.profiles.active=ai",
         "--ai.endpoint=" + endpoint, "--ai.model=" + model],              # 端口/profile/接口/模型全部由参数注入
        cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT)           # 标准错误并入标准输出，日志集中一处
    try:
        if not wait_http(BASE + "/", 120):                                 # 最多等 120 秒，覆盖首次启动建表与解析耗时
            print("应用启动失败，日志见 " + LOG_FILE)
            return 2

        _, r = http("POST", BASE + "/api/auth/register",
                    {"account": ACCOUNT, "password": "123456", "name": "真实AI测试"})  # 注册一次性测试账号
        if r.get("code") != 0:                                             # code=0 表示业务成功
            print("注册失败：" + str(r))
            return 2
        _, r = http("POST", BASE + "/api/auth/login", {"account": ACCOUNT, "password": "123456"})  # 登录换令牌
        token = r["data"]["token"]                                         # 后续请求靠 X-Token 鉴权

        resume = {                                                         # 构造一份最小可用简历
            "name": "真实 AI 联调简历", "personName": "测试", "target": "Java 后端开发实习生",
            "phone": "", "email": "",                                      # 联系方式留空：验证可空字段不影响分析
            "summary": "软件工程本科，熟悉 Java 与 Spring Boot，参与订单系统开发。",  # 个人简介，AI 会据此评估匹配度
            "education": [{"school": "江南大学", "major": "软件工程", "degree": "本科",
                           "period": "2023-2027", "gpa": ""}],             # 教育经历至少一条，保证完整度达标
            "projects": [{"title": "订单系统", "role": "后端", "period": "2025",
                          "desc": "使用 Spring Boot 与 MySQL 实现订单模块，接口平均响应 300ms。"}],  # 项目描述含量化结果
            "skills": ["Java", "Spring Boot", "MySQL"]                     # 技能列表，与下方 JD 关键词部分重叠
        }
        _, r = http("POST", BASE + "/api/resumes", resume, token)          # 创建简历
        check("准备简历", r.get("code") == 0, r)                            # 断言创建成功
        resume_id = r["data"]["id"]                                        # 取新建简历 id，供发起分析使用
        _, r = http("POST", BASE + "/api/jobs",
                    {"title": "Java 后端开发实习生", "company": "真实 AI 公司",
                     "jd": "负责后端开发，要求熟悉 Java、Spring Boot、MySQL、Redis 与消息队列。",  # JD 覆盖简历缺失项
                     "keywords": ["Java", "Spring Boot", "MySQL", "Redis", "消息队列"]}, token)  # 人工关键词，优先级高于自动抽取
        job_id = r["data"]["id"]                                           # 取岗位 id

        start = time.time()                                                # 记录发起分析的时刻，用于统计轮询总耗时
        _, r = http("POST", BASE + "/api/analyses", {"resumeId": resume_id, "jobId": job_id}, token)  # 异步发起分析
        task_id = r.get("data", {}).get("id")                              # 返回的任务 id
        check("创建分析任务", r.get("code") == 0 and bool(task_id), r)      # 断言任务创建成功
        task = wait_task(task_id, token) if task_id else {}                # 有 id 才轮询，否则用空字典走失败分支
        elapsed = round(time.time() - start, 1)                            # 轮询总耗时（秒，保留 1 位小数）

        check("真实 AI 任务成功", task.get("status") == "success" and task.get("mode") == "ai", task)  # 必须真的走 AI 而非降级
        score = task.get("score")
        check("返回有效匹配度", isinstance(score, int) and 0 <= score <= 100, score)  # 分数必须是 0-100 的整数
        suggestions = task.get("suggestions") or []                        # 建议列表，可能为空用 or 兜底
        check("返回结构化建议",
              len(suggestions) >= 2 and all(s.get("module") and s.get("text") for s in suggestions),  # 至少 2 条且字段齐全
              suggestions)
        check("分析耗时在阈值内", elapsed < 30, elapsed)                    # 超过 30 秒视为不满足验收指标
        check("未走降级路径", not task.get("reason"), task.get("reason"))    # reason 非空说明发生了降级/失败

        print(f"\n结果：score={score}，missing={task.get('missing')}，"
              f"suggestions={len(suggestions)} 条，耗时={task.get('duration')}s（轮询 {elapsed}s）")  # 打印关键指标
        if suggestions:
            print("首条建议：" + suggestions[0].get("text", "")[:120])      # 截断展示，避免刷屏

        print("\n==== %d/%d 通过 ====" % (sum(1 for _, ok in results if ok), len(results)))  # 汇总通过数
        failed = [n for n, ok in results if not ok]                        # 未通过用例名列表
        if failed:
            print("未通过：" + "; ".join(failed))
        return 0 if not failed else 1                                      # 有失败返回 1，全通过返回 0
    finally:
        if app.poll() is None:                                             # 进程仍在运行才需要收尾
            app.terminate()                                                # 先发 SIGTERM/Terminate，走优雅关闭
            try:
                app.wait(timeout=8)                                        # 最多等 8 秒
            except Exception:
                app.kill()                                                 # 超时未退出则强杀，防止残留占用 8081
        log.close()                                                        # 关闭日志文件句柄
        print("日志：" + LOG_FILE)                                          # 提示日志位置，便于排查失败原因


if __name__ == "__main__":
    raise SystemExit(main())                                               # 用返回值作为进程退出码
