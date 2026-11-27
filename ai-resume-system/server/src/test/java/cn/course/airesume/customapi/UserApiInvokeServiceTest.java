package cn.course.airesume.customapi;

// 断言工具
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

// Jackson 对象映射，用于把回显内容序列化成 JSON
import com.fasterxml.jackson.databind.ObjectMapper;
// JDK 自带 HttpServer 的请求/响应对象
import com.sun.net.httpserver.HttpExchange;
// JDK 自带轻量 HTTP 服务，测试里充当目标接口
import com.sun.net.httpserver.HttpServer;
// IO 与网络相关类型
import java.io.IOException;
import java.io.OutputStream;
// 绑定地址（端口 0 表示自动分配）
import java.net.InetSocketAddress;
// 字符集常量
import java.nio.charset.StandardCharsets;
// 需要保持插入顺序的 Map
import java.util.LinkedHashMap;
import java.util.Map;
// 原子计数器，统计目标接口被实际调用次数
import java.util.concurrent.atomic.AtomicInteger;
// JUnit 生命周期与用例标注
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 自定义 API 调用器单元测试（v2.0）：使用本机 HttpServer 模拟目标接口，
 * 覆盖查询参数拼接、请求头与请求体、重试、超时、不可达、响应截断与敏感头掩码。
 */
// 调用器测试：用本机 HttpServer 模拟目标接口，不依赖外网
class UserApiInvokeServiceTest {

    // 静态复用同一个 ObjectMapper
    private static final ObjectMapper MAPPER = new ObjectMapper();
    // 目标服务实例
    private static HttpServer server;
    // 服务实际监听端口
    private static int port;
    // 命中计数，用于断言「到底重试了几次」
    private static final AtomicInteger hits = new AtomicInteger();
    // 前 N 次返回 500 的控制变量
    private static volatile int failTimes = 0;
    // 慢响应延迟毫秒数
    private static volatile long delayMs = 0;

    // 被测调用器（无状态，可直接 new）
    private final UserApiInvokeService invoker = new UserApiInvokeService();

    // @BeforeAll：启动一次目标服务，四类用例共用
    @BeforeAll
    static void startServer() throws IOException {
        // 绑定回环地址、端口 0 由系统分配，避免端口冲突
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // /echo：把方法、查询串、请求体与关键请求头原样回显
        server.createContext("/echo", exchange -> {
            // 用 LinkedHashMap 保证回显字段顺序固定
            Map<String, Object> payload = new LinkedHashMap<>();
            // 请求方法
            payload.put("method", exchange.getRequestMethod());
            // 原始查询串
            payload.put("query", exchange.getRequestURI().getRawQuery());
            // 请求体按 UTF-8 读出
            payload.put("body", new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            // Authorization 头（用于验证敏感头是否真的发出）
            payload.put("auth", exchange.getRequestHeaders().getFirst("Authorization"));
            // 自定义头 X-Trace（用于验证普通头是否正确发送）
            payload.put("custom", exchange.getRequestHeaders().getFirst("X-Trace"));
            // 回显为 JSON
            respond(exchange, 200, MAPPER.writeValueAsString(payload), "application/json");
        });
        // /fail：前 failTimes 次返回 500，之后返回 200
        server.createContext("/fail", exchange -> {
            // 本次是第几次命中
            int n = hits.incrementAndGet();
            // 是否仍然失败
            boolean fail = n <= failTimes;
            // 按计数返回 500 或 200
            respond(exchange, fail ? 500 : 200, fail ? "boom" : "ok", "text/plain");
        });
        // /slow：按 delayMs 延迟后再响应，用于测超时
        server.createContext("/slow", exchange -> {
            // 捕获中断异常
            try {
                // 睡眠指定毫秒
                Thread.sleep(delayMs);
            // 捕获 InterruptedException
            } catch (InterruptedException e) {
                // 恢复中断标记，符合 interrupt 语义
                Thread.currentThread().interrupt();
            }
            // 延迟后返回正文
            respond(exchange, 200, "late", "text/plain");
        });
        // /big：返回 10 万字符，用于验证响应截断
        server.createContext("/big", exchange ->
                // 100_000 个 a
                respond(exchange, 200, "a".repeat(100_000), "text/plain"));
        // 启动服务
        server.start();
        // 取实际端口，后续拼 URL 用
        port = server.getAddress().getPort();
    }

    // @AfterAll：停止服务
    @AfterAll
    static void stopServer() {
        // stop(0) 表示不等待现有请求处理完
        if (server != null) server.stop(0);
    }

    // @BeforeEach：每个用例前重置共享状态
    @BeforeEach
    void reset() {
        // 命中计数归零
        hits.set(0);
        // 默认不制造失败
        failTimes = 0;
        // 延迟归零
        delayMs = 0;
    }

    // 统一响应出口：设置内容类型、状态码与长度，再写出正文
    private static void respond(HttpExchange exchange, int status, String body, String contentType) throws IOException {
        // 正文按 UTF-8 编码
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        // 设置 Content-Type
        exchange.getResponseHeaders().set("Content-Type", contentType);
        // 发送状态行与内容长度
        exchange.sendResponseHeaders(status, bytes.length);
        // try-with-resources 保证响应流关闭
        try (OutputStream out = exchange.getResponseBody()) {
            // 写入正文
            out.write(bytes);
        }
    }

    // 拼出指向本机目标服务的完整 URL
    private String url(String path) {
        // 端口取服务实际监听值
        return "http://127.0.0.1:" + port + path;
    }

    // GET 用例：查询参数拼接 + 请求头发送 + 敏感头掩码
    @Test
    @DisplayName("GET：查询参数按类型拼接，请求头正常发送，Authorization 回显掩码")
    void getBuildsQueryAndMasksSensitiveHeader() throws Exception {
        // 查询参数按插入顺序放入（拼接顺序可预期）
        Map<String, String> query = new LinkedHashMap<>();
        // 中文参数，用于验证 URL 编码
        query.put("q", "简历");
        // 数字参数，应原样拼接
        query.put("page", "2");
        // 请求头
        Map<String, String> headers = new LinkedHashMap<>();
        // 自定义头，应原样发送并能在回显里看到
        headers.put("X-Trace", "trace-001");
        // 敏感头，回显必须掩码
        headers.put("Authorization", "Bearer secret-token-12345678");

        // 执行调用：方法 / 地址 / 查询 / 头 / 无请求体 / 超时 5s / 不重试
        Map<String, Object> result = invoker.execute(new UserApiInvokeService.Request(
                // Request 是调用器的入参载体
                "GET", url("/echo"), query, headers, null, 5000, 0));

        // 调用成功
        assertEquals(true, result.get("ok"));
        // 状态码 200
        assertEquals(200, result.get("status"));
        // 只尝试了 1 次
        assertEquals(1, result.get("attempts"));
        // 耗时非负
        assertTrue((Long) result.get("durationMs") >= 0);
        // URL 里包含数字参数
        assertTrue(String.valueOf(result.get("url")).contains("page=2"));
        // 中文参数被 URL 编码为 %E7%AE%80%E5%8E%86
        assertTrue(String.valueOf(result.get("url")).contains("q=%E7%AE%80%E5%8E%86"));

        // 关闭泛型强制转换的未检查警告
        @SuppressWarnings("unchecked")
        // 取实际发送的请求头
        Map<String, String> sent = (Map<String, String>) result.get("requestHeaders");
        // 掩码规则：保留前 4 位与后 4 位，中间固定 ****
        assertEquals("Bear****5678", sent.get("Authorization"));
        // 回显里不能出现明文密钥片段
        assertFalse(String.valueOf(sent.get("Authorization")).contains("secret-token"));

        // 关闭泛型强制转换的未检查警告
        @SuppressWarnings("unchecked")
        // 取响应头
        Map<String, String> respHeaders = (Map<String, String>) result.get("responseHeaders");
        // 响应头 key 已统一转小写
        assertEquals("application/json", respHeaders.get("content-type"));
        // 回显体里能看到自定义头，证明请求头确实发到了目标
        assertTrue(String.valueOf(result.get("body")).contains("trace-001"));
    }

    // POST 用例：请求体原样发送
    @Test
    @DisplayName("POST：请求体原样发送，目标可读取到 JSON 内容")
    void postSendsBody() {
        // 请求头
        Map<String, String> headers = new LinkedHashMap<>();
        // 声明 JSON 内容类型
        headers.put("Content-Type", "application/json; charset=UTF-8");
        // 执行调用：带请求体
        Map<String, Object> result = invoker.execute(new UserApiInvokeService.Request(
                // 请求体是一个 JSON 字符串
                "POST", url("/echo"), Map.of(), headers, "{\"name\":\"林知远\"}", 5000, 0));

        // 调用成功
        assertEquals(true, result.get("ok"));
        // 状态码 200
        assertEquals(200, result.get("status"));
        // 目标收到的正文里含中文姓名
        assertTrue(String.valueOf(result.get("body")).contains("林知远"));
        // 返回结果里也带上请求体，便于前端展示「到底发了什么」
        assertTrue(String.valueOf(result.get("requestBody")).contains("林知远"));
    }

    // 重试用例：首次 500、第二次 200
    @Test
    @DisplayName("重试：首次 500、第二次 200 时返回成功且 attempts=2")
    void retryOnServerError() {
        // 让目标接口失败 1 次
        failTimes = 1;
        // retries=1 表示失败后再试一次
        Map<String, Object> result = invoker.execute(new UserApiInvokeService.Request(
                // 目标地址为 /fail
                "GET", url("/fail"), Map.of(), Map.of(), null, 5000, 1));

        // 最终成功
        assertEquals(true, result.get("ok"));
        // 状态码 200
        assertEquals(200, result.get("status"));
        // 共尝试 2 次
        assertEquals(2, result.get("attempts"));
        // 目标确实被调用了 2 次
        assertEquals(2, hits.get());
    }

    // 不重试用例：retries=0 时 5xx 直接返回失败结果
    @Test
    @DisplayName("不重试：retries=0 时 5xx 直接返回失败结果而不抛异常")
    void serverErrorWithoutRetry() {
        // 目标始终返回 500
        failTimes = 5;
        // 不重试调用
        Map<String, Object> result = invoker.execute(new UserApiInvokeService.Request(
                // retries=0
                "GET", url("/fail"), Map.of(), Map.of(), null, 5000, 0));

        // ok=false，但不抛异常，由上层决定如何提示
        assertEquals(false, result.get("ok"));
        // 状态码透传 500
        assertEquals(500, result.get("status"));
        // 只尝试 1 次
        assertEquals(1, result.get("attempts"));
        // 响应体原文也返回给前端排障
        assertEquals("boom", result.get("body"));
    }

    // 超时用例：目标响应慢于 timeoutMs
    @Test
    @DisplayName("超时：目标响应超过 timeoutMs 时返回中文超时提示")
    void timeoutReportsMessage() {
        // 目标延迟 700ms
        delayMs = 700;
        // 超时设为 200ms，必然超时
        Map<String, Object> result = invoker.execute(new UserApiInvokeService.Request(
                // 调用慢接口
                "GET", url("/slow"), Map.of(), Map.of(), null, 200, 0));

        // ok=false
        assertEquals(false, result.get("ok"));
        // status=0 表示没有拿到 HTTP 状态码
        assertEquals(0, result.get("status"));
        // 错误信息是中文「超时」，可直接展示给用户
        assertTrue(String.valueOf(result.get("message")).contains("超时"));
    }

    // 不可达用例：连接被拒绝
    @Test
    @DisplayName("不可达：连接被拒绝时返回失败与可读原因")
    void unreachableHostReportsFailure() {
        // 指向 9 号端口（通常没有服务监听）
        Map<String, Object> result = invoker.execute(new UserApiInvokeService.Request(
                // 超时 2s
                "GET", "http://127.0.0.1:9/health", Map.of(), Map.of(), null, 2000, 0));

        // ok=false
        assertEquals(false, result.get("ok"));
        // 没有 HTTP 状态
        assertEquals(0, result.get("status"));
        // 必须给出错误信息
        assertNotNull(result.get("message"));
        // 错误信息不能是空白串
        assertFalse(String.valueOf(result.get("message")).isBlank());
    }

    // 截断用例：响应超过 64KB
    @Test
    @DisplayName("截断：超过 64KB 的响应只保留前 64KB 并标记 bodyTruncated")
    void bigResponseIsTruncated() {
        // 调用 /big（10 万字符）
        Map<String, Object> result = invoker.execute(new UserApiInvokeService.Request(
                // 超时 5s
                "GET", url("/big"), Map.of(), Map.of(), null, 5000, 0));

        // 请求本身成功
        assertEquals(true, result.get("ok"));
        // 标记了截断
        assertEquals(true, result.get("bodyTruncated"));
        // 保留的正文不超过 64KB
        assertTrue(String.valueOf(result.get("body")).length() <= 64 * 1024);
        // 原始字节数 100000 也被记录，便于提示「内容被截断」
        assertEquals(100_000L, result.get("bodyBytes"));
    }
}
