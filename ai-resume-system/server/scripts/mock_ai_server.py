# -*- coding: utf-8 -*-
"""本地 Mock OpenAI 兼容服务（仅用于联调测试，不参与生产运行）。

用法：
    python mock_ai_server.py [port]

控制接口：
    GET /health              查看状态
    GET /control?mode=ok    正常返回符合约定的 JSON
    GET /control?mode=bad   返回非 JSON 内容（验证 BR-ANALYSIS-05）
    GET /control?mode=slow  延迟 5 秒（配合 timeout-seconds=2 验证 BR-ANALYSIS-03）
    GET /control?mode=http500 返回 HTTP 500（验证接口失败路径）
"""
import json                     # 构造/解析 JSON 响应体
import sys                      # 读取命令行端口参数
import threading                # 提供线程锁，保护全局 MODE 变量
import time                     # 实现 slow 模式的延迟
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer  # 标准库 HTTP 服务（多线程版）
from urllib.parse import parse_qs, urlparse                          # 解析请求路径与查询串

MODE = {"value": "ok"}          # 当前 Mock 行为：用字典包一层，便于跨线程共享与整体替换
LOCK = threading.Lock()         # 写 MODE 时加锁，避免并发 /control 请求产生竞争


def ai_content():
    # 构造一份「符合业务约定」的 AI 返回内容，字段与真实模型输出保持一致
    return {
        "score": 88,            # 匹配分数，后端解析后写入 analysis_task.score
        "missing": ["Kafka"],   # 缺失关键词列表，前端按逗号拼接展示
        "suggestions": [        # 建议列表，module/level/text 三字段与前端渲染结构对应
            {"module": "技能清单", "level": "high", "text": "建议补充 Kafka 的实际使用场景与消息可靠性处理。"},
            {"module": "项目经历", "level": "medium", "text": "为订单模块补充 QPS、耗时等量化结果。"},
        ],
    }


class Handler(BaseHTTPRequestHandler):
    # 请求处理器：实现 /health、/control 两个 GET 接口与一个 OpenAI 兼容的 POST 接口

    def log_message(self, fmt, *args):  # 静默日志，避免干扰测试输出
        return                          # 覆盖父类实现，直接丢弃访问日志

    def _json(self, code, obj):
        # 统一的 JSON 响应出口：先序列化再写头，最后写体
        body = json.dumps(obj, ensure_ascii=False).encode("utf-8")   # ensure_ascii=False 保证中文不被转义
        self.send_response(code)                                     # 写状态行
        self.send_header("Content-Type", "application/json; charset=utf-8")  # 声明类型与编码
        self.send_header("Content-Length", str(len(body)))           # 显式给长度，便于客户端判断读完
        self.end_headers()                                           # 结束响应头
        self.wfile.write(body)                                       # 写响应体

    def do_GET(self):
        # 处理健康检查与模式切换两个控制接口
        parsed = urlparse(self.path)                                 # 拆出路径与查询串
        if parsed.path == "/health":                                 # 健康检查：返回当前模式，便于脚本判断服务就绪
            return self._json(200, {"ok": True, "mode": MODE["value"]})
        if parsed.path == "/control":                                # 控制接口：切换 Mock 行为
            mode = parse_qs(parsed.query).get("mode", ["ok"])[0]     # 取 mode 参数，缺省为 ok；[0] 取同名参数首个值
            if mode not in ("ok", "bad", "slow", "http500"):         # 白名单校验，防止非法模式让后续逻辑失控
                return self._json(400, {"error": "unknown mode"})
            with LOCK:                                               # 加锁写入，保证并发切换时状态一致
                MODE["value"] = mode
            return self._json(200, {"mode": mode})                   # 回显切换结果，测试脚本可据此断言
        return self._json(404, {"error": "not found"})               # 其他路径一律 404

    def do_POST(self):
        # 模拟 OpenAI 的 /v1/chat/completions 接口，按当前模式返回不同结果
        if urlparse(self.path).path != "/v1/chat/completions":       # 只接这一个路径，其他返回 404
            return self._json(404, {"error": "not found"})
        length = int(self.headers.get("Content-Length", "0"))        # 取请求体长度，缺省 0
        self.rfile.read(length)                                      # 读空请求体：不消费会导致连接复用错位
        mode = MODE["value"]                                         # 快照当前模式，避免处理中途被改写
        if mode == "http500":                                        # 模拟上游 500，验证后端失败兜底
            return self._json(500, {"error": "mock upstream error"})
        if mode == "slow":                                           # 模拟慢响应，配合后端超时配置验证超时分支
            time.sleep(5)
        content = "这不是 JSON" if mode == "bad" else json.dumps(ai_content(), ensure_ascii=False)  # bad 模式返回非 JSON 文本
        return self._json(200, {
            "id": "chatcmpl-mock",                                   # 固定 id，字段结构与 OpenAI 响应一致
            "object": "chat.completion",                             # 对象类型，后端不校验但便于对齐真实响应
            "model": "mock-model",                                   # 模型名，回显到任务记录
            # choices[0].message.content 才是真正给业务解析的文本
            "choices": [{"index": 0, "message": {"role": "assistant", "content": content}, "finish_reason": "stop"}],
        })


if __name__ == "__main__":
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8099           # 端口可由命令行覆盖，默认 8099
    server = ThreadingHTTPServer(("127.0.0.1", port), Handler)        # 只绑本机回环地址，不对外暴露
    print(f"mock AI server listening on http://127.0.0.1:{port}", flush=True)  # flush 保证重定向到文件时立即可见
    server.serve_forever()                                           # 阻塞式服务循环，Ctrl+C 退出
