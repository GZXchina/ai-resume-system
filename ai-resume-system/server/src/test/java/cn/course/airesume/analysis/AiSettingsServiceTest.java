package cn.course.airesume.analysis;

// 断言工具
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
// Mockito 参数匹配器：any / anyString / contains（按子串匹配 SQL）
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
// mock：创建替身
import static org.mockito.Mockito.mock;
// never：验证从未调用
import static org.mockito.Mockito.never;
// times：验证调用次数
import static org.mockito.Mockito.times;
// verify：验证调用
import static org.mockito.Mockito.verify;

// 业务异常
import cn.course.airesume.common.BizException;
// Jackson 对象映射（服务构造器需要）
import com.fasterxml.jackson.databind.ObjectMapper;
// Base64 用于把密钥字节转成字符串
import java.util.Base64;
// 有序 Map，构造请求体时保持字段顺序
import java.util.LinkedHashMap;
// Map 接口
import java.util.Map;
// 生命周期与用例标注
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
// JdbcTemplate（这里用 Mock 替身）
import org.springframework.jdbc.core.JdbcTemplate;

// 厂商配置服务测试：JdbcTemplate 用替身、加密组件用真实实现，不连库不联网
/**
 * 厂商配置服务单元测试（v1.9）：校验规则、保存行为、密钥沿用 / 清除、旧接口兼容。
 * 使用 Mock 的 JdbcTemplate 与真实加密组件，不依赖数据库与外部网络（skipTest=true）。
 */
// 被测服务：校验规则、保存行为、密钥沿用/清除、旧接口兼容
class AiSettingsServiceTest {

    // JdbcTemplate 替身
    private JdbcTemplate jdbc;
    // 真实配置对象（服务会写它的运行期覆盖值）
    private AiProperties props;
    // 被测服务
    private AiSettingsService service;

    // @BeforeEach：每个用例都从干净对象开始
    @BeforeEach
    void setUp() {
        // Mock 出 JdbcTemplate，不连数据库
        jdbc = mock(JdbcTemplate.class);
        // 真实配置对象
        props = new AiProperties();
        // 启用 AI
        props.setEnabled(true);
        // 构造 32 字节密钥
        byte[] key = new byte[32];
        // 用 i*3+5 生成非全零字节
        for (int i = 0; i < key.length; i++) key[i] = (byte) (i * 3 + 5);
        // Base64 后构造真实的加解密工具
        AiKeyCipher cipher = new AiKeyCipher(Base64.getEncoder().encodeToString(key));
        // 组装被测服务（jdbc / props / mapper / cipher）
        service = new AiSettingsService(jdbc, props, new ObjectMapper(), cipher);
    }

    // 按「键 值 键 值」成对写入有序 Map 的辅助方法
    private static Map<String, Object> body(Object... kv) {
        // LinkedHashMap 保证顺序
        Map<String, Object> m = new LinkedHashMap<>();
        // 步长 2 遍历，偶数位是键、奇数位是值
        for (int i = 0; i < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        // 返回构造好的请求体
        return m;
    }

    // 未知厂商必须被拒绝
    @Test
    @DisplayName("未知厂商被拒绝")
    void unknownVendorRejected() {
        // 调用保存
        BizException e = assertThrows(BizException.class,
                // 厂商 unknown-ai 不存在
                () -> service.updateSettings(body("vendor", "unknown-ai", "skipTest", true)));
        // 提示「未知的 AI 厂商」
        assertTrue(e.getMessage().contains("未知的 AI 厂商"));
    }

    // 没有默认地址的厂商必须填地址
    @Test
    @DisplayName("没有默认地址的厂商未填地址时被拒绝")
    void missingEndpointRejected() {
        // 调用保存
        BizException e = assertThrows(BizException.class,
                // custom 厂商不填地址
                () -> service.updateSettings(body("vendor", "custom", "skipTest", true)));
        // 提示「请填写接口地址」
        assertTrue(e.getMessage().contains("请填写接口地址"));
    }

    // 接口地址的协议与格式实时校验
    @Test
    @DisplayName("接口地址协议与格式实时校验")
    void invalidEndpointRejected() {
        // ftp 协议
        BizException ftp = assertThrows(BizException.class, () -> service.updateSettings(body(
                // 地址写成 ftp://
                "vendor", "deepseek", "endpoint", "ftp://api.deepseek.com/v1", "skipTest", true)));
        // 提示里强调 http
        assertTrue(ftp.getMessage().contains("http"));

        // 地址中间带空格
        BizException space = assertThrows(BizException.class, () -> service.updateSettings(body(
                // 用空格把路径切断，模拟手误
                "vendor", "deepseek", "endpoint", "https://api.deepseek.com/v 1", "skipTest", true)));
        // 提示「空格」
        assertTrue(space.getMessage().contains("空格"));

        // 缺少主机名
        BizException noHost = assertThrows(BizException.class, () -> service.updateSettings(body(
                // https:///v1 没有主机段
                "vendor", "deepseek", "endpoint", "https:///v1", "skipTest", true)));
        // 提示「主机名」
        assertTrue(noHost.getMessage().contains("主机名"));
    }

    // 密钥格式不符时拒绝保存
    @Test
    @DisplayName("API-KEY 格式不符时拒绝保存")
    void invalidApiKeyRejected() {
        // 调用保存
        BizException e = assertThrows(BizException.class, () -> service.updateSettings(body(
                // sk-short 长度不足
                "vendor", "openai", "apiKey", "sk-short", "skipTest", true)));
        // 提示「API-KEY 格式不符」
        assertTrue(e.getMessage().contains("API-KEY 格式不符"));
        // 关键断言：校验失败时不能写库
        verify(jdbc, never()).update(contains("INSERT INTO sys_config"), any(Object[].class));
    }

    // 保存后立即生效，且密钥加密落库、接口只返回掩码
    @Test
    @DisplayName("保存后运行期配置立即生效，密钥加密落库且接口只返回掩码")
    void saveAppliesImmediately() {
        // 保存 deepseek + 密钥，跳过连通性测试
        Map<String, Object> out = service.updateSettings(body(
                // 厂商
                "vendor", "deepseek",
                // 密钥
                "apiKey", "sk-test-key-1234567890",
                // 跳过连通性测试
                "skipTest", true));

        // 运行期厂商已更新
        assertEquals("deepseek", props.getRuntimeVendor());
        // 运行期地址取厂商默认值
        assertEquals("https://api.deepseek.com/v1", props.getRuntimeEndpoint());
        // 运行期模型取厂商默认值
        assertEquals("deepseek-chat", props.getRuntimeModel());
        // 运行期密钥为提交的明文（内存中使用，不落库）
        assertEquals("sk-test-key-1234567890", props.getRuntimeApiKey());

        // 返回体里的厂商
        assertEquals("deepseek", out.get("vendor"));
        // 返回体里的地址
        assertEquals("https://api.deepseek.com/v1", out.get("endpoint"));
        // 返回体里的模型
        assertEquals("deepseek-chat", out.get("model"));
        // 密钥已配置标记
        assertEquals(true, out.get("apiKeyConfigured"));
        // 返回掩码（保留前 3 位与后 4 位）
        assertEquals("sk-****7890", out.get("apiKeyMasked"));
        // 密钥来源标记为 db
        assertEquals("db", out.get("apiKeySource"));
        // 掩码里不能泄露密钥片段
        assertFalse(String.valueOf(out.get("apiKeyMasked")).contains("test-key"));

        // 注释：厂商 / 地址 / 模型 / 密钥共 4 次写入
        // 厂商 / 地址 / 模型 / 密钥共 4 次写入
        // 验证恰好 4 次写库
        verify(jdbc, times(4)).update(anyString(), any(Object[].class));
    }

    // 密钥留空时沿用已配置密钥
    @Test
    @DisplayName("API-KEY 留空时沿用已配置密钥，不覆盖库中密文")
    void blankKeyKeepsExisting() {
        // 配置文件里已有密钥
        props.setApiKey("sk-config-key-1234567890");

        // 只改厂商与模型，不传密钥
        service.updateSettings(body("vendor", "qwen", "model", "qwen-plus", "skipTest", true));

        // 运行期密钥未被写入
        assertNull(props.getRuntimeApiKey());
        // resolveApiKey 回落到配置文件里的密钥
        assertEquals("sk-config-key-1234567890", props.resolveApiKey());
        // 注释：只写厂商 / 地址 / 模型三行
        // 只写厂商 / 地址 / 模型
        // 验证恰好 3 次写库（没有覆盖密钥）
        verify(jdbc, times(3)).update(anyString(), any(Object[].class));
    }

    // 清除密钥后回落到配置文件/环境变量
    @Test
    @DisplayName("清除密钥后回落到配置文件 / 环境变量密钥")
    void clearKeyFallsBackToConfig() {
        // 配置文件里的密钥
        props.setApiKey("sk-env-key-1234567890");
        // 当前运行期密钥
        props.setRuntimeApiKey("sk-runtime-key-0987654321");

        // 带 clearApiKey=true 调用保存
        Map<String, Object> out = service.updateSettings(body(
                // 清除标记
                "vendor", "moonshot", "clearApiKey", true, "skipTest", true));

        // 验证执行了删除密钥配置的 SQL
        verify(jdbc).update(contains("DELETE FROM sys_config"), any(Object[].class));
        // 运行期密钥被清空
        assertNull(props.getRuntimeApiKey());
        // 回落到配置文件密钥
        assertEquals("sk-env-key-1234567890", props.resolveApiKey());
        // 来源标记回到 config
        assertEquals("config", out.get("apiKeySource"));
        // 掩码展示的是回落后的密钥
        assertEquals("sk-****7890", out.get("apiKeyMasked"));
    }

    // 自定义网关支持任意地址与模型覆盖
    @Test
    @DisplayName("自定义网关：支持任意自定义地址与模型覆盖")
    void customVendorOverride() {
        // 保存 custom 厂商配置
        Map<String, Object> out = service.updateSettings(body(
                // 厂商
                "vendor", "custom",
                // 自定义地址
                "endpoint", "http://ai-gateway.example.com/v1",
                // 自定义模型
                "model", "cn:deepseek-v4.1-flash",
                // 自建网关风格的密钥（wbk_ 前缀）
                "apiKey", "wbk_TestOnlyFakeKey0000000000000000000000000",
                // 跳过连通性测试
                "skipTest", true));

        // 厂商为 custom
        assertEquals("custom", out.get("vendor"));
        // 地址按提交值保存
        assertEquals("http://ai-gateway.example.com/v1", out.get("endpoint"));
        // 模型按提交值保存
        assertEquals("cn:deepseek-v4.1-flash", out.get("model"));
        // 标记「需要自填地址」
        assertEquals(true, out.get("requiresCustomEndpoint"));
        // 掩码长度与工具类算法一致（首 4 位 + **** + 末 4 位）
        assertEquals("wbk****GZGs".length(), String.valueOf(out.get("apiKeyMasked")).length());
    }

    // 模型 ID 格式校验：新旧接口一致
    @Test
    @DisplayName("模型 ID 格式校验（新接口与旧接口一致）")
    void modelFormatValidated() {
        // 新接口拒绝非法模型
        assertThrows(BizException.class, () -> service.updateSettings(body(
                // 模型里带空格与感叹号
                "vendor", "deepseek", "model", "bad model!", "skipTest", true)));
        // 旧接口同样拒绝
        assertThrows(BizException.class, () -> service.updateModel("bad model!"));
    }

    // 旧接口 updateModel 仍可用
    @Test
    @DisplayName("旧接口 updateModel 仍可用：只改模型，不动厂商 / 地址 / 密钥")
    void legacyUpdateModelStillWorks() {
        // 先把运行期厂商设为 custom
        props.setRuntimeVendor("custom");
        // 运行期地址也设为自定义网关
        props.setRuntimeEndpoint("http://ai-gateway.example.com/v1");

        // 只改模型
        Map<String, Object> out = service.updateModel("cn:deepseek-v4.1-flash");
        // 模型已更新
        assertEquals("cn:deepseek-v4.1-flash", out.get("model"));
        // 厂商保持不变
        assertEquals("custom", props.getRuntimeVendor());
        // 地址保持不变
        assertEquals("http://ai-gateway.example.com/v1", props.getRuntimeEndpoint());
        // 验证执行了写入配置的 SQL
        verify(jdbc).update(contains("INSERT INTO sys_config"), any(Object[].class));

        // 传空模型表示恢复默认
        service.updateModel("");
        // 运行期模型被清空
        assertNull(props.getRuntimeModel());
        // 验证执行了删除配置的 SQL
        verify(jdbc).update(contains("DELETE FROM sys_config"), any(Object[].class));
    }

    // 连通性测试的入参校验
    @Test
    @DisplayName("连通性测试：未填地址的厂商直接提示，发送非法密钥先做格式校验")
    void testConnectionValidation() {
        // 未填地址的厂商
        BizException noEndpoint = assertThrows(BizException.class,
                // azure-openai 需要自填地址
                () -> service.testConnection(body("vendor", "azure-openai")));
        // 提示「请先填写接口地址」
        assertTrue(noEndpoint.getMessage().contains("请先填写接口地址"));

        // 密钥格式非法
        BizException badKey = assertThrows(BizException.class,
                // bad key 带空格
                () -> service.testConnection(body("vendor", "openai", "apiKey", "bad key")));
        // 提示 API-KEY 相关问题
        assertTrue(badKey.getMessage().contains("API-KEY"));

        // 未知厂商
        BizException unknown = assertThrows(BizException.class,
                // 厂商 nope 不存在
                () -> service.testConnection(body("vendor", "nope")));
        // 提示「未知的 AI 厂商」
        assertTrue(unknown.getMessage().contains("未知的 AI 厂商"));
    }

    // settings 未配置时回落配置文件且不泄露密钥
    @Test
    @DisplayName("settings 在未配置时回落配置文件且不泄露密钥")
    void settingsFallbackWithoutSecret() {
        // 配置文件地址
        props.setEndpoint("https://api.openai.com/v1");
        // 配置文件密钥
        props.setApiKey("sk-config-key-1234567890");
        // 配置文件模型
        props.setModel("gpt-4o-mini");

        // 读取设置
        Map<String, Object> s = service.settings();
        // 厂商按地址推断为 openai
        assertEquals("openai", s.get("vendor"));
        // 展示名称为 OpenAI
        assertEquals("OpenAI", s.get("vendorName"));
        // 来源标记为 config
        assertEquals("config", s.get("apiKeySource"));
        // 返回掩码
        assertEquals("sk-****7890", s.get("apiKeyMasked"));
        // 返回体里不能有明文密钥字段
        assertFalse(s.containsKey("apiKey"));
        // 掩码里也不能出现密钥片段
        assertEquals(false, s.containsKey("apiKeyMasked") && String.valueOf(s.get("apiKeyMasked")).contains("config-key"));
    }
}
