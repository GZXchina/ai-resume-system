package cn.course.airesume.customapi;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import javax.net.ssl.SSLException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 自定义 API 的真实调用器（v2.0）。
 *
 * <p>由服务端代发请求，避免浏览器跨域（CORS）限制，同时统一处理超时、重试与响应截断：
 * <ul>
 *   <li>超时：连接 5 秒、读取按配置 {@code timeoutMs}（1~60 秒）；</li>
 *   <li>重试：仅对网络异常、429、5xx 重试，最多 3 次，间隔递增；4xx 不重试；</li>
 *   <li>截断：响应体最多保留 64KB，超出标记 {@code bodyTruncated=true}；</li>
 *   <li>脱敏：请求/响应中的 Authorization、api-key、Cookie 等只回显掩码。</li>
 * </ul>
 * 网络类失败不抛异常，统一返回 {@code ok=false} 与中文原因，便于页面直接展示。
 */
@Service // 服务端代发请求的执行器
public class UserApiInvokeService {
    private static final Logger log = LoggerFactory.getLogger(UserApiInvokeService.class); // 记录调用失败的调试信息

    /** HttpClient 不允许手工设置的请求头，统一在配置校验阶段拒绝。 */
    static final Set<String> UNSAFE_HEADERS = Set.of(
            "host", "content-length", "connection", "expect", "upgrade", "transfer-encoding"); // 这些由底层客户端自行管理，用户不能覆盖

    // 敏感请求头：涉及凭证，存储时要加密、回显时要打码
    private static final Set<String> SENSITIVE_HEADERS = Set.of(
            "authorization", "proxy-authorization", "x-api-key", "api-key", "x-goog-api-key", "cookie", "set-cookie");

    /** 敏感请求头：存储加密、接口只回显掩码。 */
    static boolean isSensitiveHeader(String name) {
        return name != null && SENSITIVE_HEADERS.contains(name.toLowerCase(Locale.ROOT)); // 头名大小写不敏感
    }

    private static final int MAX_RESPONSE_BYTES = 64 * 1024; // 返回给前端的响应体上限 64KB
    /** 统计响应大小时最多读取的字节数，避免异常大响应拖垮线程。 */
    private static final int MAX_COUNT_BYTES = 1_000_000;

    // 单例 HttpClient：强制 HTTP/1.1 兼容性最好，连接超时 5 秒，跟随常规重定向
    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    // 一次调用的完整请求描述
    public record Request(String method, String url, Map<String, String> queryParams,
                          Map<String, String> headers, String body,
                          int timeoutMs, int retries) {
    }

    // 执行请求：拼 URL、发请求、按需重试、组装结果
    public Map<String, Object> execute(Request req) {
        String finalUrl = buildUrl(req.url(), req.queryParams()); // 把查询参数拼到地址上
        Map<String, String> sentHeaders = new LinkedHashMap<>(req.headers()); // 复制一份，便于回显（原 Map 可能不可变）
        long start = System.nanoTime(); // 开始计时的纳秒时间戳
        int attempts = 0; // 实际尝试次数
        int status = 0; // HTTP 状态码，0 表示没拿到响应
        String body = ""; // 响应体文本
        boolean truncated = false; // 响应体是否被截断
        long bytes = 0; // 响应体实际字节数
        Map<String, String> responseHeaders = new LinkedHashMap<>(); // 响应头
        String failure = null; // 失败原因（非空表示本次调用失败）

        for (int i = 0; i <= req.retries(); i++) { // 首次 + 重试次数
            attempts++; // 累加尝试次数
            try {
                // 构造请求：设置超时与方法；GET 等无请求体时用 noBody，其余按 UTF-8 发送字符串
                HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(finalUrl))
                        .timeout(Duration.ofMillis(req.timeoutMs()))
                        .method(req.method(), req.body() == null || req.body().isEmpty()
                                ? HttpRequest.BodyPublishers.noBody()
                                : HttpRequest.BodyPublishers.ofString(req.body(), StandardCharsets.UTF_8));
                sentHeaders.forEach(builder::header); // 逐个设置用户配置的请求头
                HttpResponse<InputStream> resp = client.send(builder.build(),
                        HttpResponse.BodyHandlers.ofInputStream()); // 用流式接收，便于自己控制读取上限
                status = resp.statusCode(); // 记录状态码
                responseHeaders = flatten(resp.headers().map()); // 多值响应头压成逗号串
                Text read = readLimited(resp.body(), MAX_RESPONSE_BYTES); // 限量读取响应体
                body = read.text(); // 响应文本
                truncated = read.truncated(); // 是否超限被截断
                bytes = read.bytes(); // 实际字节数
                if (shouldRetry(status) && i < req.retries()) {
                    sleep(200L * (i + 1)); // 退避等待：200ms、400ms、600ms 递增
                    continue; // 进入下一次重试
                }
                break; // 成功或不该重试：结束循环
            } catch (HttpTimeoutException e) {
                failure = "请求超时：超过 " + req.timeoutMs() + " 毫秒未得到响应"; // 超时给出可读提示
                status = 0; // 没有拿到状态码
                if (i < req.retries()) {
                    sleep(200L * (i + 1)); // 退避后重试
                    continue;
                }
                break; // 重试次数用完：退出
            } catch (IOException e) {
                failure = describe(e); // 把网络异常翻译成中文原因
                status = 0;
                if (i < req.retries()) {
                    sleep(200L * (i + 1));
                    continue;
                }
                break;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // 恢复中断标志，交由上层处理
                failure = "请求被中断";
                status = 0;
                break; // 被打断不应继续重试
            } catch (IllegalArgumentException e) {
                failure = "请求地址或请求头不合法：" + e.getMessage(); // URL 或头名非法，重试也无意义
                status = 0;
                break;
            }
        }

        Map<String, Object> out = new LinkedHashMap<>(); // 返回给前端的结果
        out.put("ok", failure == null && status >= 200 && status < 400); // 2xx/3xx 且无异常才算成功
        out.put("method", req.method()); // 实际使用的 HTTP 方法
        out.put("url", finalUrl); // 实际请求的完整地址（含查询参数）
        out.put("status", status); // 状态码
        out.put("statusText", statusText(status)); // 常见状态码的中英文对照说明
        out.put("durationMs", (System.nanoTime() - start) / 1_000_000); // 耗时转成毫秒
        out.put("attempts", attempts); // 尝试次数，便于判断是否发生过重试
        out.put("requestHeaders", maskHeaders(sentHeaders)); // 请求头（敏感值打码）
        out.put("requestBody", truncate(req.body(), 2000)); // 请求体最多回显 2000 字
        out.put("responseHeaders", maskHeaders(responseHeaders)); // 响应头（敏感值打码）
        out.put("body", body); // 响应体（已被限制在 64KB 内）
        out.put("bodyTruncated", truncated); // 是否截断，前端据此提示
        out.put("bodyBytes", bytes); // 响应体实际大小
        if (failure != null) out.put("message", failure); // 有失败原因才带上该字段
        if (failure != null) {
            log.debug("自定义 API 调用失败 {} {}：{}", req.method(), finalUrl, failure); // 只记 debug，避免刷屏
        }
        return out; // 返回结果
    }

    // 判断该状态码是否值得重试：限流与服务器错误可重试，客户端错误重试无用
    private static boolean shouldRetry(int status) {
        return status == 429 || status >= 500;
    }

    // 把查询参数拼到 URL 上，保留原有的 fragment
    private static String buildUrl(String url, Map<String, String> params) {
        if (params == null || params.isEmpty()) return url; // 无参数：原样返回
        String base = url; // 待拼接的主体部分
        String fragment = ""; // # 之后的部分要保持原样
        int hash = base.indexOf('#');
        if (hash >= 0) {
            fragment = base.substring(hash); // 取出 fragment
            base = base.substring(0, hash); // 主体部分去掉 fragment
        }
        StringJoiner joiner = new StringJoiner("&"); // 用 & 连接键值对
        params.forEach((k, v) -> {
            if (k == null || k.isBlank()) return; // 空键跳过
            joiner.add(encode(k) + "=" + encode(v == null ? "" : v)); // 键值都做 URL 编码，null 转空串
        });
        if (joiner.length() == 0) return base + fragment; // 参数全被跳过：原样拼回
        String sep = base.contains("?") ? (base.endsWith("?") || base.endsWith("&") ? "" : "&") : "?"; // 地址已带问号或 & 就不再加分隔符
        return base + sep + joiner + fragment; // 拼出最终地址，fragment 放最后
    }

    // URL 编码，统一用 UTF-8
    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    // 限量读取的结果：文本、是否截断、实际字节数
    private record Text(String text, boolean truncated, long bytes) {
    }

    // 从流中读取响应体：最多保留 limit 字节，但最多读 MAX_COUNT_BYTES 以统计真实大小
    private static Text readLimited(InputStream in, int limit) throws IOException {
        try (in) { // 读完自动关闭流
            ByteArrayOutputStream out = new ByteArrayOutputStream(); // 承接保留的内容
            byte[] buffer = new byte[8192]; // 8KB 缓冲，兼顾效率与内存
            long total = 0; // 累计读取的字节数
            int n; // 本次读取到的字节数
            while ((n = in.read(buffer)) != -1) {
                total += n; // 累加总字节数
                int room = limit - out.size(); // 计算还能再保留多少
                if (room > 0) out.write(buffer, 0, Math.min(n, room)); // 只写入剩余额度内的部分
                if (total >= MAX_COUNT_BYTES) break; // 读够统计上限就停止，防止超大响应耗尽资源
            }
            return new Text(out.toString(StandardCharsets.UTF_8), total > limit, total); // 超过保留上限即标记截断
        }
    }

    // 把多值响应头合并成单个字符串，便于前端展示
    private static Map<String, String> flatten(Map<String, java.util.List<String>> headers) {
        Map<String, String> out = new LinkedHashMap<>(); // 保持原有顺序
        headers.forEach((k, v) -> out.put(k, v == null ? "" : String.join(", ", v))); // 多个值用逗号连起来
        return out;
    }

    // 对敏感请求头的值打码后再返回
    private static Map<String, String> maskHeaders(Map<String, String> headers) {
        Map<String, String> out = new LinkedHashMap<>();
        headers.forEach((k, v) -> out.put(k,
                SENSITIVE_HEADERS.contains(k.toLowerCase(Locale.ROOT)) ? mask(v) : v)); // 命中敏感名单才打码
        return out;
    }

    // 打码规则：保留前 4 后 4 位，短值直接全遮蔽
    static String mask(String value) {
        if (value == null || value.isBlank()) return ""; // 空值返回空串
        String s = value.trim(); // 去两端空白
        if (s.length() <= 8) return "****"; // 太短时保留头尾会暴露过多信息
        return s.substring(0, 4) + "****" + s.substring(s.length() - 4);
    }

    // 按长度截断并追加提示
    private static String truncate(String value, int max) {
        if (value == null) return ""; // null 转空串
        return value.length() <= max ? value : value.substring(0, max) + "…（已截断）"; // 超长时加省略说明
    }

    // 把常见的 IO 异常翻译成用户能看懂的中文原因
    private static String describe(IOException e) {
        if (e instanceof UnknownHostException) return "域名无法解析：" + e.getMessage(); // DNS 解析失败
        if (e instanceof ConnectException) return "无法连接到目标服务器：" + e.getMessage(); // 端口不可达或被拒
        if (e instanceof SSLException) return "HTTPS 证书校验失败：" + e.getMessage(); // 证书问题
        return "请求失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()); // 兜底：异常消息可能为 null
    }

    // 可中断的等待，用于重试退避
    private static void sleep(long millis) {
        try {
            Thread.sleep(millis); // 休眠指定毫秒
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt(); // 被中断时恢复标志，让上层感知
        }
    }

    // 常见状态码的说明文本，未收录的返回空串
    private static String statusText(int status) {
        return switch (status) {
            case 200 -> "OK"; // 成功
            case 201 -> "Created"; // 已创建
            case 202 -> "Accepted"; // 已接受（异步处理）
            case 204 -> "No Content"; // 成功但无响应体
            case 301 -> "Moved Permanently"; // 永久重定向
            case 302 -> "Found"; // 临时重定向
            case 304 -> "Not Modified"; // 缓存未变更
            case 400 -> "Bad Request"; // 请求参数有误
            case 401 -> "Unauthorized"; // 未认证
            case 403 -> "Forbidden"; // 无权限
            case 404 -> "Not Found"; // 地址不存在
            case 405 -> "Method Not Allowed"; // 方法不允许
            case 409 -> "Conflict"; // 资源冲突
            case 415 -> "Unsupported Media Type"; // 内容类型不支持
            case 422 -> "Unprocessable Entity"; // 语义校验失败
            case 429 -> "Too Many Requests"; // 触发限流
            case 500 -> "Internal Server Error"; // 服务端内部错误
            case 502 -> "Bad Gateway"; // 网关收到无效响应
            case 503 -> "Service Unavailable"; // 服务暂不可用
            case 504 -> "Gateway Timeout"; // 网关超时
            default -> ""; // 其余状态码不给说明
        };
    }
}
