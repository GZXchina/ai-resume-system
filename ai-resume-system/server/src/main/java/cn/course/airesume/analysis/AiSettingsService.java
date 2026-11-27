package cn.course.airesume.analysis;

import cn.course.airesume.common.BizException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.sql.Timestamp;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * AI 模型设置（v1.7 模型切换 / v1.9 厂商选择与密钥配置）。
 *
 * <p>设计要点：
 * <ul>
 *   <li>配置存放在 sys_config：{@code ai.vendor} / {@code ai.endpoint} / {@code ai.api-key-enc} / {@code ai.model}；</li>
 *   <li>API-KEY 用 AES-GCM 加密后落库，读取时只在内存中解密，接口只返回掩码；</li>
 *   <li>未设置时回落到 application.yml，保持原有部署方式可用（历史数据零迁移）；</li>
 *   <li>保存前自动做连通性测试，失败可 force=true 强制保存；保存后写入运行期属性，下一次分析立即生效；</li>
 *   <li>模型清单由服务端代理网关 /models 获取，密钥不出后端；清单缓存 10 分钟。</li>
 * </ul>
 */
@Service // 管理端「AI 模型设置」页唯一的业务入口
public class AiSettingsService {
    private static final Logger log = LoggerFactory.getLogger(AiSettingsService.class); // 配置加载/迁移/保存的审计日志

    private static final String KEY_MODEL = "ai.model"; // sys_config 主键：默认模型
    private static final String KEY_VENDOR = "ai.vendor"; // sys_config 主键：厂商 id
    private static final String KEY_ENDPOINT = "ai.endpoint"; // sys_config 主键：接口地址
    private static final String KEY_API_KEY = "ai.api-key-enc"; // sys_config 主键：加密后的密钥（后缀 -enc 提醒是密文）

    private static final String MODEL_PATTERN = "^[A-Za-z0-9][A-Za-z0-9:._/-]{1,79}$"; // 模型 ID 白名单：首字符字母数字，总长 2~80
    private static final int MAX_ENDPOINT_LENGTH = 300; // 地址长度上限，防止塞入超长串
    private static final int MAX_KEY_LENGTH = 200; // 密钥长度上限
    private static final long CACHE_TTL_MILLIS = 10 * 60_000L; // 模型清单缓存 10 分钟

    // 建表兜底：即便没跑迁移脚本，启动时也能保证 sys_config 存在（IF NOT EXISTS 不会覆盖已有表）
    private static final String CREATE_SQL = """
            CREATE TABLE IF NOT EXISTS sys_config (
              config_key   VARCHAR(64)  NOT NULL,
              config_value VARCHAR(500) NOT NULL,
              updated_at   DATETIME     NOT NULL,
              PRIMARY KEY (config_key)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci""";

    private final JdbcTemplate jdbc; // 读写 sys_config
    private final AiProperties props; // 运行期配置：保存后写回这里，下次分析立即生效
    private final ObjectMapper objectMapper; // 解析网关返回的模型列表
    private final AiKeyCipher cipher; // 密钥加解密
    private final HttpClient http; // 连通性测试与模型清单请求共用

    private volatile List<Map<String, Object>> modelCache; // 缓存的模型清单（volatile：多线程可见，无需加锁）
    private volatile long modelCacheAt; // 缓存写入时间戳（毫秒）
    private volatile String cacheNote = ""; // 缓存附带的提示（如「网关不可用，返回的是旧清单」）

    // 构造器注入：HTTP 客户端建连超时 8 秒（比分析调用的 10 秒更短，设置页要快速给反馈）
    public AiSettingsService(JdbcTemplate jdbc, AiProperties props, ObjectMapper objectMapper, AiKeyCipher cipher) {
        this.jdbc = jdbc; // 保存 JDBC 模板
        this.props = props; // 保存运行期配置
        this.objectMapper = objectMapper; // 保存 JSON 解析器
        this.cipher = cipher; // 保存密钥加解密器
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1) // 与 AiClient 保持一致：兼容不支持 h2c 的网关
                .connectTimeout(Duration.ofSeconds(8)) // 建连超时
                .build();
    }

    // 启动流程：建表 → 读出四项配置 → 写入运行期属性 → 补写厂商（历史数据迁移）
    @PostConstruct
    void init() {
        try {
            jdbc.execute(CREATE_SQL); // 表不存在时创建
        } catch (Exception e) {
            log.error("AI 设置表初始化失败，将使用配置文件：{}", e.getMessage()); // 建表失败不阻断启动，后续全走配置文件
            return; // 直接结束初始化
        }
        try {
            String vendor = read(KEY_VENDOR); // 厂商 id
            String endpoint = read(KEY_ENDPOINT); // 接口地址
            String encrypted = read(KEY_API_KEY); // 加密后的密钥
            String model = read(KEY_MODEL); // 默认模型

            if (notBlank(vendor)) props.setRuntimeVendor(vendor.trim()); // 库里有值才覆盖配置
            if (notBlank(endpoint)) props.setRuntimeEndpoint(endpoint.trim()); // 同上
            if (notBlank(model)) props.setRuntimeModel(model.trim()); // 同上
            if (notBlank(encrypted)) { // 有密文才尝试解密
                String plain = cipher.decrypt(encrypted); // 解密（失败会返回空串）
                if (notBlank(plain)) {
                    props.setRuntimeApiKey(plain); // 解密成功：明文只放内存
                } else {
                    log.warn("sys_config 中的 API-KEY 解密失败，已忽略并回落到环境变量密钥"); // 换机器/换密钥文件时会走到这里
                }
            }

            // 历史数据迁移：早期版本只写了 ai.model，没有 ai.vendor。
            // 这里按生效地址反查预置厂商并补写，保证升级后配置页能正确回显厂商。
            if (!notBlank(props.getRuntimeVendor())) { // 库里没有厂商字段
                String detected = AiVendor.detectByEndpoint(props.resolveEndpoint()); // 用地址反查厂商
                props.setRuntimeVendor(detected); // 先写内存，页面立刻能显示
                writeQuietly(KEY_VENDOR, detected); // 再尽力写库（失败只告警）
            }

            log.info("AI 配置已加载：vendor={}, endpoint={}, model={}, keySource={}",
                    props.resolveVendor(), props.resolveEndpoint(), props.resolveModel(), keySource()); // 启动时打印生效配置，便于排查
        } catch (Exception e) {
            log.error("读取管理端 AI 配置失败，将使用配置文件：{}", e.getMessage()); // 读库异常：退回配置文件，不阻断启动
        }
    }

    /** 当前设置（不含明文密钥）。 */
    public Map<String, Object> settings() {
        AiVendor vendor = AiVendor.find(props.resolveVendor()); // 当前厂商元数据（可能为 null）
        String endpoint = props.resolveEndpoint(); // 实际生效地址
        String effectiveKey = props.resolveApiKey(); // 实际生效密钥（仅用于判断是否配置、生成掩码）

        Map<String, Object> m = new LinkedHashMap<>(); // 输出对象，字段顺序固定
        m.put("model", props.resolveModel()); // 当前生效模型
        m.put("defaultModel", props.getModel()); // 配置文件里的默认模型（用于「恢复默认」提示）
        m.put("source", notBlank(props.getRuntimeModel()) ? "db" : "config"); // 当前模型来自数据库还是配置文件
        m.put("aiEnabled", props.isEnabled()); // 总开关状态
        m.put("aiUsable", props.isUsable()); // 能否真正调用（开关 + 地址 + 密钥）
        m.put("endpoint", endpoint == null ? "" : endpoint); // 地址空值兜底

        m.put("vendor", props.resolveVendor()); // 当前厂商 id
        m.put("vendorName", vendor == null ? "自定义 / 私有网关" : vendor.getName()); // 厂商展示名，未知时按自定义
        m.put("defaultEndpoint", vendor == null ? "" : vendor.getDefaultEndpoint()); // 厂商默认地址（前端「恢复默认」用）
        m.put("vendorDefaultModel", vendor == null ? "" : vendor.getDefaultModel()); // 厂商默认模型
        m.put("requiresCustomEndpoint", vendor == null || vendor.isRequiresCustomEndpoint()); // 是否必须手填地址
        m.put("apiKeyConfigured", notBlank(effectiveKey)); // 是否已配置密钥（布尔，供前端显示「已配置」）
        m.put("apiKeyMasked", AiKeyCipher.mask(effectiveKey)); // 掩码后的密钥，明文绝不出后端
        m.put("apiKeySource", keySource()); // 密钥来源：db / config / none
        return m; // 返回设置视图
    }

    /** 预置厂商清单（不含密钥），供配置页下拉使用。 */
    public List<Map<String, Object>> vendors() {
        return AiVendor.list(); // 直接透传注册表
    }

    /**
     * 保存厂商配置（v1.9）：厂商 + 接口地址 + API-KEY + 模型。
     *
     * <p>body 字段：vendor / endpoint / apiKey / model / clearApiKey / force / skipTest。
     * apiKey 留空表示保持原有密钥不变；clearApiKey=true 表示清除已存密钥并回落到环境变量。
     * 默认在保存前做一次连通性测试，force=true 可跳过（用于临时不可达但确认配置正确的场景）。
     */
    public Map<String, Object> updateSettings(Map<String, Object> body) {
        String vendorId = str(body.get("vendor")); // 前端传的厂商 id
        AiVendor vendor = vendorId.isBlank() // 没传则沿用当前厂商
                ? AiVendor.find(props.resolveVendor())
                : AiVendor.find(vendorId);
        if (vendor == null) { // 传了未知 id
            throw new BizException("未知的 AI 厂商：" + vendorId + "，请从预置列表中选择");
        }

        String endpoint = str(body.get("endpoint")).trim(); // 前端填的地址
        if (endpoint.isEmpty()) endpoint = vendor.getDefaultEndpoint(); // 留空用厂商默认地址
        if (endpoint.isEmpty()) { // 既没填、厂商也没默认值（Azure / 自定义）
            throw new BizException("请填写接口地址（" + vendor.getName() + " 没有内置默认地址）");
        }
        validateEndpoint(endpoint); // 格式校验：http/https + 主机名 + 无空白

        String model = str(body.get("model")).trim(); // 前端填的模型
        if (model.isEmpty()) model = vendor.getDefaultModel(); // 留空用厂商默认模型
        if (!model.isEmpty() && !model.matches(MODEL_PATTERN)) { // 非空才校验格式
            throw new BizException("模型 ID 格式不正确：仅允许字母、数字与 : . _ / - ，长度 2~80");
        }

        boolean clearKey = bool(body.get("clearApiKey")); // 是否「清除已存密钥」
        String typedKey = str(body.get("apiKey")).trim(); // 本次新填的密钥（可能为空）
        boolean keyChanged = false; // 是否本次改动了密钥（决定要不要写库/写内存）
        String effectiveKey; // 本次应当生效的密钥
        if (clearKey) {
            keyChanged = true; // 清除也算一次改动
            effectiveKey = notBlank(props.getApiKey()) ? props.getApiKey() : ""; // 清除后回落到配置文件/环境变量的密钥
        } else if (!typedKey.isEmpty()) { // 填了新密钥
            validateApiKey(vendor, typedKey); // 长度 + 无空白 + 厂商格式
            keyChanged = true;
            effectiveKey = typedKey; // 用新密钥做连通性测试
        } else {
            // 未填写：沿用已存密钥；若从未配置则用环境变量密钥
            effectiveKey = props.resolveApiKey();
        }

        Map<String, Object> test = null; // 连通性测试结果（跳测时为 null）
        if (!bool(body.get("force")) && !bool(body.get("skipTest"))) { // 默认必须测通才能保存
            test = probe(vendor, endpoint, effectiveKey); // GET /models 或地址可达性探测
            if (!Boolean.TRUE.equals(test.get("ok"))) { // 未通过则拦截，除非用户选择「仍然保存」
                throw new BizException("连通性测试未通过：" + test.get("message")
                        + "。请核对接口地址与 API-KEY 后重试，或确认无误后选择「仍然保存」。");
            }
        }

        save(KEY_VENDOR, vendor.getId()); // 落库：厂商 id
        save(KEY_ENDPOINT, endpoint); // 落库：实际地址（可能是厂商默认值，也存下来便于回显）
        if (model.isEmpty()) { // 模型为空表示「用配置默认」
            delete(KEY_MODEL); // 删掉库里的覆盖值，让 resolveModel 回落到配置文件
        } else {
            save(KEY_MODEL, model); // 保存模型覆盖值
        }
        if (keyChanged) { // 只有改动过密钥才动库里的密钥
            if (typedKey.isEmpty()) { // clearKey 或清空输入框
                delete(KEY_API_KEY); // 删除密文记录
            } else {
                save(KEY_API_KEY, cipher.encrypt(typedKey)); // 加密后落库，明文不落盘
            }
        }

        props.setRuntimeVendor(vendor.getId()); // 同步运行期属性：下一次分析立即用新配置
        props.setRuntimeEndpoint(endpoint); // 同步地址
        props.setRuntimeModel(model.isEmpty() ? null : model); // 空模型写 null，表示走配置文件默认
        if (keyChanged) props.setRuntimeApiKey(typedKey.isEmpty() ? null : typedKey); // 密钥同步（清空时置 null）

        invalidateModelCache(); // 配置变了，旧模型清单作废
        log.info("AI 厂商配置已更新：vendor={}, endpoint={}, model={}, keyChanged={}",
                vendor.getId(), endpoint, model, keyChanged); // 审计日志：不打印密钥

        Map<String, Object> out = settings(); // 返回最新设置，前端据此刷新表单
        if (test != null) out.put("test", test); // 附带测试结果（延迟、模型数等）
        return out;
    }

    /** 连通性测试（不落库）：使用入参，缺省时回落到当前生效配置。 */
    public Map<String, Object> testConnection(Map<String, Object> body) {
        String vendorId = str(body.get("vendor")); // 可选：前端当前选中的厂商
        AiVendor vendor = vendorId.isBlank() ? AiVendor.find(props.resolveVendor()) : AiVendor.find(vendorId); // 缺省用当前厂商
        if (vendor == null) {
            throw new BizException("未知的 AI 厂商：" + vendorId);
        }
        String endpoint = str(body.get("endpoint")).trim(); // 可选：前端填的地址
        if (endpoint.isEmpty()) { // 没填则用厂商默认地址，再退到当前生效地址
            endpoint = notBlank(vendor.getDefaultEndpoint()) ? vendor.getDefaultEndpoint() : str(props.resolveEndpoint());
        }
        if (endpoint.isEmpty()) {
            throw new BizException("请先填写接口地址"); // 连地址都没有就没法测
        }
        validateEndpoint(endpoint); // 先做格式校验，避免拿非法 URL 去建连

        String key = str(body.get("apiKey")).trim(); // 可选：前端填的密钥
        if (!key.isEmpty()) {
            validateApiKey(vendor, key); // 填了才校验格式
        } else {
            key = props.resolveApiKey(); // 没填则用已保存的密钥
        }
        return probe(vendor, endpoint, key); // 只探测不落库
    }

    /** 兼容旧接口：只切换模型，不影响厂商 / 地址 / 密钥。传空表示恢复配置文件默认值。 */
    public Map<String, Object> updateModel(String model) {
        String v = model == null ? "" : model.trim(); // null 归一为空串
        if (v.isEmpty()) { // 恢复默认
            delete(KEY_MODEL); // 删除覆盖值
            props.setRuntimeModel(null); // 运行期也置空
            invalidateModelCache(); // 模型变了，清单缓存作废（current 字段会变）
            log.info("已恢复默认模型：{}", props.resolveModel()); // 打印恢复后的模型
            return settings(); // 返回最新设置
        }
        if (!v.matches(MODEL_PATTERN)) { // 格式校验
            throw new BizException("模型 ID 格式不正确：仅允许字母、数字与 : . _ / - ，长度 2~80");
        }
        save(KEY_MODEL, v); // 落库
        props.setRuntimeModel(v); // 立即生效
        invalidateModelCache(); // 缓存作废
        log.info("分析模型已切换为：{}", v);
        return settings();
    }

    /** 网关可用模型清单；缓存 10 分钟，refresh=true 强制刷新。 */
    public Map<String, Object> models(boolean refresh) {
        long now = System.currentTimeMillis(); // 当前时间
        List<Map<String, Object>> cached = modelCache; // 读一次 volatile 缓存引用
        boolean fresh = cached != null && now - modelCacheAt < CACHE_TTL_MILLIS; // 是否在有效期内
        if (fresh && !refresh) { // 命中缓存且不要求刷新
            return payload(cached, false, cacheNote); // 直接返回，stale=false
        }
        try {
            List<Map<String, Object>> list = fetchModels(); // 真正请求网关 /models
            modelCache = list; // 写缓存
            modelCacheAt = now; // 记录时间
            cacheNote = ""; // 清空上一次的错误提示
            return payload(list, false, ""); // 返回新清单
        } catch (BizException e) {
            if (cached != null) { // 有旧清单：降级返回
                // 网关临时不可用：返回上次清单，前端标注可能过期
                return payload(cached, true, e.getMessage()); // stale=true + 原因，供前端显示「可能已过期」
            }
            throw e; // 连旧清单都没有：向上抛错
        }
    }

    /* ---------------- 内部实现 ---------------- */

    // 配置变更后清空模型清单缓存：否则下拉里还是旧厂商的模型
    private void invalidateModelCache() {
        modelCache = null;
        modelCacheAt = 0;
        cacheNote = "";
    }

    // 密钥来源判定：运行期（管理端保存）> 配置文件/环境变量 > 无
    private String keySource() {
        if (notBlank(props.getRuntimeApiKey())) return "db"; // 管理端保存过
        if (notBlank(props.getApiKey())) return "config"; // application.yml / 环境变量
        return "none"; // 没配
    }

    /** 合法接口地址：http/https + 主机名 + 无空白字符。 */
    private void validateEndpoint(String endpoint) {
        if (endpoint.length() > MAX_ENDPOINT_LENGTH) { // 长度上限
            throw new BizException("接口地址过长（最多 " + MAX_ENDPOINT_LENGTH + " 个字符）");
        }
        if (endpoint.chars().anyMatch(Character::isWhitespace)) { // 含空格/换行：多半是复制时带了空白
            throw new BizException("接口地址不能包含空格或换行");
        }
        try {
            URI uri = new URI(endpoint); // 用 URI 解析，语法错误会抛 URISyntaxException
            String scheme = uri.getScheme(); // 协议部分
            if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) { // 只允许 http/https
                throw new BizException("接口地址需以 http:// 或 https:// 开头");
            }
            if (uri.getHost() == null || uri.getHost().isBlank()) { // 必须有主机名
                throw new BizException("接口地址缺少主机名，例如 https://api.openai.com/v1");
            }
        } catch (URISyntaxException e) {
            throw new BizException("接口地址格式不正确：" + e.getReason()); // 把具体原因带出来，便于用户修正
        }
    }

    /** 密钥格式校验：只做「看起来像」的检查，真实有效性由连通性测试保证。 */
    private void validateApiKey(AiVendor vendor, String apiKey) {
        if (apiKey.length() > MAX_KEY_LENGTH) { // 长度上限
            throw new BizException("API-KEY 过长（最多 " + MAX_KEY_LENGTH + " 个字符）");
        }
        if (apiKey.chars().anyMatch(Character::isWhitespace)) { // 含空白字符直接拒绝
            throw new BizException("API-KEY 不能包含空格或换行");
        }
        if (!vendor.matchesKey(apiKey)) { // 厂商级正则校验
            throw new BizException(vendor.getName() + " 的 API-KEY 格式不符：" + vendor.getKeyHint()); // 提示里带上正确格式
        }
    }

    /** 连通性探测：优先 GET {endpoint}/models；不支持模型列表的厂商只探测地址可达性。 */
    private Map<String, Object> probe(AiVendor vendor, String endpoint, String apiKey) {
        Map<String, Object> r = new LinkedHashMap<>(); // 探测结果：ok / latencyMs / message / modelCount
        r.put("vendor", vendor.getId()); // 被测厂商
        r.put("vendorName", vendor.getName()); // 厂商展示名
        r.put("endpoint", endpoint); // 被测地址
        if (!notBlank(apiKey)) { // 没密钥没必要发请求
            r.put("ok", false);
            r.put("latencyMs", 0);
            r.put("message", "未配置 API-KEY，无法完成连通性测试");
            return r;
        }
        boolean probeModels = vendor.isProbeModels(); // 该厂商是否支持 GET /models
        String url = endpoint.replaceAll("/+$", "") + (probeModels ? "/models" : ""); // 拼接探测地址（去掉末尾斜杠）
        long start = System.currentTimeMillis(); // 计时起点，用于算延迟
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(10)) // 探测超时 10 秒，避免设置页长时间转圈
                    .header("Authorization", "Bearer " + apiKey) // 用待测密钥鉴权
                    .GET() // 探测只需要 GET
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString()); // 同步发送
            int code = res.statusCode(); // 响应码
            r.put("latencyMs", System.currentTimeMillis() - start); // 记录往返耗时
            if (probeModels && code / 100 == 2) { // 2xx 且支持列模型：读出数量作为「真通」的证据
                int count = countModels(res.body()); // 解析 data 数组长度
                r.put("ok", true);
                r.put("modelCount", count);
                r.put("message", count > 0 ? "连接成功，读取到 " + count + " 个可用模型" : "连接成功（模型列表为空）");
            } else if (code >= 500) { // 5xx：网关自身故障
                r.put("ok", false);
                r.put("message", "接口返回 HTTP " + code + detail(res.body()));
            } else if (!probeModels) { // 不支持列模型的厂商：只要能连上就认为可达
                r.put("ok", true);
                r.put("message", "地址可达（HTTP " + code + "）；该厂商不支持模型列表探测，已按可达处理");
            } else if (code == 404 || code == 405) { // 地址存在但没这个接口：也算可达
                r.put("ok", true);
                r.put("message", "地址可达（HTTP " + code + "），但该地址不提供模型列表；如密钥有误请以实际分析结果为准");
            } else { // 剩下多为 401/403：密钥无效
                r.put("ok", false);
                r.put("message", "接口返回 HTTP " + code + detail(res.body()) + "，请检查 API-KEY 是否有效");
            }
        } catch (HttpConnectTimeoutException | java.net.ConnectException
                 | java.net.UnknownHostException | java.net.NoRouteToHostException e) {
            r.put("ok", false);
            r.put("latencyMs", System.currentTimeMillis() - start);
            r.put("message", "无法连接 " + endpoint + "，请检查接口地址与网络"); // 典型原因：地址写错、断网、内网地址在公网不可达
        } catch (HttpTimeoutException e) {
            r.put("ok", false);
            r.put("latencyMs", System.currentTimeMillis() - start);
            r.put("message", "连接超时（超过 10 秒），服务可能不可达");
        } catch (Exception e) {
            r.put("ok", false);
            r.put("latencyMs", System.currentTimeMillis() - start);
            r.put("message", "连通性测试失败：" + e.getMessage()); // 其他异常统一兜底，保证方法一定有返回值
        }
        return r;
    }

    // 统计网关返回的模型数量：格式不符（不是 data 数组）时返回 0，不抛异常
    private int countModels(String body) {
        try {
            JsonNode data = objectMapper.readTree(body).path("data"); // OpenAI 规范：{ "data": [ ... ] }
            return data.isArray() ? data.size() : 0; // 是数组才取长度
        } catch (Exception e) {
            return 0;
        }
    }

    // 错误详情：把响应体压成单行并截断到 200 字符，避免撑爆设置页提示
    private String detail(String body) {
        if (body == null) return "";
        String s = body.replaceAll("\\s+", " ").trim();
        return s.isEmpty() ? "" : "：" + (s.length() > 200 ? s.substring(0, 200) : s); // 空响应不加冒号
    }

    // 统一的清单返回结构：models / count / stale / note / current
    private Map<String, Object> payload(List<Map<String, Object>> list, boolean stale, String note) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("models", list); // 模型数组
        m.put("count", list.size()); // 数量，前端可直接显示
        m.put("stale", stale); // true 表示这是降级返回的旧清单
        m.put("note", note == null ? "" : note); // 提示文案
        m.put("current", props.resolveModel()); // 当前生效模型，便于前端标记选中项
        return m;
    }

    // 真正请求网关 /models 并解析成前端可用的模型数组
    private List<Map<String, Object>> fetchModels() {
        if (!props.isUsable()) { // 没启用/没密钥：没必要发请求
            throw new BizException("AI 服务未启用或未配置密钥，无法读取模型列表");
        }
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(props.resolveEndpoint().replaceAll("/+$", "") + "/models")) // 拼 /models 路径
                .timeout(Duration.ofSeconds(12)) // 读超时略长于探测（模型列表可能较大）
                .header("Authorization", "Bearer " + props.resolveApiKey()) // 密钥只在后端使用
                .GET()
                .build();
        String body;
        try {
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (res.statusCode() / 100 != 2) { // 非 2xx 视为失败
                throw new BizException("AI 网关返回 HTTP " + res.statusCode() + "，无法读取模型列表");
            }
            body = res.body(); // 拿到响应体
        } catch (BizException e) {
            throw e; // 自己抛的别被下面兜住
        } catch (java.net.http.HttpConnectTimeoutException | java.net.ConnectException
                 | java.net.UnknownHostException e) {
            throw new BizException("无法连接 AI 网关，请检查网络或服务地址"); // 网络类错误统一文案
        } catch (Exception e) {
            throw new BizException("读取模型列表失败：" + e.getMessage());
        }
        try {
            JsonNode root = objectMapper.readTree(body); // 解析 JSON
            JsonNode data = root.path("data"); // 模型数组
            if (!data.isArray()) throw new BizException("AI 网关返回的模型列表格式不正确");
            List<Map<String, Object>> list = new ArrayList<>(); // 输出列表
            for (JsonNode n : data) { // 逐个模型字段映射
                String id = n.path("id").asText(""); // 模型 id 是必填项
                if (id.isBlank()) continue; // 没有 id 的条目跳过
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", id); // 下发给分析接口的取值
                m.put("name", n.path("name").asText(id)); // 展示名缺省用 id
                m.put("credits", n.path("credits").asText("")); // 积分倍率（网关自定义字段）
                m.put("description", n.path("description").asText("")); // 模型说明
                m.put("supportsImages", n.path("supports_images").asBoolean(false)); // 是否支持图片（OCR 相关）
                m.put("contextLength", n.path("context_length").asInt(0)); // 上下文长度
                m.put("isDefault", n.path("is_default").asBoolean(false)); // 网关默认模型标记
                list.add(m);
            }
            if (list.isEmpty()) throw new BizException("AI 网关未返回任何模型"); // 空清单按失败处理，避免前端下拉空白
            return list;
        } catch (BizException e) {
            throw e;
        } catch (Exception e) {
            throw new BizException("解析模型列表失败：" + e.getMessage());
        }
    }

    /* ---------------- sys_config 读写 ---------------- */

    // 读单个配置项：不存在返回 null（用 queryForList 避免 EmptyResultDataAccessException）
    private String read(String key) {
        List<String> values = jdbc.queryForList(
                "SELECT config_value FROM sys_config WHERE config_key = ?", String.class, key);
        return values.isEmpty() ? null : values.get(0);
    }

    // 写配置项：INSERT ... ON DUPLICATE KEY UPDATE 实现「有则更新、无则插入」（单条 SQL 完成 upsert）
    private void save(String key, String value) {
        jdbc.update("INSERT INTO sys_config (config_key, config_value, updated_at) VALUES (?,?,?) "
                        + "ON DUPLICATE KEY UPDATE config_value = VALUES(config_value), updated_at = VALUES(updated_at)",
                key, value, new Timestamp(System.currentTimeMillis())); // 时间戳由应用侧生成，避免依赖数据库时区
    }

    // 删除配置项：用于「恢复默认」（删掉覆盖值，让 resolveXxx 回落到配置文件）
    private void delete(String key) {
        jdbc.update("DELETE FROM sys_config WHERE config_key = ?", key);
    }

    // 尽力写库：迁移补写这类非关键写入失败时只告警，不影响启动
    private void writeQuietly(String key, String value) {
        try {
            save(key, value);
        } catch (Exception e) {
            log.warn("写入配置 {} 失败：{}", key, e.getMessage());
        }
    }

    // 非空白判断：null 与纯空格都算「没有值」
    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    // 任意对象转字符串：null → 空串，便于后续 trim 与 isEmpty 判断
    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    // 宽松布尔解析：兼容 JSON 布尔值与字符串 "true"
    private static boolean bool(Object o) {
        if (o instanceof Boolean b) return b; // 前端传 true/false
        return o != null && "true".equalsIgnoreCase(String.valueOf(o).trim()); // 传 "true"/"TRUE"
    }
}
