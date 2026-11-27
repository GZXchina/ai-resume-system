package cn.course.airesume.analysis;

// 断言工具
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

// 配置对象通常由 Spring 绑定 application.yml，这里手工 new 出来只测解析逻辑
/**
 * AI 配置解析单元测试（v1.9）：运行期覆盖优先、回落配置文件、可用性判断与厂商推断。
 */
class AiPropertiesTest {

    // 未设置运行期覆盖时，resolve* 系列方法应回落配置文件里的值
    @Test
    @DisplayName("未设置运行期覆盖时回落配置文件")
    void fallsBackToConfiguredValues() {
        // 手工构造配置对象（不启动 Spring 容器）
        AiProperties p = new AiProperties();
        // 启用 AI
        p.setEnabled(true);
        // 配置文件里的接口地址
        p.setEndpoint("https://api.deepseek.com/v1");
        // 配置文件里的密钥
        p.setApiKey("sk-config-key-123456");
        // 配置文件里的模型
        p.setModel("deepseek-chat");

        // resolveEndpoint：运行期为空则用配置值
        assertEquals("https://api.deepseek.com/v1", p.resolveEndpoint());
        // resolveApiKey 同理
        assertEquals("sk-config-key-123456", p.resolveApiKey());
        // resolveModel 同理
        assertEquals("deepseek-chat", p.resolveModel());
        // 未显式指定厂商时，按接口地址推断出 deepseek
        assertEquals("deepseek", p.resolveVendor());
        // 已启用 + 有地址 + 有密钥 → 可用（会走 AI 模式）
        assertTrue(p.isUsable());
    }

    // 管理端保存后写入运行期覆盖，应优先于配置文件
    @Test
    @DisplayName("运行期覆盖优先于配置文件（管理端保存后即时生效）")
    void runtimeOverrideWins() {
        // 同一份配置对象
        AiProperties p = new AiProperties();
        p.setEnabled(true);
        p.setEndpoint("https://api.deepseek.com/v1");
        p.setApiKey("sk-config-key-123456");
        p.setModel("deepseek-chat");

        // 依次注入四项运行期覆盖值
        p.setRuntimeVendor("custom");
        // 覆盖接口地址
        p.setRuntimeEndpoint("http://ai-gateway.example.com/v1");
        // 覆盖密钥
        p.setRuntimeApiKey("wbk-runtime-key");
        // 覆盖模型
        p.setRuntimeModel("cn:deepseek-v4.1-flash");

        // 厂商取运行期值
        assertEquals("custom", p.resolveVendor());
        // 地址取运行期值
        assertEquals("http://ai-gateway.example.com/v1", p.resolveEndpoint());
        // 密钥取运行期值
        assertEquals("wbk-runtime-key", p.resolveApiKey());
        // 模型取运行期值
        assertEquals("cn:deepseek-v4.1-flash", p.resolveModel());
    }

    // 空白运行期值不能当作有效覆盖，否则会把配置「覆盖成空」
    @Test
    @DisplayName("空白运行期值视为未设置，继续回落配置文件")
    void blankRuntimeValueFallsBack() {
        // 配置文件指向 moonshot
        AiProperties p = new AiProperties();
        // 地址
        p.setEndpoint("https://api.moonshot.cn/v1");
        // 密钥
        p.setApiKey("sk-config-key-123456");
        // 模型
        p.setModel("moonshot-v1-8k");
        // 运行期地址是纯空格
        p.setRuntimeEndpoint("  ");
        // 运行期厂商是空串
        p.setRuntimeVendor("");
        // 运行期模型是 null
        p.setRuntimeModel(null);

        // 三项都回落配置文件
        assertEquals("https://api.moonshot.cn/v1", p.resolveEndpoint());
        // 厂商按地址推断为 moonshot
        assertEquals("moonshot", p.resolveVendor());
        // 模型回落为配置值
        assertEquals("moonshot-v1-8k", p.resolveModel());
    }

    // 可用性判断：未启用或缺密钥都必须为 false，调用方据此走规则模式
    @Test
    @DisplayName("未启用或缺密钥时不可用，走规则模式")
    void notUsableWithoutKey() {
        // 有地址但没有密钥
        AiProperties p = new AiProperties();
        // 地址合法
        p.setEndpoint("https://api.deepseek.com/v1");
        // 密钥为空
        p.setApiKey("");
        // 缺密钥 → 不可用
        assertFalse(p.isUsable());

        // 即使显式启用
        p.setEnabled(true);
        // 没有密钥仍然不可用
        assertFalse(p.isUsable());

        // 补一个运行期密钥
        p.setRuntimeApiKey("sk-runtime-key-123456");
        // 地址 + 密钥齐备 → 可用
        assertTrue(p.isUsable());
    }

    // 厂商推断：已知厂商按域名匹配，未知地址落到 custom
    @Test
    @DisplayName("未显式设置厂商时按地址反查，未知地址落到 custom")
    void inferVendorFromEndpoint() {
        // 未显式设置厂商
        AiProperties p = new AiProperties();
        // OpenAI 官方地址
        p.setEndpoint("https://api.openai.com/v1");
        // 按域名推断为 openai
        assertEquals("openai", p.resolveVendor());

        // 本机自建网关地址
        p.setEndpoint("http://localhost:7864/v1");
        // 无法识别 → custom（自定义厂商）
        assertEquals("custom", p.resolveVendor());
    }
}
