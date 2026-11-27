package cn.course.airesume.analysis;

// 断言工具
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

// 业务异常
import cn.course.airesume.common.BizException;
// JDBC 时间戳类型
import java.sql.Timestamp;
// 有序 Map（备份配置时保持原顺序）
import java.util.LinkedHashMap;
// List / Map 容器
import java.util.List;
import java.util.Map;
// 生命周期与用例排序
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
// MethodOrderer 配合 @Order 控制执行顺序
import org.junit.jupiter.api.MethodOrderer;
// @Order 指定方法执行序号
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
// PER_CLASS 生命周期，使 @BeforeAll 可用实例方法
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
// Spring 依赖注入
import org.springframework.beans.factory.annotation.Autowired;
// 启动完整 Spring 上下文
import org.springframework.boot.test.context.SpringBootTest;
// JdbcTemplate，用于直接查库断言与造数据
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 厂商配置集成测试（v1.9）：真实 Spring 上下文 + MySQL，验证落库、加密、厂商切换、
 * 自定义配置、异常场景与历史数据迁移。
 *
 * <p>测试开始前备份 sys_config 全部 ai.* 配置，结束后原样恢复，
 * 不影响正在运行的实例与历史配置。
 */
// @SpringBootTest：真实 Spring 上下文 + MySQL
@SpringBootTest
// PER_CLASS：@BeforeAll/@AfterAll 用实例方法，以便注入依赖
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
// 按 @Order 顺序执行：用例之间存在前后依赖
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
// 厂商配置集成测试：验证落库、加密、厂商切换与历史数据迁移
class AiVendorConfigIntegrationTest {

    // 配置项键名常量，避免用例里硬编码字符串
    private static final String KEY_VENDOR = "ai.vendor";
    // 接口地址键
    private static final String KEY_ENDPOINT = "ai.endpoint";
    // 加密后密钥的键
    private static final String KEY_API_KEY = "ai.api-key-enc";

    // 注入被测服务
    @Autowired
    // 注入 AI 配置（服务会写入运行期覆盖值）
    private AiSettingsService service;
    // 注入 JdbcTemplate
    @Autowired
    // 注入加解密工具，用于验证库里的密钥确实是密文
    private AiProperties props;
    @Autowired
    private JdbcTemplate jdbc;
    // 执行测试前的配置备份（key → value）
    @Autowired
    private AiKeyCipher cipher;

    // 进入测试前的配置备份
    private final Map<String, String> backup = new LinkedHashMap<>();

    // @BeforeAll：备份现有配置并清空，让用例从干净状态开始
    @BeforeAll
    void snapshotAndReset() {
        // 清空备份
        backup.clear();
        // 遍历 sys_config 全部行
        for (Map<String, Object> row : jdbc.queryForList("SELECT config_key, config_value FROM sys_config")) {
            // 按 key 存入备份
            backup.put(String.valueOf(row.get("config_key")), String.valueOf(row.get("config_value")));
        }
        // 删除所有 ai.* 配置
        deleteAiConfig();
        // 清空厂商运行期覆盖
        props.setRuntimeVendor(null);
        // 清空地址运行期覆盖
        props.setRuntimeEndpoint(null);
        // 清空密钥运行期覆盖
        props.setRuntimeApiKey(null);
        // 清空模型运行期覆盖
        props.setRuntimeModel(null);
    }

    // @AfterAll：恢复测试前的配置
    @AfterAll
    void restore() {
        // 先清掉测试写入的配置
        deleteAiConfig();
        // 逐条恢复备份
        for (Map.Entry<String, String> e : backup.entrySet()) {
            // 只恢复 ai.* 开头的键
            if (!e.getKey().startsWith("ai.")) continue;
            // 插回原值
            jdbc.update("INSERT INTO sys_config (config_key, config_value, updated_at) VALUES (?, ?, ?)",
                    // 更新时间取当前时刻
                    e.getKey(), e.getValue(), new Timestamp(System.currentTimeMillis()));
        }
        // 重新初始化服务，使运行期覆盖与恢复后的库内容一致
        service.init();
    }

    // 删除所有 ai.* 配置的辅助方法
    private void deleteAiConfig() {
        // 用 LIKE 前缀匹配删除
        jdbc.update("DELETE FROM sys_config WHERE config_key LIKE 'ai.%'");
    }

    // 读取某个配置项的当前值
    private String configValue(String key) {
        // 按 key 精确查询
        List<String> values = jdbc.queryForList(
                // 只取单列结果
                "SELECT config_value FROM sys_config WHERE config_key = ?", String.class, key);
        // 查不到返回 null，便于断言「未写入」
        return values.isEmpty() ? null : values.get(0);
    }

    // 用例 1：厂商清单
    @Test
    // 第一个执行
    @Order(1)
    @DisplayName("厂商清单：11 个预置厂商且不含密钥字段")
    void vendorsAreExposed() {
        // 取管理端厂商清单
        List<Map<String, Object>> list = service.vendors();
        // 共 11 个预置厂商
        assertEquals(11, list.size());
        // 包含 deepseek
        assertTrue(list.stream().anyMatch(v -> "deepseek".equals(v.get("id"))));
        // 包含 azure-openai（需自填地址）
        assertTrue(list.stream().anyMatch(v -> "azure-openai".equals(v.get("id"))));
        // 包含 custom（自定义网关）
        assertTrue(list.stream().anyMatch(v -> "custom".equals(v.get("id"))));
        // 逐项检查字段
        list.forEach(v -> {
            // 不能含明文密钥
            assertFalse(v.containsKey("apiKey"));
            // 也不能含掩码密钥
            assertFalse(v.containsKey("apiKeyMasked"));
            // 必须含密钥格式正则
            assertNotNull(v.get("keyPattern"));
        });
    }

    // 用例 2：切换厂商自动加载默认值
    @Test
    // 第二个执行
    @Order(2)
    @DisplayName("厂商切换：自动加载默认地址与默认模型，密钥保持不变")
    void switchVendorLoadsDefaults() {
        // 保存为 deepseek 并给出密钥；skipTest 跳过连通性测试
        Map<String, Object> first = service.updateSettings(Map.of(
                // 厂商 / 密钥 / 跳过测试
                "vendor", "deepseek", "apiKey", "sk-integration-key-0001", "skipTest", true));
        // 自动填入 deepseek 默认地址
        assertEquals("https://api.deepseek.com/v1", first.get("endpoint"));
        // 自动填入默认模型
        assertEquals("deepseek-chat", first.get("model"));
        // 密钥已配置
        assertEquals(true, first.get("apiKeyConfigured"));

        // 再切到 qwen，且不传密钥
        Map<String, Object> second = service.updateSettings(Map.of("vendor", "qwen", "skipTest", true));
        // 只传厂商
        assertEquals("qwen", second.get("vendor"));
        // 厂商切换成功
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1", second.get("endpoint"));
        // 自动换成 qwen 默认地址
        assertEquals("qwen-plus", second.get("model"));
        // 自动换成 qwen 默认模型
        assertEquals(true, second.get("apiKeyConfigured"), "切换厂商不应清空已保存密钥");

        // 运行期立即生效
        // 运行期立即生效
        // 运行期厂商已更新
        assertEquals("qwen", props.getRuntimeVendor());
        // 运行期地址已更新
        assertEquals("https://dashscope.aliyuncs.com/compatible-mode/v1", props.getRuntimeEndpoint());
    }

    // 用例 3：自定义网关 + 密钥密文落库
    @Test
    // 第三个执行
    @Order(3)
    @DisplayName("自定义网关：地址与模型可覆盖，密钥以密文落库且接口只返回掩码")
    void customEndpointEncryptedAtRest() {
        // 一个假密钥，用于验证加密
        String plainKey = "wbk_IntegrationTestKey_0123456789";
        // 保存自定义厂商配置
        Map<String, Object> out = service.updateSettings(Map.of(
                // 厂商为 custom
                "vendor", "custom",
                // 自定义地址
                "endpoint", "http://ai-gateway.example.com/v1",
                // 自定义模型
                "model", "cn:deepseek-v4.1-flash",
                // 明文密钥
                "apiKey", plainKey,
                // 跳过连通性测试
                "skipTest", true));

        // 地址按提交值保存
        assertEquals("http://ai-gateway.example.com/v1", out.get("endpoint"));
        // 模型按提交值保存
        assertEquals("cn:deepseek-v4.1-flash", out.get("model"));
        // 厂商为 custom
        assertEquals("custom", out.get("vendor"));
        // 标记「需要自填地址」
        assertEquals(true, out.get("requiresCustomEndpoint"));

        // 直接查库看落库的密钥值
        String stored = configValue(KEY_API_KEY);
        // 必须有值
        assertNotNull(stored);
        // 必须以 enc:v1: 密文格式存储
        assertTrue(stored.startsWith("enc:v1:"), "密钥必须以 enc:v1: 密文格式存储");
        // 与明文不同
        assertNotEquals(plainKey, stored);
        // 库里不能出现明文
        assertFalse(stored.contains(plainKey));
        // 用同一密钥能解密回原文
        assertEquals(plainKey, cipher.decrypt(stored));

        // 读取设置接口的返回
        Map<String, Object> s = service.settings();
        // 密钥来源标记为 db（数据库覆盖）
        assertEquals("db", s.get("apiKeySource"));
        // 返回掩码，且与工具类算法一致
        assertEquals(AiKeyCipher.mask(plainKey), s.get("apiKeyMasked"));
        // 掩码里不能泄露密钥片段
        assertFalse(String.valueOf(s.get("apiKeyMasked")).contains("IntegrationTestKey"));
    }

    // 用例 4：非法配置被拒绝且不破坏原状态
    @Test
    // 第四个执行
    @Order(4)
    @DisplayName("异常场景：非法厂商 / 非法地址 / 非法密钥均被拒绝，且原配置不被破坏")
    void invalidConfigRejectedWithoutBreakingState() {
        // 记录当前地址配置
        String endpointBefore = configValue(KEY_ENDPOINT);
        // 记录当前厂商配置
        String vendorBefore = configValue(KEY_VENDOR);

        // 非法厂商 id 应被拒绝
        assertThrows(BizException.class, () -> service.updateSettings(Map.of(
                // 厂商 not-exists
                "vendor", "not-exists", "skipTest", true)));
        // 自定义厂商但地址缺协议头
        assertThrows(BizException.class, () -> service.updateSettings(Map.of(
                // api.deepseek.com 不含 https://
                "vendor", "custom", "endpoint", "api.deepseek.com", "skipTest", true)));
        // 密钥含空格，不符合格式
        assertThrows(BizException.class, () -> service.updateSettings(Map.of(
                // 厂商 deepseek + 合法地址
                "vendor", "deepseek", "endpoint", "https://api.deepseek.com/v1", "skipTest", true,
                // 密钥故意带空格
                "apiKey", "bad key with space")));

        // 地址配置保持原值
        assertEquals(endpointBefore, configValue(KEY_ENDPOINT));
        // 厂商配置保持原值
        assertEquals(vendorBefore, configValue(KEY_VENDOR));
    }

    // 用例 5：连通性测试失败不抛异常
    @Test
    // 第五个执行
    @Order(5)
    @DisplayName("连通性测试：不可达地址返回 ok=false 而不是抛异常")
    void unreachableEndpointReportsFailure() {
        // 调用连通性测试
        Map<String, Object> r = service.testConnection(Map.of(
                // 自定义厂商
                "vendor", "custom",
                // 地址指向必然拒绝连接的端口
                "endpoint", "http://127.0.0.1:9/v1",
                // 假密钥
                "apiKey", "sk-connectivity-test-0001"));
        // 返回 ok=false 而不是抛异常
        assertEquals(false, r.get("ok"));
        // 必须给出错误信息
        assertNotNull(r.get("message"));
        // 回显被测地址
        assertEquals("http://127.0.0.1:9/v1", r.get("endpoint"));
    }

    // 用例 6：历史数据迁移
    @Test
    // 第六个执行
    @Order(6)
    @DisplayName("历史数据兼容：只有 ai.model 时按地址反查厂商并自动补写 ai.vendor")
    void legacyConfigMigratesVendor() {
        // 先清空配置，模拟升级前的状态
        deleteAiConfig();
        // 注释说明见下：清空运行期覆盖以触发迁移分支
        // 模拟全新启动：清空运行期覆盖，使 init() 走「按地址反查厂商」的迁移分支
        // 清空运行期厂商
        props.setRuntimeVendor(null);
        // 清空运行期地址
        props.setRuntimeEndpoint(null);
        // 清空运行期密钥
        props.setRuntimeApiKey(null);
        // 清空运行期模型
        props.setRuntimeModel(null);
        // 只写入接口地址（模拟旧版本）
        jdbc.update("INSERT INTO sys_config (config_key, config_value, updated_at) VALUES (?, ?, NOW())",
                // 地址为 moonshot
                KEY_ENDPOINT, "https://api.moonshot.cn/v1");
        // 再写入模型
        jdbc.update("INSERT INTO sys_config (config_key, config_value, updated_at) VALUES (?, ?, NOW())",
                // 模型为 moonshot-v1-8k
                "ai.model", "moonshot-v1-8k");

        // 重新初始化，触发「按地址反查厂商」的迁移逻辑
        service.init();

        // 运行期厂商被推断为 moonshot
        assertEquals("moonshot", props.getRuntimeVendor());
        // 库中也自动补写了 ai.vendor
        assertEquals("moonshot", configValue(KEY_VENDOR), "启动时应自动补写 ai.vendor");
        // 设置接口读到的模型正确
        assertEquals("moonshot-v1-8k", service.settings().get("model"));
    }

    // 用例 7：旧接口只更新模型
    @Test
    // 第七个执行
    @Order(7)
    @DisplayName("旧接口兼容：只更新模型时厂商 / 地址 / 密钥保持原值")
    void legacyModelUpdateKeepsVendorConfig() {
        // 记录当前地址
        String endpointBefore = configValue(KEY_ENDPOINT);

        // 只更新模型（旧接口语义）
        Map<String, Object> out = service.updateModel("cn:legacy-model");
        // 模型已更新
        assertEquals("cn:legacy-model", out.get("model"));
        // 地址保持不变
        assertEquals(endpointBefore, configValue(KEY_ENDPOINT));
        // 厂商保持不变
        assertEquals("moonshot", configValue(KEY_VENDOR));
    }
}
