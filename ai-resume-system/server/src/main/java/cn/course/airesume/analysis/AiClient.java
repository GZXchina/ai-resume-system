package cn.course.airesume.analysis;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * AI 客户端：调用 OpenAI 兼容的 chat/completions 接口（默认 DeepSeek）。
 * - 超时阈值 30 秒（BR-ANALYSIS-03），超时抛异常由上层置任务为失败；
 * - 返回内容必须是约定 JSON 结构，否则抛异常（BR-ANALYSIS-05）；
 * - 密钥只从环境变量/配置读取，不写入代码与前端；
 * - v1.7 起同时承担扫描件 OCR 的图片识别（多模态输入）。
 */
@Component // 注册为 Bean，供 AnalysisRunner / 简历导入流程注入
public class AiClient {
    // 系统提示词：把模型的自由度压到「只输出约定 JSON」，score/missing/suggestions 三个字段是解析器的前提
    private static final String SYSTEM_PROMPT =
            "你是简历优化助手。只输出 JSON，不要输出任何其他文字。JSON 结构："
                    + "{\"score\":0-100整数,\"missing\":[\"缺失关键词\"],"
                    + "\"suggestions\":[{\"module\":\"模块名\",\"level\":\"high|medium|low\",\"text\":\"建议内容\"}]}";

    // OCR 提示词：强调「原样输出、不解释不补全」，避免模型把简历里的内容改写成总结
    private static final String OCR_PROMPT =
            "提取图片中的全部文字，按阅读顺序原样输出。保持原有换行与标点；"
                    + "不要解释、不要总结、不要翻译、不要补全看不清的内容。若图片中没有文字，输出空字符串。";

    /** 单次调用最多尝试次数（含首次），仅对 429/5xx 生效。 */
    private static final int MAX_ATTEMPTS = 2; // 2 次即「首次 + 重试 1 次」，兼顾成功率与整体时延

    private final AiProperties props; // 提供地址、密钥、模型、超时等运行时配置
    private final ObjectMapper objectMapper; // 负责请求体序列化与响应 JSON 解析
    private final HttpClient http; // JDK 11 内置 HTTP 客户端，进程内复用，避免每次调用新建连接池

    // 构造时建好 HttpClient：连接超时 10 秒（读超时在每次请求上单独设置）
    public AiClient(AiProperties props, ObjectMapper objectMapper) {
        this.props = props; // 保存配置引用
        this.objectMapper = objectMapper; // 保存 JSON 映射器
        this.http = HttpClient.newBuilder()
                // 部分 OpenAI 兼容网关（含本机内网网关）不支持 h2c 升级，强制 HTTP/1.1
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10)) // 建连超时：与读超时区分，快速发现「地址不通」
                .build(); // 构建不可变客户端
    }

    // 分析结果契约：与前端分析结果卡一一对应（分数、缺失关键词、分模块建议）
    public record AiResult(int score, List<String> missing, List<Map<String, String>> suggestions) {}

    /** 执行分析；任何网络/超时/格式问题都抛出 AiException。 */
    public AiResult analyze(String resumeText, String jd, List<String> keywords) throws AiException {
        return analyze(resumeText, jd, keywords, null); // 不指定模型：走重载的 4 参版本，model 为 null 即用默认模型
    }

    /**
     * 带模型覆盖的分析（v2.7）：学生可在发起前选择模型。
     * modelOverride 为空时回落到管理端/配置的运行期默认模型。
     */
    public AiResult analyze(String resumeText, String jd, List<String> keywords, String modelOverride) throws AiException {
        requireEndpoint(); // 地址没配就不必发请求，直接抛「不可用」让上层降级
        // 模型优先级：本次请求指定 > 运行期/配置默认值
        String usedModel = (modelOverride == null || modelOverride.isBlank())
                ? props.resolveModel() : modelOverride.trim();
        // 请求体按 chat/completions 规范拼装：temperature 0.3 让结果更稳定，利于演示与复现
        Map<String, Object> body = Map.of(
                "model", usedModel, // 实际模型名
                "temperature", 0.3, // 低温度：减少发散，保证 JSON 结构稳定
                "messages", List.of( // 消息数组：system 定规则、user 给素材
                        Map.of("role", "system", "content", SYSTEM_PROMPT), // 系统提示：只输出约定 JSON
                        Map.of("role", "user", "content", buildPrompt(resumeText, jd, keywords)))); // 用户提示：JD + 关键词 + 简历正文
        String content = postChat(body); // 真正发请求，返回 message.content（已去 markdown 围栏）
        try {
            return parseResult(content); // 把模型文本解析成 AiResult
        } catch (AiException e) {
            throw e; // 已是业务异常（含「格式不符」的统一文案），原样抛出
        } catch (Exception e) {
            throw new AiException("AI 返回内容格式不符合约定，本次结果已丢弃，可重试。"); // 其他解析异常统一兜底
        }
    }

    /**
     * 图片 OCR（多模态输入）：返回模型提取的纯文本。
     * model 为空时使用当前分析模型，因此扫描件识别默认复用同一网关。
     *
     * @param imageBytes 图片原始字节（PNG 或 JPEG）
     * @param mime       实际媒体类型，必须是 {@code image/png} 或 {@code image/jpeg}；
     *                   早期版本硬编码为 image/png，导致 JPG 简历被网关拒绝，这里改为按实参传入
     * @param model      多模态模型名，空则回落到分析模型
     */
    public String ocrImage(byte[] imageBytes, String mime, String model) throws AiException {
        requireEndpoint(); // 同样先确认地址已配置
        String b64 = Base64.getEncoder().encodeToString(imageBytes); // 图片转 Base64，内联进 data URL
        String usedModel = (model == null || model.isBlank()) ? props.resolveModel() : model; // 未指定模型则复用分析模型
        String mediaType = (mime == null || mime.isBlank()) ? "image/png" : mime; // MIME 兜底为 png
        // 多模态请求体：content 是数组，先文本提示、再图片 data URL
        Map<String, Object> body = Map.of(
                "model", usedModel,
                "temperature", 0, // 识别任务不需要创造性，温度置 0
                // 一页简历的纯文本约 1~2k tokens，显式给足上限，避免网关默认值过低导致截断
                "max_tokens", 4000,
                "messages", List.of(Map.of("role", "user", "content", List.of( // 单轮 user 消息，内容为多段
                        Map.of("type", "text", "text", OCR_PROMPT), // 第一段：文字指令
                        Map.of("type", "image_url", // 第二段：图片，data URL 内联可避免网关访问不到本机文件
                                "image_url", Map.of("url", "data:" + mediaType + ";base64," + b64))))));
        String text = postChat(body); // 走同一个发送实现（含重试与超时处理）
        return text == null ? "" : text.trim(); // 空响应归一为空串，便于上层判断「未识别到文字」
    }

    // 地址缺失时按「不可用」抛异常：上层据此降级为规则模式而不是判失败
    private void requireEndpoint() throws AiException {
        if (props.resolveEndpoint() == null || props.resolveEndpoint().isBlank()) { // 地址为空/空白
            throw new AiException("未配置 AI 服务地址（AI_ENDPOINT）", true); // 第二个参数 true = 服务不可达
        }
    }

    /** 发送 chat/completions 请求并取出 message.content（已去掉 markdown 代码围栏）。 */
    private String postChat(Map<String, Object> body) throws AiException {
        // 构造请求：路径统一补 /chat/completions，并去掉地址末尾多余的斜杠
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(props.resolveEndpoint().replaceAll("/+$", "") + "/chat/completions")) // 拼接最终 URL
                .timeout(Duration.ofSeconds(props.getTimeoutSeconds())) // 读超时：默认 30 秒，对应 BR-ANALYSIS-03
                .header("Content-Type", "application/json") // 请求体是 JSON
                .header("Authorization", "Bearer " + props.resolveApiKey()) // 密钥走请求头，不落日志
                .POST(HttpRequest.BodyPublishers.ofString(writeJson(body))) // 请求体序列化后发送
                .build(); // 构建不可变请求

        String responseBody = null; // 保存 2xx 响应体，循环结束后判空
        // 仅对限流（429）与服务端错误（5xx）做一次短重试；超时不重试，避免超过 BR-ANALYSIS-03 的 30 秒阈值
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                HttpResponse<String> res = http.send(request, HttpResponse.BodyHandlers.ofString()); // 同步发送（已在异步线程中执行）
                int status = res.statusCode(); // HTTP 状态码
                if (status / 100 == 2) { // 2xx：成功
                    responseBody = res.body(); // 取出响应体
                    break; // 跳出重试循环
                }
                // 非 2xx：把响应体压成一行并截断，作为错误详情（过长会污染日志）
                String detail = res.body() == null ? "" : res.body().replaceAll("\\s+", " ").trim();
                if (detail.length() > 300) detail = detail.substring(0, 300); // 最多保留 300 字符
                // 组装异常：默认按「失败」处理（4xx 通常是密钥/参数问题，重试无意义）
                AiException error = new AiException("AI 服务返回 HTTP " + status
                        + (detail.isEmpty() ? "" : "：" + detail));
                if (!isRetryableStatus(status) || attempt >= MAX_ATTEMPTS) throw error; // 不可重试或已用完次数：抛出
                backoff(attempt); // 可重试：按次数线性退避后再试
            } catch (java.net.http.HttpConnectTimeoutException e) {
                throw new AiException("无法连接 AI 服务（连接超时）", true); // 建连超时 = 服务不可达，可降级
            } catch (java.net.http.HttpTimeoutException e) {
                throw new AiException("AI 服务响应超时（超过 " + props.getTimeoutSeconds() + " 秒）"); // 读超时 = 判失败，可重试任务
            } catch (java.net.ConnectException | java.net.UnknownHostException | java.net.NoRouteToHostException e) {
                // 服务未启动、域名不存在、无法路由：属于「AI 不可用」，上层可降级为规则模式（BR-ANALYSIS-04）
                throw new AiException("AI 服务不可用：" + e.getMessage(), true);
            } catch (AiException e) {
                throw e; // 上面自己抛出的业务异常，别再被下面的 Exception 捕获重包
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt(); // 恢复中断标记，避免上层线程池状态异常
                throw new AiException("AI 服务调用被中断，请重试。");
            } catch (Exception e) {
                throw new AiException("AI 服务调用失败：" + e.getMessage()); // 其他 IO/序列化异常统一兜底
            }
        }
        if (responseBody == null) throw new AiException("AI 服务无响应，请稍后重试。"); // 理论到不了，防御性判断

        try {
            JsonNode root = objectMapper.readTree(responseBody); // 解析整个响应 JSON
            String content = root.path("choices").path(0).path("message").path("content").asText(); // 取第一个候选的正文（path 链对缺失字段安全）
            // 兼容模型把内容包在 ```json ``` 中的情况
            return content.replaceAll("(?s)```json\\s*", "").replaceAll("(?s)```", "").trim(); // 去掉代码围栏与首尾空白
        } catch (Exception e) {
            throw new AiException("AI 返回内容格式不符合约定，本次结果已丢弃，可重试。"); // 响应不是合法 JSON
        }
    }

    /** 限流与服务端错误可重试；4xx（密钥无效、参数错误）重试无意义。 */
    private static boolean isRetryableStatus(int status) {
        return status == 429 || status >= 500; // 429 限流、5xx 网关/服务端问题
    }

    // 线性退避：第 1 次失败等 300ms，第 2 次等 600ms，避免瞬间打满网关
    private static void backoff(int attempt) throws InterruptedException {
        Thread.sleep(300L * attempt);
    }

    // 解析模型返回的约定 JSON；字段缺失或建议为空都视为「格式不符」，避免把空结果写进库
    private AiResult parseResult(String content) throws Exception {
        JsonNode node = objectMapper.readTree(content); // 把 content 解析成树
        if (!node.has("score") || !node.has("suggestions")) { // 两个必需字段缺一即失败
            throw new AiException("AI 返回内容格式不符合约定，本次结果已丢弃，可重试。");
        }
        int score = Math.max(0, Math.min(100, node.path("score").asInt())); // 分数夹到 0~100，防止模型给出越界值
        List<String> missing = new ArrayList<>(); // 缺失关键词列表
        node.path("missing").forEach(n -> missing.add(n.asText())); // 数组元素逐个取文本（字段缺失时循环不执行）
        List<Map<String, String>> suggestions = new ArrayList<>(); // 分模块建议
        for (JsonNode s : node.path("suggestions")) { // 逐条建议
            String level = s.path("level").asText("medium"); // 缺省优先级为 medium
            if (!List.of("high", "medium", "low").contains(level)) level = "medium"; // 白名单外一律回落 medium，防止前端标签样式错乱
            Map<String, String> m = new LinkedHashMap<>(); // 用有序 Map 保证字段顺序
            m.put("module", s.path("module").asText("综合")); // 模块名缺省为「综合」
            m.put("level", level); // 归一后的优先级
            m.put("text", s.path("text").asText("")); // 建议正文，缺省空串
            if (!m.get("text").isBlank()) suggestions.add(m); // 丢弃空建议，避免结果区出现空白条目
        }
        if (suggestions.isEmpty()) { // 一条有效建议都没有：视为格式不符，交由上层判失败
            throw new AiException("AI 返回内容格式不符合约定，本次结果已丢弃，可重试。");
        }
        return new AiResult(score, missing, suggestions); // 返回解析结果
    }

    // 组装用户提示词：分段给出 JD、关键词、简历正文，并重申输出要求（与 SYSTEM_PROMPT 呼应）
    private String buildPrompt(String resumeText, String jd, List<String> keywords) {
        return "请分析以下简历与岗位 JD 的匹配程度。\n\n【岗位 JD】\n" + jd // JD 原文
                + "\n\n【JD 关键词】\n" + String.join("、", keywords) // 关键词用顿号连接，便于模型逐项对照
                + "\n\n【简历内容】\n" + resumeText // 简历拼接文本
                + "\n\n要求：score 为匹配度（0-100）；missing 列出 JD 关键词中简历未覆盖的项；" // 明确三个字段的语义
                + "suggestions 按模块给出 2-5 条可执行修改建议。";
    }

    // 请求体序列化：失败说明入参不可序列化，属于程序问题，按失败处理
    private String writeJson(Object o) throws AiException {
        try {
            return objectMapper.writeValueAsString(o);
        } catch (Exception e) {
            throw new AiException("请求序列化失败");
        }
    }

    // 统一的分析异常：unavailable 决定上层是「降级规则模式」还是「判失败可重试」
    public static class AiException extends Exception {
        /** true 表示服务不可达（未启动/域名错误），上层可降级规则模式；false 表示超时、HTTP 错误或格式异常，按失败处理。 */
        private final boolean unavailable; // 语义开关，不是技术错误码

        public AiException(String message) { this(message, false); } // 默认按「失败」处理

        public AiException(String message, boolean unavailable) {
            super(message); // 消息直接展示给用户，需为中文可读文案
            this.unavailable = unavailable; // 记录是否为不可达
        }

        public boolean isUnavailable() { return unavailable; } // 上层（AnalysisRunner）据此决定降级还是失败
    }
}
