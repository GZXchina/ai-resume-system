# -*- coding: utf-8 -*-
"""AI 模式联调测试（真实 HTTP 调用链 + 本地 Mock OpenAI 服务）。

验证内容：
1. AI 正常返回 → 任务成功、mode=ai、分数/建议来自模型；
2. 模型返回非 JSON → 任务失败（BR-ANALYSIS-05）；
3. 模型超时 → 任务失败（BR-ANALYSIS-03）；
4. 模型 HTTP 500 → 任务失败；
5. AI 服务不可达 → 自动降级规则模式，任务仍成功且标注原因（BR-ANALYSIS-04）。

运行前提：本机可执行 mvn / java；数据库 ai_resume 已初始化。
用法：python ai_e2e_test.py [--skip-build]
说明：会在 8081（应用）与 8099（Mock AI）启动临时进程，结束后自动关闭。
"""
import json                # 序列化请求体、解析响应体
import os                  # 环境变量与路径拼接
import shutil              # 用 which 定位 mvn / java
import subprocess          # 启动/终止 Mock 与应用进程
import sys                 # 读取命令行参数、获取当前解释器路径
import time                # 计时与轮询间隔
import urllib.error        # 捕获 HTTPError 读取错误响应体
import urllib.request      # 标准库 HTTP 客户端

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))  # server 目录（脚本位于 server/scripts）
BASE = "http://127.0.0.1:8081"                                       # 被测应用地址
MOCK = "http://127.0.0.1:8099"                                       # 本地 Mock AI 服务地址
ACCOUNT = "ai" + str(int(time.time()))[-8:]                          # 时间戳后 8 位拼账号，避免重复注册
LOG_FILE = os.path.join(ROOT, "target", "ai_e2e_server.log")         # 应用日志路径，失败时用于排障
results = []                                                         # 收集 (用例名, 是否通过)


def http(method, url, body=None, token=None, timeout=15):
    # 发一次 HTTP 请求，返回 (状态码, 字典)；非 2xx 也返回而不抛异常。
    data = json.dumps(body).encode("utf-8") if body is not None else None  # GET 无体则为 None
    req = urllib.request.Request(url, data=data, method=method)            # 构造请求
    req.add_header("Content-Type", "application/json")                     # 统一 JSON 提交
    if token:                                                              # 需要鉴权时带 X-Token
        req.add_header("X-Token", token)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as res:          # 2xx 分支
            return res.status, json.loads(res.read().decode("utf-8"))
    except urllib.error.HTTPError as e:                                    # 4xx/5xx 分支
        try:
            return e.code, json.loads(e.read().decode("utf-8"))            # 尽量保留业务错误体
        except Exception:
            return e.code, {}                                              # 非 JSON 体给空字典


def check(name, cond, detail=""):
    # 记录并打印断言结果，失败时附详情。
    results.append((name, bool(cond)))                                     # 统一转 bool 便于统计
    print(("PASS " if cond else "FAIL ") + name + ((" | " + str(detail)) if detail and not cond else ""))


def wait_http(url, timeout=90):
    # 轮询等待服务可访问，返回是否在超时前拿到 200。
    start = time.time()                                                    # 起始时刻
    while time.time() - start < timeout:                                   # 未超时则继续尝试
        try:
            with urllib.request.urlopen(url, timeout=3) as res:            # 单次探测 3 秒超时
                if res.status == 200:                                      # 拿到 200 即视为就绪
                    return True
        except Exception:                                                  # 启动中连接拒绝属正常
            time.sleep(1)
    return False                                                           # 超时未就绪


def mock_mode(mode):
    # 切换 Mock AI 服务的行为模式，返回是否切换成功。
    try:
        with urllib.request.urlopen(MOCK + "/control?mode=" + mode, timeout=5) as res:  # 调控制接口
            return res.status == 200
    except Exception:                                                      # Mock 未启动或已退出
        return False


def wait_task(task_id, token, timeout=25):
    # 轮询分析任务直到终态，返回任务详情；超时返回空字典。
    for _ in range(timeout * 2):                                           # 每 0.5 秒一次，共 timeout 秒
        _, r = http("GET", BASE + "/api/analyses/" + task_id, token=token)  # 查任务详情
        task = r.get("data", {})                                           # 业务数据在 data 下
        if task.get("status") in ("success", "failed"):                    # 终态直接返回
            return task
        time.sleep(0.5)
    return {}                                                              # 超时未终态


def create_analysis(resume_id, job_id, token):
    # 发起一次分析并等待结果，返回 (任务 id, 任务详情)。
    _, r = http("POST", BASE + "/api/analyses", {"resumeId": resume_id, "jobId": job_id}, token)  # 异步发起
    task_id = r.get("data", {}).get("id")                                  # 取任务 id
    return task_id, wait_task(task_id, token) if task_id else {}           # 有 id 才轮询，否则返回空详情


def main():
    # 主流程：构建 → 启 Mock → 启应用 → 造数据 → 五种场景断言 → 收尾。
    skip_build = "--skip-build" in sys.argv                                # 调试时可跳过打包

    jar = os.path.join(ROOT, "target", "ai-resume-server-1.0.0.jar")       # 打包产物路径
    if not skip_build or not os.path.exists(jar):                          # 需要打包或产物缺失时构建
        print("==> mvn package -DskipTests")
        mvn = shutil.which("mvn") or shutil.which("mvn.cmd")               # 兼容 Windows 的 mvn.cmd
        if not mvn:
            print("未找到 mvn，无法构建")
            return 2
        subprocess.run([mvn, "-q", "-DskipTests", "package"], cwd=ROOT, check=True)  # 构建失败直接抛错
    if not os.path.exists(jar):                                            # 二次确认产物存在
        print("未找到 jar：" + jar)
        return 2
    java = shutil.which("java")                                            # 定位 java
    if not java:
        print("未找到 java")
        return 2

    mock = subprocess.Popen(                                               # 用当前解释器启动 Mock AI 服务
        [sys.executable, os.path.join(ROOT, "scripts", "mock_ai_server.py"), "8099"],
        stdout=subprocess.DEVNULL, stderr=subprocess.STDOUT)               # 丢弃输出，避免干扰测试日志
    if not wait_http(MOCK + "/health", 15):                                # 等 Mock 就绪，最多 15 秒
        mock.terminate()                                                   # 起不来就直接收掉
        print("Mock AI 服务启动失败")
        return 2

    log = open(LOG_FILE, "w", encoding="utf-8")                            # 应用日志文件
    app = subprocess.Popen(                                                # 启动被测应用
        [java, "-jar", jar, "--server.port=8081",
         "--ai.enabled=true", "--ai.endpoint=" + MOCK + "/v1",             # 指向本地 Mock 的 OpenAI 兼容路径
         "--ai.api-key=mock-key", "--ai.model=mock-model", "--ai.timeout-seconds=2"],  # 超时压到 2 秒便于验证超时分支
        cwd=ROOT, stdout=log, stderr=subprocess.STDOUT)
    try:
        if not wait_http(BASE + "/", 120):                                 # 等应用启动，首次启动含建表
            print("应用启动失败，日志见 " + LOG_FILE)
            return 2

        _, r = http("POST", BASE + "/api/auth/register",
                    {"account": ACCOUNT, "password": "123456", "name": "AI联调测试"})  # 注册一次性账号
        if r.get("code") != 0:
            print("注册失败：" + str(r))
            return 2
        _, r = http("POST", BASE + "/api/auth/login", {"account": ACCOUNT, "password": "123456"})  # 登录换令牌
        token = r["data"]["token"]                                         # 后续请求鉴权用

        resume = {                                                         # 最小可用简历
            "name": "AI 联调简历", "personName": "测试", "target": "Java 后端开发实习生",
            "phone": "", "email": "", "summary": "软件工程本科，熟悉 Java 与 Spring Boot。",
            "education": [{"school": "江南大学", "major": "软件工程", "degree": "本科",
                           "period": "2023-2027", "gpa": ""}],             # 教育经历至少一条
            "projects": [{"title": "订单系统", "role": "后端", "period": "2025",
                          "desc": "使用 Spring Boot 与 MySQL 实现订单模块。"}],  # 项目经历至少一条
            "skills": ["Java", "Spring Boot", "MySQL"]                     # 技能清单
        }
        _, r = http("POST", BASE + "/api/resumes", resume, token)          # 创建简历
        check("准备简历", r.get("code") == 0, r)                            # 断言创建成功
        resume_id = r["data"]["id"]                                        # 简历 id
        _, r = http("POST", BASE + "/api/jobs",
                    {"title": "Java 后端开发实习生", "company": "Mock 公司",
                     "jd": "负责后端开发，要求熟悉 Java、Spring Boot、MySQL 与 Kafka。",  # JD 含 Kafka 以便断言缺失关键词
                     "keywords": ["Java", "Spring Boot", "MySQL", "Kafka"]}, token)
        job_id = r["data"]["id"]                                           # 岗位 id

        # 1) AI 正常
        mock_mode("ok")                                                    # 切到正常返回模式
        _, t = create_analysis(resume_id, job_id, token)                   # 发起分析
        check("AI-01 正常返回任务成功", t.get("status") == "success" and t.get("mode") == "ai", t)  # 必须是 AI 模式
        check("AI-02 采用模型分数与关键词",
              t.get("score") == 88 and "Kafka" in (t.get("missing") or [])   # 分数与缺失关键词应来自 Mock 的固定返回
              and len(t.get("suggestions") or []) >= 2, t)                 # 建议至少 2 条

        # 2) 返回非 JSON
        mock_mode("bad")                                                   # 切到非 JSON 模式
        _, t = create_analysis(resume_id, job_id, token)
        check("AI-03 格式异常判失败", t.get("status") == "failed" and "格式" in (t.get("reason") or ""), t)  # 失败原因应提示格式问题

        # 3) 超时
        mock_mode("slow")                                                  # 切到延迟 5 秒模式
        start = time.time()                                                # 记录开始时间
        _, t = create_analysis(resume_id, job_id, token)
        check("AI-04 超时判失败", t.get("status") == "failed" and "超时" in (t.get("reason") or ""), t)  # 应报超时
        check("AI-05 超时按 2 秒阈值生效", time.time() - start < 15, round(time.time() - start, 1))  # 远小于 Mock 的 5 秒延迟×多轮

        # 4) HTTP 500
        mock_mode("http500")                                               # 切到 500 模式
        _, t = create_analysis(resume_id, job_id, token)
        check("AI-06 接口 500 判失败", t.get("status") == "failed" and "HTTP 500" in (t.get("reason") or ""), t)  # 原因含状态码

        # 5) 服务不可达 → 规则降级
        mock.terminate()                                                   # 直接杀掉 Mock，模拟服务不可达
        try:
            mock.wait(timeout=5)                                           # 等进程真正退出，释放 8099 端口
        except Exception:
            pass                                                           # 超时也不影响后续断言
        _, t = create_analysis(resume_id, job_id, token)
        check("AI-07 服务不可达自动降级",
              t.get("status") == "success" and t.get("mode") == "rule", t)  # 降级后任务仍成功，模式变 rule
        check("AI-08 降级结果带原因与规则分数",
              "降级" in (t.get("reason") or "") and isinstance(t.get("score"), int), t)  # 原因标注降级且分数为整数

        print("\n==== %d/%d 通过 ====" % (sum(1 for _, ok in results if ok), len(results)))  # 汇总
        failed = [n for n, ok in results if not ok]                         # 失败用例名
        if failed:
            print("未通过：" + "; ".join(failed))
        return 0 if not failed else 1                                       # 有失败返回 1
    finally:
        for proc in (app, mock):                                            # 两个子进程都要收尾
            if proc and proc.poll() is None:                                # 仍在运行才处理
                proc.terminate()                                            # 先优雅终止
                try:
                    proc.wait(timeout=8)                                    # 最多等 8 秒
                except Exception:
                    proc.kill()                                             # 未退出则强杀，避免端口残留
        log.close()                                                         # 关闭日志句柄
        print("日志：" + LOG_FILE)                                           # 提示日志位置


if __name__ == "__main__":
    raise SystemExit(main())                                                # 返回值作为退出码
