package cn.course.airesume.analysis;

// 断言工具
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

// 用集合收集厂商 id，便于做「包含」断言
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 厂商注册表单元测试（v1.9）：覆盖预置厂商清单、按 id 查找、按地址反查与密钥格式匹配。
 */
// 厂商注册表测试：AiVendor 是纯静态注册表，无需启动 Spring
class AiVendorTest {

    // 预置厂商清单必须覆盖需求里点名的主流厂商
    @Test
    @DisplayName("预置厂商包含需求要求的主流国内外厂商")
    void containsRequiredVendors() {
        // 用 Set 收集 id，忽略顺序
        Set<String> ids = new HashSet<>();
        // 遍历所有预置厂商
        for (AiVendor v : AiVendor.all()) ids.add(v.getId());
        // 必须包含国内与国外主流厂商
        assertTrue(ids.containsAll(Set.of("openai", "anthropic", "gemini", "azure-openai",
                "deepseek", "qwen", "zhipu", "moonshot", "doubao", "baidu", "custom")));
        // 总数固定 11 个；新增厂商时要同步修改这条断言
        assertEquals(11, AiVendor.all().size());
    }

    // 每个厂商的名称、密钥正则与说明都不能为空
    @Test
    @DisplayName("每个预置厂商都有名称、密钥正则与说明")
    void everyVendorIsWellFormed() {
        // 逐个厂商校验
        for (AiVendor v : AiVendor.all()) {
            // id 不能为 null
            assertNotNull(v.getId());
            // id 不能为空串
            assertFalse(v.getId().isBlank());
            // 名称不能为空，失败信息带上厂商标识便于定位
            assertFalse(v.getName().isBlank(), v.getId() + " 缺少名称");
            // 密钥正则不能为空，否则无法给用户做格式提示
            assertFalse(v.getKeyPattern().isBlank(), v.getId() + " 缺少密钥正则");
            // keyUrl 允许为空串但不能为 null（前端会直接渲染）
            assertNotNull(v.getKeyUrl(), v.getId() + " keyUrl 不应为 null");
        }
    }

    // 默认地址与默认模型：除需要自填地址的厂商外都必须具备
    @Test
    @DisplayName("除 Azure 与自定义网关外，预置厂商都有默认接口地址与默认模型")
    void defaultEndpointAndModel() {
        // 逐个厂商判断
        for (AiVendor v : AiVendor.all()) {
            // Azure 与自定义网关需要用户自填接口地址
            if (v.isRequiresCustomEndpoint()) {
                // 这类厂商不应有默认地址，避免误连到公共网关
                assertTrue(v.getDefaultEndpoint().isEmpty(), v.getId() + " 不应有默认地址");
            } else {
                // 其余厂商默认地址必须是 https，防止密钥明文传输
                assertTrue(v.getDefaultEndpoint().startsWith("https://"), v.getId() + " 默认地址需为 https");
                // 并且必须有默认模型，否则界面无法预填
                assertFalse(v.getDefaultModel().isBlank(), v.getId() + " 缺少默认模型");
            }
        }
    }

    // 按 id 查找：忽略大小写与首尾空格，未知返回 null
    @Test
    @DisplayName("按 id 查找忽略大小写与首尾空格，未知返回 null")
    void findById() {
        // 首尾空格 + 首字母大写
        assertEquals("openai", AiVendor.find(" Openai ").getId());
        // 全大写
        assertEquals("azure-openai", AiVendor.find("AZURE-OPENAI").getId());
        // 未知 id 返回 null 而不是抛异常
        assertNull(AiVendor.find("not-a-vendor"));
        // null 入参同样返回 null
        assertNull(AiVendor.find(null));
    }

    // 按接口地址反查厂商：兼容大小写与尾斜杠，未知落到 custom
    @Test
    @DisplayName("按接口地址反查厂商，兼容尾斜杠与大小写，未知落到 custom")
    void detectByEndpoint() {
        // 标准 deepseek 地址
        assertEquals("deepseek", AiVendor.detectByEndpoint("https://api.deepseek.com/v1"));
        // 域名大小写不同、带尾斜杠也应命中同一个厂商
        assertEquals("deepseek", AiVendor.detectByEndpoint("https://API.DeepSeek.com/v1/"));
        // 阿里云 dashscope 的 OpenAI 兼容模式地址
        assertEquals("qwen", AiVendor.detectByEndpoint("https://dashscope.aliyuncs.com/compatible-mode/v1"));
        // 内网自建网关无法识别，归为自定义
        assertEquals("custom", AiVendor.detectByEndpoint("http://ai-gateway.example.com/v1"));
        // 空串归为自定义
        assertEquals("custom", AiVendor.detectByEndpoint(""));
        // null 归为自定义
        assertEquals("custom", AiVendor.detectByEndpoint(null));
    }

    // 密钥格式匹配：用于前端输入时即时提示「这不像该厂商的密钥」
    @Test
    @DisplayName("密钥格式匹配：OpenAI 系 / Anthropic / 智谱两段式")
    void matchesKey() {
        // 取 OpenAI 厂商
        AiVendor openai = AiVendor.find("openai");
        // sk- 前缀且长度足够 → 匹配
        assertTrue(openai.matchesKey("sk-abcdefghijklmnop1234"));
        // wbk_ 前缀属于自建网关密钥，不匹配 OpenAI 规则
        assertFalse(openai.matchesKey("wbk_TestOnlyFakeKey0000000000000000000000000"));
        // 长度不足
        assertFalse(openai.matchesKey("sk-short"));
        // 中间带空格
        assertFalse(openai.matchesKey("sk-abcdefghijklmnop 1234"));
        // null 不匹配
        assertFalse(openai.matchesKey(null));

        // Anthropic 使用 sk-ant- 前缀
        assertTrue(AiVendor.find("anthropic").matchesKey("sk-ant-abcdefghijklmnop1234"));
        // 普通 sk- 不能冒充 Anthropic 密钥
        assertFalse(AiVendor.find("anthropic").matchesKey("sk-abcdefghijklmnop1234"));

        // 智谱使用「32 位 hex . 后缀」的两段式密钥
        AiVendor zhipu = AiVendor.find("zhipu");
        // 两段式格式命中
        assertTrue(zhipu.matchesKey("0123456789abcdef0123456789abcdef.secret1234"));
        // 普通短密钥不匹配
        assertFalse(zhipu.matchesKey("plain-key-12345678"));
    }

    // 管理端厂商清单绝不能泄露密钥字段
    @Test
    @DisplayName("管理端清单不包含任何密钥字段")
    void listNeverExposesKey() {
        // 取清单（供前端渲染厂商下拉框）
        List<Map<String, Object>> list = AiVendor.list();
        // 数量与预置厂商一致
        assertEquals(11, list.size());
        // 逐项检查字段
        for (Map<String, Object> m : list) {
            // 不能包含明文密钥字段
            assertFalse(m.containsKey("apiKey"));
            // 也不能包含掩码密钥字段
            assertFalse(m.containsKey("apiKeyMasked"));
            // 必须包含密钥格式正则，供前端校验输入
            assertTrue(m.containsKey("keyPattern"));
            // 必须包含密钥获取地址，方便用户去申请
            assertTrue(m.containsKey("keyUrl"));
            // 必须包含「是否需要自填地址」标记，前端据此决定是否显示地址输入框
            assertTrue(m.containsKey("requiresCustomEndpoint"));
        }
    }
}
