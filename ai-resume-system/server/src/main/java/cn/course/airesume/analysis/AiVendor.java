package cn.course.airesume.analysis;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 预置 AI 模型厂商注册表（v1.9）。
 *
 * <p>只保存「静态元数据」：默认接口地址、默认模型、API-KEY 格式、获取密钥指引。
 * 用户实际的厂商 / 地址 / 密钥 / 模型存放在 sys_config，运行期由 {@link AiProperties} 覆盖。
 *
 * <p>密钥正则仅用于「格式提示与前端实时校验」，不做真实有效性判断；
 * 真实有效性由保存时的连通性测试保证。
 */
public final class AiVendor { // final + 私有构造：纯静态注册表，不允许外部 new

    /** OpenAI 系厂商密钥：sk- 前缀 + 足够长度的随机串。 */
    private static final String SK_KEY_PATTERN = "^sk-[A-Za-z0-9_\\-]{16,200}$"; // OpenAI/DeepSeek/通义/Kimi 共用此格式
    /** 国产厂商常见的 UUID / AK-SK / 混合格式密钥。 */
    private static final String GENERIC_KEY_PATTERN = "^[A-Za-z0-9_\\-.:+=/]{8,200}$"; // 宽松校验：只挡明显非法字符

    private final String id; // 厂商唯一标识，落库到 sys_config，也是前端切换厂商的取值
    private final String name; // 展示名，管理端下拉直接显示
    private final String defaultEndpoint; // 默认接口地址，空串表示必须由用户自行填写
    private final String defaultModel; // 默认模型名，空串表示必须由用户指定
    private final String keyPattern; // 密钥格式正则，供前端即时提示与后端校验
    private final String keyHint; // 密钥格式说明文案，显示在输入框下方
    private final String keyUrl; // 获取密钥的控制台地址，点击可跳转
    private final boolean openaiCompatible; // 是否走 OpenAI 兼容协议（决定请求体风格）
    /** 是否支持 GET {endpoint}/models 探测；不支持时退化为地址可达性探测。 */
    private final boolean probeModels; // 例如 Azure、豆包方舟不支持直接列模型
    private final boolean requiresCustomEndpoint; // 是否必须手填地址（Azure / 自建网关为 true）
    private final String note; // 补充说明，如「地址需填到部署级」这类易踩坑提示

    // 私有构造：11 个字段全部必填，保证注册表项完整
    private AiVendor(String id, String name, String defaultEndpoint, String defaultModel,
                     String keyPattern, String keyHint, String keyUrl, boolean openaiCompatible,
                     boolean probeModels, boolean requiresCustomEndpoint, String note) {
        this.id = id; // 厂商标识
        this.name = name; // 展示名
        this.defaultEndpoint = defaultEndpoint; // 默认地址
        this.defaultModel = defaultModel; // 默认模型
        this.keyPattern = keyPattern; // 密钥格式
        this.keyHint = keyHint; // 格式提示
        this.keyUrl = keyUrl; // 密钥获取地址
        this.openaiCompatible = openaiCompatible; // 协议兼容标记
        this.probeModels = probeModels; // 是否可探测模型列表
        this.requiresCustomEndpoint = requiresCustomEndpoint; // 是否必须自定义地址
        this.note = note; // 备注说明
    }

    // 预置厂商清单：顺序即前端下拉的展示顺序（常用在前，自定义兜底在最后）
    private static final List<AiVendor> ALL = List.of(
            new AiVendor("openai", "OpenAI", // 厂商 1：OpenAI 官方
                    "https://api.openai.com/v1", "gpt-4o-mini", // 官方地址与轻量默认模型
                    SK_KEY_PATTERN, "以 sk- 开头，可在平台创建后仅显示一次", // 密钥格式与说明
                    "https://platform.openai.com/api-keys", true, true, false, // 兼容 OpenAI、可探测模型、地址有默认值
                    "官方接口，需可访问外网"), // 备注：国内需代理
            new AiVendor("anthropic", "Anthropic Claude", // 厂商 2：Claude（走兼容层）
                    "https://api.anthropic.com/v1", "claude-3-5-sonnet-latest",
                    "^sk-ant-[A-Za-z0-9_\\-]{16,200}$", "以 sk-ant- 开头", // 专用前缀正则
                    "https://console.anthropic.com/settings/keys", true, true, false,
                    "通过 Anthropic 的 OpenAI 兼容层调用"),
            new AiVendor("gemini", "Google Gemini", // 厂商 3：Gemini
                    "https://generativelanguage.googleapis.com/v1beta/openai", "gemini-2.0-flash", // openai 子路径即兼容端点
                    "^AIza[A-Za-z0-9_\\-]{20,}$", "以 AIza 开头的 39 位密钥",
                    "https://aistudio.google.com/app/apikey", true, true, false,
                    "使用 Gemini 的 OpenAI 兼容端点"),
            new AiVendor("azure-openai", "Azure OpenAI", // 厂商 4：Azure（最特殊的一个）
                    "", "", // 地址与模型都必须由用户填写，故留空
                    "^[A-Za-z0-9_\\-]{16,200}$", "Azure 门户中「密钥和终结点」里的 Key",
                    "https://portal.azure.com", true, false, true, // 不可探测模型、强制自定义地址
                    "地址必须填到部署级：https://{资源名}.openai.azure.com/openai/deployments/{部署名}；模型名即部署名"),
            new AiVendor("deepseek", "DeepSeek 深度求索", // 厂商 5：本项目默认演示厂商
                    "https://api.deepseek.com/v1", "deepseek-chat",
                    SK_KEY_PATTERN, "以 sk- 开头",
                    "https://platform.deepseek.com/api_keys", true, true, false,
                    "国内直连，OpenAI 兼容"),
            new AiVendor("qwen", "阿里云通义千问", // 厂商 6：DashScope 兼容模式
                    "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen-plus",
                    SK_KEY_PATTERN, "以 sk- 开头（DashScope API-KEY）",
                    "https://bailian.console.aliyun.com/?apiKey=1", true, true, false,
                    "百炼平台 OpenAI 兼容模式"),
            new AiVendor("zhipu", "智谱 GLM", // 厂商 7：智谱
                    "https://open.bigmodel.cn/api/paas/v4", "glm-4-flash",
                    "^[0-9a-fA-F]{16,32}\\.[A-Za-z0-9]{8,}$", "形如 id.secret 的两段式密钥", // 智谱密钥是「id.secret」结构
                    "https://bigmodel.cn/usercenter/apikeys", true, true, false,
                    "国内直连，OpenAI 兼容"),
            new AiVendor("moonshot", "月之暗面 Kimi", // 厂商 8：Kimi
                    "https://api.moonshot.cn/v1", "moonshot-v1-8k",
                    SK_KEY_PATTERN, "以 sk- 开头",
                    "https://platform.moonshot.cn/console/api-keys", true, true, false,
                    "国内直连，OpenAI 兼容"),
            new AiVendor("doubao", "字节豆包（火山方舟）", // 厂商 9：方舟
                    "https://ark.cn-beijing.volces.com/api/v3", "doubao-pro-32k",
                    GENERIC_KEY_PATTERN, "方舟控制台的 API-KEY（或 AK/SK 组合）", // 格式不统一，用宽松正则
                    "https://console.volcengine.com/ark", true, false, false, // 方舟没有统一的 /models 列表接口
                    "模型名需填方舟的接入点 ID（ep-xxxx）或模型 ID"),
            new AiVendor("baidu", "百度文心（千帆）", // 厂商 10：千帆 v2
                    "https://qianfan.baidubce.com/v2", "ernie-4.5-turbo-128k",
                    GENERIC_KEY_PATTERN, "千帆控制台创建的 API-KEY",
                    "https://console.bce.baidu.com/iam/#/iam/apikey/list", true, true, false,
                    "千帆 v2 OpenAI 兼容接口"),
            new AiVendor("custom", "自定义 / 私有网关", // 兜底项：任何未覆盖的网关
                    "", "", // 地址与模型都由用户填
                    GENERIC_KEY_PATTERN, "按目标网关要求填写，8~200 位可见字符",
                    "", true, true, true, // 允许探测模型、强制自定义地址
                    "适用于自建网关、代理站或上表未覆盖的厂商；需自行填写接口地址")
    );

    private static final Map<String, AiVendor> BY_ID = new LinkedHashMap<>(); // id → 厂商，供 find() 快速查找

    static {
        for (AiVendor v : ALL) BY_ID.put(v.id, v); // 类加载时一次性建索引，查找 O(1)
    }

    /** 全部预置厂商（按展示顺序）。 */
    public static List<AiVendor> all() {
        return ALL; // 返回不可变列表，外部无法增删
    }

    /** 按 id 查找；未知返回 null。 */
    public static AiVendor find(String id) {
        return id == null ? null : BY_ID.get(id.trim().toLowerCase()); // 容忍首尾空格与大小写，避免前端传值不规范导致查不到
    }

    /** 依据接口地址反查厂商 id；匹配不到时返回 custom（历史配置迁移用）。 */
    public static String detectByEndpoint(String endpoint) {
        String normalized = normalize(endpoint); // 归一化：去空格、转小写、去尾部斜杠
        if (normalized.isEmpty()) return "custom"; // 没配地址 → 自定义
        for (AiVendor v : ALL) { // 逐项比对默认地址
            if (!v.defaultEndpoint.isEmpty() && normalize(v.defaultEndpoint).equals(normalized)) { // 跳过没有默认地址的厂商
                return v.id; // 命中即返回厂商 id
            }
        }
        return "custom"; // 都不匹配 → 自定义
    }

    // 地址归一化：null → 空串、去空格转小写、循环去掉末尾所有斜杠（用户常多打一个 /）
    private static String normalize(String endpoint) {
        if (endpoint == null) return "";
        String s = endpoint.trim().toLowerCase();
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);
        return s;
    }

    /** 供管理端接口输出的厂商清单（不含任何密钥）。 */
    public static List<Map<String, Object>> list() {
        List<Map<String, Object>> out = new ArrayList<>(); // 输出列表，元素为可直接序列化的 Map
        for (AiVendor v : ALL) { // 逐个厂商转 Map
            Map<String, Object> m = new LinkedHashMap<>(); // 有序 Map：字段顺序与前端读取顺序一致
            m.put("id", v.id); // 厂商标识
            m.put("name", v.name); // 展示名
            m.put("defaultEndpoint", v.defaultEndpoint); // 默认地址（可能是空串）
            m.put("defaultModel", v.defaultModel); // 默认模型
            m.put("keyPattern", v.keyPattern); // 密钥正则，前端用于即时校验
            m.put("keyHint", v.keyHint); // 密钥格式提示
            m.put("keyUrl", v.keyUrl); // 获取密钥地址
            m.put("openaiCompatible", v.openaiCompatible); // 是否 OpenAI 兼容
            m.put("requiresCustomEndpoint", v.requiresCustomEndpoint); // 是否必须手填地址
            m.put("note", v.note); // 备注说明
            out.add(m); // 收集
        }
        return out; // 返回清单（这里不输出任何密钥，密钥由管理端单独掩码返回）
    }

    public String getId() { return id; } // 厂商标识
    public String getName() { return name; } // 展示名
    public String getDefaultEndpoint() { return defaultEndpoint; } // 默认地址
    public String getDefaultModel() { return defaultModel; } // 默认模型
    public String getKeyPattern() { return keyPattern; } // 密钥正则
    public String getKeyHint() { return keyHint; } // 密钥提示
    public String getKeyUrl() { return keyUrl; } // 密钥获取地址
    public boolean isOpenaiCompatible() { return openaiCompatible; } // 协议兼容标记
    public boolean isProbeModels() { return probeModels; } // 是否可探测模型列表
    public boolean isRequiresCustomEndpoint() { return requiresCustomEndpoint; } // 是否必须自定义地址
    public String getNote() { return note; } // 备注

    /** 密钥是否符合该厂商的格式。 */
    public boolean matchesKey(String apiKey) {
        return apiKey != null && apiKey.matches(keyPattern); // null 安全；只做格式校验，不代表密钥真实有效
    }
}
