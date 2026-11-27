package cn.course.airesume.customapi;

import cn.course.airesume.analysis.AiKeyCipher;
import cn.course.airesume.auth.AuthContext;
import cn.course.airesume.auth.LoginUser;
import cn.course.airesume.common.BizException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 自定义 API 配置的校验、持久化与调用编排（v2.0）。
 *
 * <p>配置项归属当前登录学生，所有读写都做归属校验；请求头/参数/请求体在落库前统一
 * 规整为 JSON，调用时再转成真实 HTTP 请求交给 {@link UserApiInvokeService} 执行。
 *
 * <p>v2.1 起请求头值以 AES-256-GCM 密文（{@code enc:v1:} 前缀）落库：调用前解密，
 * 接口回显时敏感头（Authorization/Cookie/api-key 等）只给掩码，前端以 {@code keep=true}
 * 表示「沿用原值」，避免把掩码当成新值写回。
 */
@Service // 自定义 API 的核心业务层：校验、加密存储、组装真实请求
public class UserApiConfigService {
    private static final Logger log = LoggerFactory.getLogger(UserApiConfigService.class); // 记录迁移与容错信息

    static final int MAX_PER_USER = 100; // 单个学生最多保存的配置数量
    static final int MAX_HEADERS = 20; // 单条配置最多请求头数量
    static final int MAX_PARAMS = 30; // 单条配置最多查询参数数量
    static final int MAX_TAGS = 10; // 单条配置最多标签数量
    static final int MAX_BODY_LENGTH = 20000; // 请求体最大字符数
    static final int DEFAULT_TIMEOUT_MS = 15000; // 默认超时 15 秒
    static final int MIN_TIMEOUT_MS = 1000; // 超时下限 1 秒
    static final int MAX_TIMEOUT_MS = 60000; // 超时上限 60 秒
    static final int MAX_RETRIES = 3; // 最多重试 3 次

    // 允许的 HTTP 方法白名单
    static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");
    // 查询参数的声明类型
    static final Set<String> PARAM_TYPES = Set.of("string", "number", "boolean", "array", "object");
    // 请求体类型：none 不带体、json、form 表单、text 纯文本
    static final Set<String> BODY_TYPES = Set.of("none", "json", "form", "text");
    // API 格式：openai 兼容网关会自动补 /chat/completions，generic 完全按用户填的地址发
    static final Set<String> API_FORMATS = Set.of("openai", "generic");
    // 模型系列枚举，用于前端图标与分组展示
    static final Set<String> MODEL_SERIES = Set.of(
            "default", "openai", "anthropic", "gemini", "deepseek", "qwen", "zhipu", "kimi", "custom");
    static final int MAX_CONTEXT_TOKENS = 10_000_000; // 上下文窗口上限，防止填出离谱数值
    static final int MAX_OUTPUT_TOKENS = 1_000_000; // 输出 Token 上限
    static final int MAX_TOOL_ROUNDS = 1000; // 工具调用轮数上限
    static final int MAX_DISCOVERED_MODELS = 500; // 模型清单最多返回 500 条
    // 常见的认证类请求头名：用于从已保存配置里取出密钥
    private static final Set<String> AUTH_HEADER_NAMES = Set.of(
            "authorization", "x-api-key", "x-goog-api-key");

    // 请求头名：只允许字母、数字与连字符
    private static final Pattern HEADER_NAME = Pattern.compile("[A-Za-z0-9-]{1,40}");
    // 参数名：额外允许下划线、点与方括号（便于表达数组下标）
    private static final Pattern PARAM_NAME = Pattern.compile("[A-Za-z0-9_.\\-\\[\\]]{1,60}");
    // 请求头/参数列表的反序列化类型
    private static final TypeReference<List<Map<String, Object>>> ROW_LIST = new TypeReference<>() {
    };

    private final UserApiConfigDao dao; // 配置表访问层
    private final UserApiInvokeService invoker; // 真正的 HTTP 执行器
    private final ObjectMapper mapper; // 由 Spring 注入的 JSON 工具
    private final AiKeyCipher cipher; // 请求头值的加解密器

    // 构造器注入四个依赖
    public UserApiConfigService(UserApiConfigDao dao, UserApiInvokeService invoker,
                                ObjectMapper mapper, AiKeyCipher cipher) {
        this.dao = dao; // 保存 DAO
        this.invoker = invoker; // 保存执行器
        this.mapper = mapper; // 保存 JSON 工具
        this.cipher = cipher; // 保存加解密器
    }

    /**
     * 启动时把历史明文请求头加密（幂等）：只处理非空且未带 {@code enc:v1:} 前缀的值，
     * 失败不影响启动，下一次保存该配置时会重新加密。
     */
    @PostConstruct // 启动时执行一次
    void encryptLegacyHeaders() {
        try {
            int migrated = 0; // 统计被加密的配置条数
            for (UserApiConfigDao.Row row : dao.listAll()) { // 遍历全库配置
                String json = row.headersJson(); // 取请求头 JSON
                if (json == null || json.isBlank()) continue; // 没有请求头就跳过
                List<Map<String, Object>> rows = parseJson(json); // 解析成列表
                boolean dirty = rows.stream()
                        .anyMatch(h -> !str(h.get("value")).isEmpty() && !AiKeyCipher.isEncrypted(str(h.get("value")))); // 存在非空且未加密的值就需要迁移
                if (!dirty) continue; // 全部已加密：跳过
                if (dao.updateHeaders(row.id(), secureHeadersJson(rows)) > 0) migrated++; // 加密后写回，成功则计数
            }
            if (migrated > 0) log.info("自定义 API：已加密 {} 条历史明文请求头", migrated); // 有迁移才打日志
        } catch (Exception e) {
            log.warn("自定义 API 历史请求头加密失败（不影响启动）：{}", e.getMessage()); // 迁移失败只告警，不阻断启动
        }
    }

    /* ---------------- 查询 ---------------- */

    // 列表：返回条目、总数、可选分组与标签，供前端做筛选
    public Map<String, Object> list(String q, String group, String tag) {
        LoginUser me = AuthContext.require(); // 取登录学生
        List<Map<String, Object>> items = dao.listByUser(me.id(), q, group, tag).stream()
                .map(this::toClient).toList(); // 查库并逐条转成前端结构
        Map<String, Object> out = new LinkedHashMap<>(); // 返回结构
        out.put("items", items); // 配置列表
        out.put("total", items.size()); // 当前筛选结果数量
        out.put("groups", dao.groups(me.id())); // 该用户用过的分组
        out.put("tags", collectTags(dao.tags(me.id()))); // 该用户用过的标签（拆开去重）
        out.put("limit", MAX_PER_USER); // 数量上限，前端可提示剩余额度
        return out; // 返回给控制器
    }

    // 单条详情：先校验归属再转换
    public Map<String, Object> get(long id) {
        return toClient(requireOwn(id, AuthContext.require())); // requireOwn 内部做存在性与归属校验
    }

    /* ---------------- 增删改 ---------------- */

    // 保存：无 id 走新增，有 id 走更新
    public Map<String, Object> save(Map<String, Object> payload) {
        LoginUser me = AuthContext.require(); // 取登录学生
        Long id = parseId(payload.get("id")); // 解析 id，空串与 "null" 都视为无 id
        // 更新时先取原配置：敏感请求头回显为掩码，前端以 keep=true 表示沿用原值
        UserApiConfigDao.Row existing = id == null ? null : requireOwn(id, me);
        Config c = normalize(payload, existing); // 校验并规整各项配置
        String headersJson = secureHeadersJson(c.headers()); // 请求头加密后序列化

        if (id == null) {
            if (dao.countByUser(me.id()) >= MAX_PER_USER) {
                throw new BizException("自定义 API 数量已达上限（" + MAX_PER_USER + " 个），请先删除不再使用的配置"); // 数量超限
            }
            if (dao.countByName(me.id(), c.name()) > 0) {
                throw new BizException("已存在同名配置：" + c.name() + "，请换一个名称"); // 名称重复（同一用户内）
            }
            long newId = dao.insert(me.id(), c.name(), c.method(), c.url(), headersJson,
                    c.paramsJson(), c.bodyType(), c.body(), c.group(), c.tagsText(),
                    c.timeoutMs(), c.retries(), c.enabled(), c.extraJson()); // 插入并拿到主键
            if (newId < 0) throw new BizException("保存失败，请稍后重试"); // 未拿到主键即失败
            return toClient(dao.findById(newId).orElseThrow(() -> new BizException("保存后读取失败"))); // 回读返回
        }

        if (!existing.name().equals(c.name()) && dao.countByName(me.id(), c.name()) > 0) {
            throw new BizException("已存在同名配置：" + c.name() + "，请换一个名称"); // 改名时也要查重
        }
        int rows = dao.update(id, me.id(), c.name(), c.method(), c.url(), headersJson,
                c.paramsJson(), c.bodyType(), c.body(), c.group(), c.tagsText(),
                c.timeoutMs(), c.retries(), c.enabled(), c.extraJson()); // 更新（where 带 user_id）
        if (rows == 0) throw new BizException("配置不存在或无权修改"); // 影响行数为 0：并发被删或越权
        return toClient(dao.findById(id).orElseThrow(() -> new BizException("配置不存在"))); // 回读返回
    }

    // 删除：先校验归属，再按 id + userId 删除
    public void remove(long id) {
        LoginUser me = AuthContext.require(); // 取登录学生
        requireOwn(id, me); // 校验存在且属于本人
        if (dao.delete(id, me.id()) == 0) throw new BizException("配置不存在或无权删除"); // 并发情况下可能已被删除
    }

    // 复制配置：自动生成不重名的「副本」名称
    public Map<String, Object> duplicate(long id) {
        LoginUser me = AuthContext.require(); // 取登录学生
        UserApiConfigDao.Row src = requireOwn(id, me); // 取出被复制的配置
        if (dao.countByUser(me.id()) >= MAX_PER_USER) {
            throw new BizException("自定义 API 数量已达上限（" + MAX_PER_USER + " 个），请先删除不再使用的配置"); // 数量超限
        }
        String name = uniqueCopyName(me.id(), src.name()); // 生成不重复的副本名称
        // 复制时解密再重新加密，避免两条配置共用同一份密文
        long newId = dao.insert(me.id(), name, src.method(), src.url(),
                secureHeadersJson(parseJson(src.headersJson()).stream().map(this::decryptHeader).toList()),
                src.paramsJson(), src.bodyType(), src.bodyJson(), src.groupName(), src.tags(),
                src.timeoutMs(), src.retries(), src.enabled(), src.extraJson()); // 其余字段原样复制
        if (newId < 0) throw new BizException("复制失败，请稍后重试"); // 插入失败
        return toClient(dao.findById(newId).orElseThrow(() -> new BizException("复制后读取失败"))); // 回读新配置
    }

    /* ---------------- 测试与调用 ---------------- */

    /** 侦测网关 /models：用页面填写的地址与密钥临时请求，不保存任何配置或密钥。 */
    public Map<String, Object> discoverModels(Map<String, Object> payload) {
        LoginUser me = AuthContext.require(); // 取登录学生
        String url = str(payload.get("url")).trim(); // 页面填写的接口地址
        validateUrl(url); // 先校验地址合法性
        String apiKey = str(payload.get("apiKey")).trim(); // 页面临时填写的密钥
        String authHeader = str(payload.get("authHeader")).trim(); // 密钥放在哪个请求头里
        Long id = parseId(payload.get("id")); // 若是对已有配置做侦测，会带 id
        if (id != null) {
            UserApiConfigDao.Row existing = requireOwn(id, me); // 校验归属后才允许复用其密钥
            if (apiKey.isEmpty()) {
                StoredAuth stored = storedAuth(existing); // 页面没填密钥：尝试用已保存的
                if (stored != null) {
                    apiKey = stored.value(); // 复用已保存的密钥
                    if (authHeader.isEmpty()) authHeader = stored.name(); // 同时复用其请求头名
                }
            }
        }
        if (authHeader.isEmpty()) authHeader = "Authorization"; // 缺省用标准认证头
        String modelsUrl = modelsUrl(url); // 把聊天地址转成 /models 地址

        Map<String, String> headers = new LinkedHashMap<>(); // 本次侦测的请求头
        headers.put("Accept", "application/json, */*"); // 声明接受 JSON
        if (!apiKey.isEmpty()) {
            headers.put(authHeader, "Authorization".equalsIgnoreCase(authHeader)
                    ? "Bearer " + apiKey : apiKey); // Authorization 头需要 Bearer 前缀，其他头直接放密钥
        }
        Map<String, Object> res = invoker.execute(new UserApiInvokeService.Request(
                "GET", modelsUrl, Map.of(), headers, null, 15000, 0)); // 固定 15 秒超时、不重试，避免用户久等
        if (!Boolean.TRUE.equals(res.get("ok"))) {
            String message = str(res.get("message"));
            if (message.isEmpty()) {
                message = "模型列表获取失败（HTTP " + str(res.get("status")) + "），请检查地址与 API 密钥"; // 没有异常消息时用状态码提示
            }
            throw new BizException(message); // 侦测失败直接抛业务异常
        }
        String body = str(res.get("body")); // 响应体
        JsonNode root; // 解析后的 JSON 根节点
        try {
            root = mapper.readTree(body); // 解析响应
        } catch (Exception e) {
            throw new BizException("网关返回的不是合法 JSON，无法解析模型列表"); // 非 JSON 说明地址填错或是网页
        }
        JsonNode data = root.isArray() ? root : root.path("data"); // 兼容直接返回数组或标准 {data:[...]}
        if (!data.isArray()) {
            throw new BizException("网关未返回标准 /models 列表（缺少 data 数组）"); // 结构不符
        }
        List<Map<String, Object>> models = new ArrayList<>(); // 模型清单
        for (JsonNode node : data) {
            if (models.size() >= MAX_DISCOVERED_MODELS) break; // 超过上限就停止
            String modelId = node.isTextual() ? node.asText("") : node.path("id").asText(""); // 兼容纯字符串与对象的 id 字段
            modelId = modelId.trim(); // 去空白
            if (modelId.isEmpty()) continue; // 没有 id 的条目忽略
            Map<String, Object> item = new LinkedHashMap<>(); // 单个模型的信息
            item.put("id", modelId); // 模型 ID
            item.put("ownedBy", node.isTextual() ? "" : node.path("owned_by").asText("")); // 归属方（可选）
            item.put("contextTokens", firstInt(node,
                    "context_length", "context_window", "max_context_length", "max_input_tokens")); // 不同厂商字段名不同，逐个尝试
            item.put("maxOutputTokens", firstInt(node,
                    "max_output_tokens", "max_completion_tokens", "max_output_length")); // 输出上限同理
            item.put("supportsImage", detectImage(node, modelId)); // 是否支持图片输入
            item.put("series", detectSeries(modelId)); // 归属哪个模型系列
            models.add(item); // 加入清单
        }
        if (models.isEmpty()) throw new BizException("网关返回的模型列表为空"); // 空清单对用户没意义
        models.sort(Comparator.comparing(m -> String.valueOf(m.get("id")))); // 按 id 字典序排列，便于查找

        Map<String, Object> out = new LinkedHashMap<>(); // 返回结构
        out.put("models", models); // 模型清单
        out.put("modelCount", models.size()); // 数量
        out.put("url", modelsUrl); // 实际请求的 /models 地址
        out.put("authHeader", authHeader); // 实际使用的认证头名
        out.put("latencyMs", res.get("durationMs")); // 网关响应耗时
        return out; // 返回给控制器
    }

    // 已保存的认证信息：请求头名 + 明文密钥
    private record StoredAuth(String name, String value) {
    }

    // 从配置的请求头里找出认证类头并解密，Authorization 的 Bearer 前缀会被去掉
    private StoredAuth storedAuth(UserApiConfigDao.Row row) {
        for (Map<String, Object> h : parseJson(row.headersJson())) { // 遍历请求头
            String name = str(h.get("name")); // 头名
            if (!AUTH_HEADER_NAMES.contains(name.toLowerCase(Locale.ROOT))) continue; // 不是认证头就跳过
            String value = cipher.decrypt(str(h.get("value"))); // 解密得到明文
            if (value == null || value.isBlank()) continue; // 空值跳过
            if ("authorization".equalsIgnoreCase(name)
                    && value.regionMatches(true, 0, "Bearer ", 0, 7)) {
                value = value.substring(7).trim(); // 去掉 Bearer 前缀，只留密钥本体
            }
            return new StoredAuth(name, value); // 找到第一个可用的认证头即返回
        }
        return null; // 没有认证头
    }

    /** 把用户填写的聊天地址转换为 /models 地址。 */
    private static String modelsUrl(String url) {
        String base = url.trim(); // 去掉两端空白
        if (base.endsWith("/chat/completions")) {
            return base.substring(0, base.length() - "/chat/completions".length()) + "/models"; // 端点路径换成 /models
        }
        if (base.endsWith("/models")) return base; // 已经是 /models：原样返回
        return (base.endsWith("/") ? base.substring(0, base.length() - 1) : base) + "/models"; // 否则拼在末尾，先去掉多余的斜杠
    }

    // 依次尝试多个字段名，取第一个能解析成整数的值
    private static int firstInt(JsonNode node, String... fields) {
        for (String field : fields) {
            JsonNode value = node.path(field); // 取该字段
            if (value.isNumber()) return value.asInt(); // 数字直接取值
            if (value.isTextual()) {
                try {
                    return Integer.parseInt(value.asText().trim()); // 字符串形式也要兼容
                } catch (NumberFormatException ignored) {
                    // 尝试下一个字段
                }
            }
        }
        return 0; // 都没取到按 0 处理
    }

    // 判断模型是否支持图片输入：先看显式标记，再看能力字段，最后按模型名推断
    private static boolean detectImage(JsonNode node, String modelId) {
        if (node.path("supports_vision").asBoolean(false)
                || node.path("supports_image").asBoolean(false)) {
            return true; // 显式声明支持
        }
        String caps = node.path("capabilities").toString().toLowerCase(Locale.ROOT); // 能力字段整体转字符串
        if (caps.contains("vision") || caps.contains("image")) return true; // 能力串里提到视觉
        String id = modelId.toLowerCase(Locale.ROOT); // 模型名转小写便于匹配
        return id.contains("vision") || id.contains("-vl") || id.contains("4v") || id.contains("4.6v")
                || id.contains("gemini") || id.contains("gpt-4o") || id.contains("gpt-5")
                || id.contains("claude-3") || id.contains("claude-4"); // 按已知的多模态模型名兜底判断
    }

    // 按模型名推断所属系列，用于前端图标与筛选
    private static String detectSeries(String modelId) {
        String id = modelId.toLowerCase(Locale.ROOT); // 统一小写
        if (id.contains("glm")) return "zhipu"; // 智谱
        if (id.contains("kimi")) return "kimi"; // 月之暗面
        if (id.contains("claude")) return "anthropic"; // Anthropic
        if (id.contains("gemini")) return "gemini"; // Google
        if (id.contains("deepseek")) return "deepseek"; // DeepSeek
        if (id.contains("qwen") || id.contains("tongyi")) return "qwen"; // 通义千问
        if (id.startsWith("gpt") || id.contains(":gpt") || id.contains("/gpt")
                || id.startsWith("o1") || id.startsWith("o3") || id.startsWith("o4")
                || id.contains(":o1") || id.contains(":o3") || id.contains(":o4")) {
            return "openai"; // OpenAI 的 gpt 与 o 系列
        }
        return "custom"; // 其余归为自定义
    }

    /** 按页面当前填写的配置直接测试（不落库）；敏感头留空时沿用已保存的密文。 */
    public Map<String, Object> test(Map<String, Object> payload) {
        LoginUser me = AuthContext.require(); // 取登录学生
        Long id = parseId(payload.get("id")); // 可能带 id（编辑态测试）
        UserApiConfigDao.Row existing = null; // 原配置，用于取回已保存的敏感请求头
        if (id != null) {
            try {
                existing = requireOwn(id, me); // 尝试取原配置
            } catch (BizException ignored) {
                // 测试接口不因归属问题泄露他人配置：按新建配置处理
            }
        }
        Config c = normalize(payload, existing); // 按表单内容规整
        return invoker.execute(buildRequest(c, null)); // 直接发一次真实请求，不写库
    }

    /** 调用已保存的配置，overrides 可覆盖参数、请求头与请求体。 */
    public Map<String, Object> invoke(long id, Map<String, Object> overrides) {
        LoginUser me = AuthContext.require(); // 取登录学生
        UserApiConfigDao.Row row = requireOwn(id, me); // 校验归属
        if (!row.enabled()) throw new BizException("该配置已停用，请先启用后再调用"); // 停用的配置不允许调用
        Config c = fromRow(row); // 从库记录还原配置（请求头解密）
        return invoker.execute(buildRequest(c, overrides)); // 组装并执行
    }

    /* ---------------- 规整与校验 ---------------- */

    /** 规整后的配置（落库与调用共用）。 */
    record Config(String name, String method, String url,
                  List<Map<String, Object>> headers, List<Map<String, Object>> params,
                  String bodyType, String body, String group, List<String> tags,
                  int timeoutMs, int retries, boolean enabled, ModelExtra extra) {
        // 参数列表序列化成 JSON，供落库
        String paramsJson() { return json(params); }
        // 标签用逗号拼成字符串，供落库
        String tagsText() { return String.join(",", tags); }
        // 扩展配置转 Map 再序列化
        String extraJson() { return json(extra.toMap()); }

        // 统一的序列化入口，失败即抛业务异常（配置存不下就没必要继续）
        private String json(Object value) {
            try {
                return MAPPER.writeValueAsString(value);
            } catch (Exception e) {
                throw new BizException("配置序列化失败");
            }
        }
    }

    /**
     * 模型 API 扩展信息（v2.6）。旧配置没有该字段时按通用 HTTP 处理，行为不变。
     * 其中上下文窗口、工具轮数与图片输入仅作为模型能力记录；API 格式与完整 URL
     * 会影响最终请求地址（OpenAI 格式自动补 /chat/completions）。
     */
    record ModelExtra(String apiFormat, boolean fullUrl, String modelId, String displayName,
                      String modelSeries, int contextTokens, int maxOutputTokens,
                      int toolRounds, boolean supportsImage) {

        // 默认值：通用格式、无模型信息
        static ModelExtra defaults() {
            return new ModelExtra("generic", false, "", "", "default", 0, 0, 0, false);
        }

        /** 从页面/接口传入的 extra 对象解析并校验；未知字段忽略。 */
        static ModelExtra from(Object raw) {
            if (raw == null) return defaults(); // 没传就用默认值
            if (raw instanceof String text) {
                if (text.isBlank()) return defaults(); // 空串按未传处理
                raw = parseObject(text); // 从库里读出来的是 JSON 字符串，先解析
                if (raw == null) return defaults(); // 解析失败也回退默认
            }
            if (!(raw instanceof Map<?, ?> map)) throw new BizException("模型扩展配置（extra）格式不正确"); // 结构不对直接拒绝

            String apiFormat = str(map.get("apiFormat")).toLowerCase(Locale.ROOT); // API 格式
            if (apiFormat.isEmpty()) apiFormat = "generic"; // 缺省通用格式
            if (!API_FORMATS.contains(apiFormat)) {
                throw new BizException("API 格式不合法：" + apiFormat + "，可选 openai/generic"); // 白名单校验
            }
            boolean fullUrl = boolVal(map.get("fullUrl"), false); // 是否把地址当作完整 URL 直接使用

            String modelId = str(map.get("modelId")).trim(); // 模型 ID
            if (modelId.length() > 100) throw new BizException("模型 ID 不能超过 100 字"); // 长度限制
            if ("openai".equals(apiFormat) && modelId.isEmpty()) {
                throw new BizException("OpenAI 格式需填写模型 ID"); // OpenAI 格式必须有模型名
            }
            String displayName = str(map.get("displayName")).trim(); // 展示名称
            if (displayName.length() > 64) throw new BizException("模型展示名称不能超过 64 字"); // 长度限制

            String modelSeries = str(map.get("modelSeries")).toLowerCase(Locale.ROOT); // 模型系列
            if (modelSeries.isEmpty()) modelSeries = "default"; // 缺省值
            if (!MODEL_SERIES.contains(modelSeries)) {
                throw new BizException("模型系列不合法：" + modelSeries); // 白名单校验
            }
            int contextTokens = tokenValue(map.get("contextTokens"), 0, MAX_CONTEXT_TOKENS, "上下文窗口"); // 支持 128k 这类简写
            int maxOutputTokens = tokenValue(map.get("maxOutputTokens"), 0, MAX_OUTPUT_TOKENS, "输出 Token");
            int defaultRounds = "openai".equals(apiFormat) ? 500 : 0; // OpenAI 格式默认允许较多工具轮次
            int toolRounds = clamp(intVal(map.get("toolRounds"), defaultRounds), 0, MAX_TOOL_ROUNDS); // 钳制到合法区间
            boolean supportsImage = boolVal(map.get("supportsImage"), false); // 是否支持图片

            return new ModelExtra(apiFormat, fullUrl, modelId, displayName, modelSeries,
                    contextTokens, maxOutputTokens, toolRounds, supportsImage); // 组装不可变对象
        }

        // 转成 Map，供序列化落库与前端回显
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("apiFormat", apiFormat); // API 格式
            m.put("fullUrl", fullUrl); // 是否完整 URL
            m.put("modelId", modelId); // 模型 ID
            m.put("displayName", displayName); // 展示名称
            m.put("modelSeries", modelSeries); // 模型系列
            m.put("contextTokens", contextTokens); // 上下文窗口
            m.put("maxOutputTokens", maxOutputTokens); // 输出上限
            m.put("toolRounds", toolRounds); // 工具轮数
            m.put("supportsImage", supportsImage); // 是否支持图片
            return m;
        }

        /** OpenAI 格式且未勾选「完整 URL」时，自动补 /chat/completions。 */
        String resolveUrl(String url) {
            if (!"openai".equals(apiFormat) || fullUrl) return url; // 通用格式或用户自己给了完整地址：不改
            String base = url.endsWith("/") ? url.substring(0, url.length() - 1) : url; // 去掉末尾斜杠
            if (base.endsWith("/chat/completions")) return base; // 已经带了端点：不重复拼
            return base + "/chat/completions"; // 否则补上标准端点
        }

        // 解析 Token 数量：支持 128k、1M 这类简写，并限制在 [0, max]
        private static int tokenValue(Object raw, int def, int max, String label) {
            if (raw == null) return def; // 未填用默认值
            if (raw instanceof Number number) return clamp(number.intValue(), 0, max); // 数字直接钳制
            String text = str(raw).trim().toLowerCase(Locale.ROOT); // 字符串转小写便于识别后缀
            if (text.isEmpty()) return def; // 空串用默认值
            int multiplier = 1; // 倍数，k 为千、m 为百万
            if (text.endsWith("k")) {
                multiplier = 1000; // 千
                text = text.substring(0, text.length() - 1).trim(); // 去掉后缀
            } else if (text.endsWith("m")) {
                multiplier = 1_000_000; // 百万
                text = text.substring(0, text.length() - 1).trim(); // 去掉后缀
            }
            try {
                double value = Double.parseDouble(text); // 允许小数，如 1.5m
                if (value < 0) throw new NumberFormatException(); // 负数不接受
                return (int) Math.min(max, Math.round(value * multiplier)); // 乘倍数后四舍五入并封顶
            } catch (NumberFormatException e) {
                throw new BizException(label + "需填写数字，可使用 128k / 1M 简写"); // 提示可用的写法
            }
        }
    }

    // 静态工具用的 ObjectMapper（record 内部静态方法无法访问实例字段）
    private static final ObjectMapper MAPPER = new ObjectMapper();

    // 把请求 payload 规整成合法配置，任一字段不合法都抛业务异常
    private Config normalize(Map<String, Object> payload, UserApiConfigDao.Row existing) {
        String name = str(payload.get("name")); // 配置名称
        if (name.isEmpty()) throw new BizException("API 名称不能为空"); // 必填
        if (name.length() > 60) throw new BizException("API 名称不能超过 60 字"); // 与库字段长度对齐

        String method = str(payload.get("method")).toUpperCase(Locale.ROOT); // 方法统一大写
        if (method.isEmpty()) method = "GET"; // 缺省 GET
        if (!METHODS.contains(method)) {
            throw new BizException("请求方法不合法：" + method + "，可选 GET/POST/PUT/PATCH/DELETE/HEAD/OPTIONS"); // 白名单校验
        }

        String url = str(payload.get("url")); // 接口地址
        validateUrl(url); // 地址合法性校验

        List<Map<String, Object>> headers = normalizeHeaders(payload.get("headers"), existing); // 规整请求头（含敏感值复用）
        List<Map<String, Object>> params = normalizeParams(payload.get("params")); // 规整查询参数

        String bodyType = str(payload.get("bodyType")).toLowerCase(Locale.ROOT); // 请求体类型
        if (bodyType.isEmpty()) bodyType = "none"; // 缺省不带体
        if (!BODY_TYPES.contains(bodyType)) {
            throw new BizException("请求体类型不合法：" + bodyType + "，可选 none/json/form/text"); // 白名单校验
        }
        String body = normalizeBody(bodyType, str(payload.get("body"))); // 按类型校验并规整请求体

        String group = str(payload.get("group")); // 分组名
        if (group.isEmpty()) group = "默认分组"; // 缺省分组
        if (group.length() > 40) throw new BizException("分组名称不能超过 40 字"); // 长度限制

        List<String> tags = normalizeTags(payload.get("tags")); // 规整标签（去重、限长）

        int timeoutMs = clamp(intVal(payload.get("timeoutMs"), DEFAULT_TIMEOUT_MS),
                MIN_TIMEOUT_MS, MAX_TIMEOUT_MS); // 超时钳制到 1~60 秒
        int retries = clamp(intVal(payload.get("retries"), 0), 0, MAX_RETRIES); // 重试次数钳制到 0~3
        boolean enabled = boolVal(payload.get("enabled"), true); // 是否启用，缺省启用
        ModelExtra extra = normalizeExtra(payload.get("extra"), existing); // 模型扩展配置（编辑时缺省沿用原值）
        body = applyModelToBody(extra, body); // 把请求体里的模型占位符替换成真实模型 ID

        return new Config(name, method, url, headers, params, bodyType, body, group, tags,
                timeoutMs, retries, enabled, extra); // 返回规整后的不可变配置
    }

    /** OpenAI 格式兜底：请求体仍带占位符时替换为真实模型 ID，避免把占位符发给网关。 */
    private static String applyModelToBody(ModelExtra extra, String body) {
        if (body == null || body.isEmpty() || !"openai".equals(extra.apiFormat())) return body; // 只有 OpenAI 格式且非空请求体才处理
        if (!body.contains("在此填写模型 ID")) return body; // 没有占位符则无需替换
        String modelId = extra.modelId(); // 取模型 ID
        if (modelId == null || modelId.isBlank()) {
            throw new BizException("OpenAI 格式缺少模型 ID，请先编辑配置填写模型 ID"); // 有占位符却没有模型 ID：无法继续
        }
        try {
            return body.replace("\"在此填写模型 ID\"", MAPPER.writeValueAsString(modelId)); // 用带引号的 JSON 字符串替换占位符，保证转义正确
        } catch (Exception e) {
            return body; // 序列化异常时保持原文，交由网关返回错误
        }
    }

    // 扩展配置的取值优先级：请求里传了就用请求里的，否则沿用库中原值
    private ModelExtra normalizeExtra(Object raw, UserApiConfigDao.Row existing) {
        Object value = raw; // 默认用请求值
        if (value == null && existing != null) value = existing.extraJson(); // 请求没传时用库里保存的 JSON 字符串
        return ModelExtra.from(value); // 统一解析与校验
    }

    /** 读取历史配置时容错：损坏或不符合当前约束的 extra 回退为通用格式，避免列表整体 500。 */
    private static ModelExtra storedExtra(String json) {
        try {
            return ModelExtra.from(parseObject(json)); // 正常解析
        } catch (BizException e) {
            return ModelExtra.defaults(); // 历史数据不合法时按默认配置展示
        }
    }

    // 地址校验：非空、限长、无空白、可解析、协议为 http(s)、有主机名
    private static void validateUrl(String url) {
        if (url.isEmpty()) throw new BizException("接口地址不能为空"); // 必填
        if (url.length() > 500) throw new BizException("接口地址不能超过 500 字"); // 与库字段长度对齐
        if (url.chars().anyMatch(Character::isWhitespace)) {
            throw new BizException("接口地址不能包含空格，请检查是否有多余字符"); // 常见的手输错误
        }
        URI uri; // 解析结果
        try {
            uri = new URI(url); // 交给 JDK 解析
        } catch (URISyntaxException e) {
            throw new BizException("接口地址格式不正确，例如 https://api.example.com/v1"); // 语法错误
        }
        String scheme = uri.getScheme(); // 协议部分
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw new BizException("接口地址必须以 http:// 或 https:// 开头"); // 只允许 http/https
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new BizException("接口地址缺少主机名，例如 https://api.example.com/v1"); // 形如 http:// 缺少域名
        }
    }

    // 规整请求头：逐条校验名称与值，并处理「沿用已保存敏感值」的情形
    private List<Map<String, Object>> normalizeHeaders(Object raw, UserApiConfigDao.Row existing) {
        List<Map<String, Object>> source = asList(raw); // 请求里传的请求头
        Map<String, String> stored = new LinkedHashMap<>(); // 已保存的请求头（解密后），键为头名
        if (existing != null) {
            for (Map<String, Object> h : parseJson(existing.headersJson())) {
                stored.put(str(h.get("name")), cipher.decrypt(str(h.get("value")))); // 解密得到明文用于复用
            }
        }
        List<Map<String, Object>> out = new ArrayList<>(); // 规整后的请求头
        for (Map<String, Object> item : source) {
            String headerName = str(item.get("name")); // 头名
            String value = str(item.get("value")); // 头值（敏感头这里可能是掩码）
            boolean keep = boolVal(item.get("keep"), false); // 前端标记「沿用原值」
            if (keep) {
                if (!stored.containsKey(headerName)) {
                    throw new BizException("请求头 " + (headerName.isEmpty() ? "" : headerName + " ")
                            + "的值需重新填写（原值仅保存过密文，无法回显）"); // 库里没有可复用的原值
                }
                value = stored.get(headerName); // 用库里的明文覆盖掩码
            }
            if (headerName.isEmpty() && value.isEmpty()) continue; // 完全空白的行直接忽略
            if (headerName.isEmpty()) throw new BizException("请求头名称不能为空"); // 有值无名称
            if (!HEADER_NAME.matcher(headerName).matches()) {
                throw new BizException("请求头名称不合法：" + headerName + "（仅允许字母、数字与连字符）"); // 名称字符集限制
            }
            if (UserApiInvokeService.UNSAFE_HEADERS.contains(headerName.toLowerCase(Locale.ROOT))) {
                throw new BizException("请求头 " + headerName + " 由系统管理，不能手工设置"); // 禁止覆盖底层托管的头
            }
            if (value.length() > 500) throw new BizException("请求头 " + headerName + " 的值不能超过 500 字"); // 值长度限制
            if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
                throw new BizException("请求头 " + headerName + " 的值不能包含换行"); // 防请求头注入
            }
            if (out.size() >= MAX_HEADERS) throw new BizException("请求头最多 " + MAX_HEADERS + " 个"); // 数量上限
            Map<String, Object> row = new LinkedHashMap<>(); // 单条请求头
            row.put("name", headerName); // 头名
            row.put("value", value); // 头值（此时已是明文）
            row.put("enabled", boolVal(item.get("enabled"), true)); // 是否启用，缺省启用
            out.add(row); // 加入结果
        }
        return out; // 返回规整后的请求头
    }

    // 规整查询参数：校验名称、类型与取值，并做类型转换校验
    private List<Map<String, Object>> normalizeParams(Object raw) {
        List<Map<String, Object>> source = asList(raw); // 请求里传的参数
        List<Map<String, Object>> out = new ArrayList<>(); // 规整后的参数
        for (Map<String, Object> item : source) {
            String paramName = str(item.get("name")); // 参数名
            String value = str(item.get("value")); // 当前值
            String defaultValue = str(item.get("defaultValue")); // 默认值，当前值空时使用
            if (paramName.isEmpty() && value.isEmpty() && defaultValue.isEmpty()) continue; // 三个都空：忽略该行
            if (out.size() >= MAX_PARAMS) throw new BizException("请求参数最多 " + MAX_PARAMS + " 个"); // 数量上限
            if (!PARAM_NAME.matcher(paramName).matches()) {
                throw new BizException("参数名不合法：" + paramName + "（仅允许字母、数字、下划线、点、中划线）"); // 名称字符集
            }
            String type = str(item.get("type")).toLowerCase(Locale.ROOT); // 声明类型
            if (type.isEmpty()) type = "string"; // 缺省按字符串
            if (!PARAM_TYPES.contains(type)) {
                throw new BizException("参数 " + paramName + " 的类型不合法：" + type + "，可选 string/number/boolean/array/object"); // 白名单
            }
            if (value.length() > 1000 || defaultValue.length() > 1000) {
                throw new BizException("参数 " + paramName + " 的值不能超过 1000 字"); // 长度限制
            }
            String effective = value.isEmpty() ? defaultValue : value; // 实际生效的值
            coerce(paramName, type, effective); // 只做类型校验，不改变存储值
            Map<String, Object> row = new LinkedHashMap<>(); // 单条参数
            row.put("name", paramName); // 参数名
            row.put("value", value); // 用户填写的值
            row.put("defaultValue", defaultValue); // 默认值
            row.put("type", type); // 类型
            row.put("enabled", boolVal(item.get("enabled"), true)); // 是否参与拼接
            row.put("description", str(item.get("description"))); // 说明文字，前端展示用
            out.add(row); // 加入结果
        }
        return out; // 返回规整后的参数
    }

    /** 按声明类型校验并返回参与拼接的字符串值。 */
    private String coerce(String paramName, String type, String value) {
        if (value == null || value.isEmpty()) return ""; // 空值不校验
        switch (type) {
            case "number" -> {
                try {
                    Double.parseDouble(value); // 能解析成数字即通过
                } catch (NumberFormatException e) {
                    throw new BizException("参数 " + paramName + " 的类型为 number，值必须是数字"); // 类型不符
                }
            }
            case "boolean" -> {
                if (!"true".equalsIgnoreCase(value) && !"false".equalsIgnoreCase(value)) {
                    throw new BizException("参数 " + paramName + " 的类型为 boolean，值只能是 true 或 false"); // 只接受真假值
                }
            }
            case "array", "object" -> {
                try {
                    JsonNode node = mapper.readTree(value); // 解析 JSON
                    boolean ok = "array".equals(type) ? node.isArray() : node.isObject(); // 数组类型要求数组，对象类型要求对象
                    if (!ok) throw new BizException("参数 " + paramName + " 的类型为 " + type + "，值必须是合法 JSON " + type); // 结构不符
                } catch (BizException e) {
                    throw e; // 保留业务提示
                } catch (Exception e) {
                    throw new BizException("参数 " + paramName + " 的值不是合法 JSON"); // 解析失败
                }
            }
            default -> {
                // string：原样参与拼接
            }
        }
        return value; // 校验通过返回原字符串，查询参数最终都是字符串形式
    }

    // 规整请求体：none 清空；json 校验语法；form 转成 URL 编码的键值对；text 原样
    private String normalizeBody(String bodyType, String body) {
        if ("none".equals(bodyType)) return ""; // 不带体
        if (body.length() > MAX_BODY_LENGTH) throw new BizException("请求体不能超过 " + MAX_BODY_LENGTH + " 字"); // 长度限制
        if ("json".equals(bodyType) && !body.isBlank()) {
            try {
                mapper.readTree(body); // 只校验能否解析，不改动用户原文
            } catch (Exception e) {
                throw new BizException("请求体不是合法 JSON，请检查引号与括号是否成对"); // 常见的手写 JSON 错误
            }
        }
        if ("form".equals(bodyType) && !body.isBlank()) {
            StringBuilder sb = new StringBuilder(); // 拼装最终的 a=1&b=2
            for (String line : body.split("\\r?\\n")) { // 按行解析 key=value
                String text = line.trim(); // 去两端空白
                if (text.isEmpty() || text.startsWith("#")) continue; // 空行与注释行跳过
                int eq = text.indexOf('='); // 找等号位置
                if (eq <= 0) throw new BizException("表单请求体每行需为 key=value 形式：" + text); // 没有键或没有等号
                if (sb.length() > 0) sb.append('&'); // 键值对之间用 & 分隔
                sb.append(URLEncoder.encode(text.substring(0, eq).trim(), StandardCharsets.UTF_8))
                        .append('=')
                        .append(URLEncoder.encode(text.substring(eq + 1).trim(), StandardCharsets.UTF_8)); // 键值都做 URL 编码
            }
            return sb.toString(); // 返回编码后的表单串
        }
        return body; // 其余情况原样返回
    }

    // 规整标签：兼容数组与逗号串两种写法，去空去重并限制数量与长度
    private List<String> normalizeTags(Object raw) {
        List<String> rawTags; // 原始标签集合
        if (raw instanceof List<?> list) {
            rawTags = list.stream().map(UserApiConfigService::str).toList(); // 数组：逐项转字符串
        } else {
            String text = str(raw); // 非数组：按逗号拆分
            rawTags = List.of(text.split("[,，]")); // 中英文逗号都支持
        }
        LinkedHashSet<String> unique = new LinkedHashSet<>(); // 去重且保留顺序
        for (String t : rawTags) {
            String tag = t.trim(); // 去空白
            if (tag.isEmpty()) continue; // 空标签跳过
            if (tag.length() > 20) throw new BizException("标签不能超过 20 字：" + tag); // 单个标签长度限制
            unique.add(tag); // 加入集合
        }
        if (unique.size() > MAX_TAGS) throw new BizException("标签最多 " + MAX_TAGS + " 个"); // 数量上限
        String joined = String.join(",", unique); // 拼成落库用的逗号串
        if (joined.length() > 200) throw new BizException("标签总长度不能超过 200 字"); // 与库字段长度对齐
        return new ArrayList<>(unique); // 返回列表形式
    }

    /* ---------------- 调用参数组装 ---------------- */

    // 把配置组装成执行器需要的请求对象，overrides 可临时覆盖参数、请求头与请求体
    private UserApiInvokeService.Request buildRequest(Config c, Map<String, Object> overrides) {
        Map<String, String> headers = new LinkedHashMap<>(); // 实际发送的请求头
        for (Map<String, Object> h : c.headers()) {
            if (Boolean.TRUE.equals(h.get("enabled"))) {
                headers.put(str(h.get("name")), str(h.get("value"))); // 只取已启用的请求头
            }
        }
        Map<String, String> params = new LinkedHashMap<>(); // 实际拼接的查询参数
        for (Map<String, Object> p : c.params()) {
            if (!Boolean.TRUE.equals(p.get("enabled"))) continue; // 跳过已停用的参数
            String name = str(p.get("name")); // 参数名
            String value = str(p.get("value")); // 当前值
            if (value.isEmpty()) value = str(p.get("defaultValue")); // 当前值为空时用默认值
            String type = str(p.get("type")); // 声明类型
            if (type.isEmpty()) type = "string"; // 缺省字符串
            params.put(name, coerce(name, type, value)); // 再校验一次类型，防止历史数据绕过
        }

        String body = "none".equals(c.bodyType()) ? null : c.body(); // 不带体时传 null，执行器会发无体请求

        if (overrides != null) {
            Object oh = overrides.get("headers"); // 覆盖请求头
            if (oh instanceof Map<?, ?> map) {
                map.forEach((k, v) -> {
                    String key = String.valueOf(k).trim(); // 头名去空白
                    if (!key.isEmpty()) headers.put(key, v == null ? "" : String.valueOf(v)); // null 值转空串
                });
            }
            Object op = overrides.get("params"); // 覆盖查询参数
            if (op instanceof Map<?, ?> map) {
                map.forEach((k, v) -> {
                    String key = String.valueOf(k).trim(); // 参数名去空白
                    if (!key.isEmpty()) params.put(key, v == null ? "" : String.valueOf(v)); // null 值转空串
                });
            }
            if (overrides.get("body") != null) {
                body = String.valueOf(overrides.get("body")); // 覆盖请求体
            }
        }

        boolean hasContentType = headers.keySet().stream().anyMatch(k -> k.equalsIgnoreCase("Content-Type")); // 用户是否自己设置了内容类型
        body = applyModelToBody(c.extra(), body); // 覆盖后的请求体也可能含模型占位符，需要再次替换
        if (body != null && !hasContentType) {
            switch (c.bodyType()) { // 按请求体类型补默认 Content-Type
                case "json" -> headers.put("Content-Type", "application/json; charset=UTF-8"); // JSON 体
                case "form" -> headers.put("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8"); // 表单体
                default -> headers.put("Content-Type", "text/plain; charset=UTF-8"); // 纯文本体
            }
        }
        boolean hasAccept = headers.keySet().stream().anyMatch(k -> k.equalsIgnoreCase("Accept")); // 用户是否指定了 Accept
        if (!hasAccept) headers.put("Accept", "application/json, */*"); // 未指定时给一个宽松的默认值

        return new UserApiInvokeService.Request(c.method(), c.extra().resolveUrl(c.url()), params, headers, body,
                c.timeoutMs(), c.retries()); // 最终地址可能被 OpenAI 格式补全
    }

    // 从库记录还原成 Config：请求头需要解密，标签需要拆分，扩展配置需要容错解析
    private Config fromRow(UserApiConfigDao.Row row) {
        return new Config(row.name(), row.method(), row.url(),
                parseJson(row.headersJson()).stream().map(this::decryptHeader).toList(), // 逐个头解密
                parseJson(row.paramsJson()), // 参数是明文 JSON
                row.bodyType(), row.bodyJson() == null ? "" : row.bodyJson(),
                row.groupName(), splitTags(row.tags()), // 标签串拆成列表
                row.timeoutMs(), row.retries(), row.enabled(),
                storedExtra(row.extraJson())); // 扩展配置容错解析
    }

    // 解析请求头/参数列表 JSON，异常时返回空列表（不让脏数据拖垮整个接口）
    private List<Map<String, Object>> parseJson(String json) {
        if (json == null || json.isBlank()) return List.of(); // 空值返回空列表
        try {
            return mapper.readValue(json, ROW_LIST); // 按列表类型反序列化
        } catch (Exception e) {
            return List.of(); // 解析失败也按空处理
        }
    }

    // 解析单个 JSON 对象，失败返回 null
    private static Map<String, Object> parseObject(String json) {
        if (json == null || json.isBlank()) return null; // 空值返回 null
        try {
            return MAPPER.readValue(json, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            return null; // 解析失败返回 null，由调用方决定兜底策略
        }
    }

    /* ---------------- 请求头加解密 ---------------- */

    /** 落库前把请求头值加密：非空、未加密的值统一转成 {@code enc:v1:} 密文。 */
    private String secureHeadersJson(List<Map<String, Object>> headers) {
        List<Map<String, Object>> out = new ArrayList<>(); // 加密后的请求头
        for (Map<String, Object> h : headers) {
            Map<String, Object> row = new LinkedHashMap<>(h); // 复制一份，避免修改调用方的对象
            String value = str(h.get("value")); // 原值
            if (!value.isEmpty() && !AiKeyCipher.isEncrypted(value)) row.put("value", cipher.encrypt(value)); // 只加密明文，已加密的不重复加密（保证幂等）
            out.add(row); // 加入结果
        }
        try {
            return mapper.writeValueAsString(out); // 序列化成落库用的 JSON
        } catch (Exception e) {
            throw new BizException("配置序列化失败"); // 序列化失败属于内部错误
        }
    }

    // 解密单个请求头，返回复制后的小对象
    private Map<String, Object> decryptHeader(Map<String, Object> h) {
        Map<String, Object> row = new LinkedHashMap<>(h); // 复制，避免改到原对象
        row.put("value", cipher.decrypt(str(h.get("value")))); // 用明文覆盖密文
        return row; // 返回新对象
    }

    /** 回显结构：敏感头只给掩码，其余头解密后原样返回，附带 masked/hasValue 供前端判断。 */
    private List<Map<String, Object>> displayHeaders(String headersJson) {
        List<Map<String, Object>> out = new ArrayList<>(); // 回显用的请求头
        for (Map<String, Object> h : parseJson(headersJson)) { // 遍历库中请求头
            Map<String, Object> row = new LinkedHashMap<>(); // 单条回显对象
            String name = str(h.get("name")); // 头名
            String plain = cipher.decrypt(str(h.get("value"))); // 解密得到明文（仅用于判断与打码）
            boolean sensitive = UserApiInvokeService.isSensitiveHeader(name); // 是否敏感头
            row.put("name", name); // 头名
            row.put("value", sensitive ? UserApiInvokeService.mask(plain) : plain); // 敏感头只给掩码，其余给明文
            row.put("masked", sensitive && !plain.isEmpty()); // 是否处于掩码状态
            row.put("hasValue", !plain.isEmpty()); // 是否已有值，前端据此显示「已保存」提示
            row.put("enabled", boolVal(h.get("enabled"), true)); // 是否启用
            out.add(row); // 加入结果
        }
        return out; // 返回给前端
    }

    /* ---------------- 输出结构 ---------------- */

    // 库记录转前端结构
    Map<String, Object> toClient(UserApiConfigDao.Row row) {
        Map<String, Object> m = new LinkedHashMap<>(); // 保证字段顺序稳定
        m.put("id", String.valueOf(row.id())); // 主键转字符串，避免前端精度问题
        m.put("name", row.name()); // 配置名称
        m.put("method", row.method()); // HTTP 方法
        m.put("url", row.url()); // 接口地址
        m.put("headers", displayHeaders(row.headersJson())); // 请求头（敏感值已打码）
        m.put("params", parseJson(row.paramsJson())); // 查询参数
        m.put("bodyType", row.bodyType()); // 请求体类型
        m.put("body", row.bodyJson() == null ? "" : row.bodyJson()); // 请求体内容
        m.put("group", row.groupName()); // 分组名
        m.put("tags", splitTags(row.tags())); // 标签列表
        m.put("timeoutMs", row.timeoutMs()); // 超时毫秒
        m.put("retries", row.retries()); // 重试次数
        m.put("enabled", row.enabled()); // 是否启用
        m.put("extra", storedExtra(row.extraJson()).toMap()); // 模型扩展配置（容错解析）
        m.put("createdAt", row.createdAt()); // 创建时间
        m.put("updatedAt", row.updatedAt()); // 更新时间
        return m; // 返回给控制器
    }

    // 把逗号串拆成标签列表
    private static List<String> splitTags(String tags) {
        if (tags == null || tags.isBlank()) return List.of(); // 空值返回空列表
        List<String> out = new ArrayList<>(); // 拆分结果
        for (String t : tags.split(",")) {
            String tag = t.trim(); // 去空白
            if (!tag.isEmpty()) out.add(tag); // 丢空项
        }
        return out; // 返回标签列表
    }

    // 汇总该用户所有配置的标签并去重，供前端筛选下拉
    private static List<String> collectTags(List<String> rawTags) {
        LinkedHashSet<String> set = new LinkedHashSet<>(); // 去重且保留出现顺序
        rawTags.forEach(t -> set.addAll(splitTags(t))); // 逐行拆分后合并
        return new ArrayList<>(set); // 转成列表返回
    }

    // 生成不重复的副本名称：先试「X 副本」，再试「X 副本(2)」「X 副本(3)」…
    private String uniqueCopyName(long userId, String base) {
        String candidate = base + " 副本"; // 首选名称
        if (candidate.length() > 60) candidate = base.substring(0, Math.min(base.length(), 56)) + " 副本"; // 超长时先截断原名
        if (dao.countByName(userId, candidate) == 0) return candidate; // 不重名直接用
        for (int i = 2; i < 100; i++) {
            String suffix = " 副本(" + i + ")"; // 带编号的后缀
            String prefix = base.substring(0, Math.min(base.length(), 60 - suffix.length())); // 给后缀留出长度
            String name = prefix + suffix; // 拼接候选名
            if (dao.countByName(userId, name) == 0) return name; // 找到不重名的就返回
        }
        throw new BizException("复制失败：同名配置过多，请先整理已有配置"); // 尝试 100 次仍冲突
    }

    // 归属校验：配置必须存在且属于当前用户
    private UserApiConfigDao.Row requireOwn(long id, LoginUser me) {
        UserApiConfigDao.Row row = dao.findById(id)
                .orElseThrow(() -> new BizException("自定义 API 不存在")); // 不存在直接报错
        if (row.userId() != me.id()) throw new BizException("无权访问该配置"); // 存在但非本人：按越权拒绝
        return row; // 校验通过
    }

    // 把任意对象安全地当成「对象数组」使用，非数组或元素类型不符的一律丢弃
    private static List<Map<String, Object>> asList(Object raw) {
        if (raw instanceof List<?> list) {
            List<Map<String, Object>> out = new ArrayList<>(); // 规整后的列表
            for (Object o : list) {
                if (o instanceof Map<?, ?> map) {
                    Map<String, Object> item = new LinkedHashMap<>(); // 单个元素
                    map.forEach((k, v) -> item.put(String.valueOf(k), v)); // 键统一转成字符串
                    out.add(item); // 加入结果
                }
            }
            return out; // 返回规整后的列表
        }
        return List.of(); // 不是列表则返回空列表
    }

    // 解析配置 id：空串与字符串 "null" 都视为没有 id
    private static Long parseId(Object value) {
        if (value == null) return null; // 未传
        String text = String.valueOf(value).trim(); // 统一转字符串去空白
        if (text.isEmpty() || "null".equalsIgnoreCase(text)) return null; // 空串与 "null" 按未传处理
        try {
            return Long.parseLong(text); // 正常转为数字
        } catch (NumberFormatException e) {
            throw new BizException("配置 ID 格式不正确"); // 非数字说明参数被篡改
        }
    }

    // 取整数值，取不到时返回兜底值
    private static int intVal(Object value, int fallback) {
        if (value instanceof Number n) return n.intValue(); // 数字直接取值
        String text = str(value); // 其他类型转字符串
        if (text.isEmpty()) return fallback; // 空值用兜底
        try {
            return Integer.parseInt(text); // 字符串数字
        } catch (NumberFormatException e) {
            return fallback; // 解析失败用兜底，避免因一个配置项报错
        }
    }

    // 把数值钳制到 [min, max]
    private static int clamp(int value, int min, int max) {
        return Math.max(min, Math.min(max, value)); // 先与上界取小再与下界取大
    }

    // 取布尔值，兼容 true/1 与缺省值
    private static boolean boolVal(Object value, boolean fallback) {
        if (value instanceof Boolean b) return b; // 布尔直接返回
        String text = str(value); // 其他类型转字符串
        if (text.isEmpty()) return fallback; // 空值用兜底
        return "true".equalsIgnoreCase(text) || "1".equals(text); // 兼容前端传 1
    }

    // 任意对象转去空白字符串，null 视为空串
    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim(); // 统一处理 null 与两端空白
    }
}
