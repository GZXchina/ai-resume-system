package cn.course.airesume.analysis;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

@Component // 注册为 Bean，注入到 AiClient / AiSettingsService 等处使用
@ConfigurationProperties(prefix = "ai") // 绑定 application.yml 中 ai.* 开头的配置项到本类字段
public class AiProperties {
    private boolean enabled; // ai.enabled：总开关，关闭后所有分析走规则模式
    private String endpoint; // ai.endpoint：OpenAI 兼容网关地址，如 https://host/v1
    private String apiKey; // ai.api-key：密钥初始值（可被环境变量覆盖，管理端保存后以运行期值为准）
    private String model; // ai.model：默认模型名，留空则由网关决定
    private int timeoutSeconds = 30; // ai.timeout-seconds：单次模型调用超时，默认 30 秒

    public boolean isEnabled() { return enabled; } // 读取总开关
    public void setEnabled(boolean enabled) { this.enabled = enabled; } // 由配置绑定调用

    /**
     * 配置完整可用：启用 + 地址 + 密钥齐全；缺一不可，否则调用必然失败，应直接走规则模式。
     * v1.9 起改用运行期解析结果，管理端保存后立即生效。
     */
    public boolean isUsable() {
        String ep = resolveEndpoint(); // 取实际地址（运行期覆盖优先，其次配置文件）
        String key = resolveApiKey(); // 取实际密钥（同上）
        return enabled // 三个条件同时成立才算可用
                && ep != null && !ep.isBlank() // 地址非空
                && key != null && !key.isBlank(); // 密钥非空
    }
    /** 配置文件中的初始地址（不含管理端覆盖）。 */
    public String getEndpoint() { return endpoint; } // 配置绑定用
    public void setEndpoint(String endpoint) { this.endpoint = endpoint; } // 配置绑定用
    /** 配置文件 / 环境变量中的初始密钥（不含管理端覆盖）。 */
    public String getApiKey() { return apiKey; } // 配置绑定用
    public void setApiKey(String apiKey) { this.apiKey = apiKey; } // 配置绑定用
    public String getModel() { return model; } // 配置绑定用
    public void setModel(String model) { this.model = model; } // 配置绑定用

    /* ---------- 管理端运行期覆盖（v1.7 模型 / v1.9 厂商·地址·密钥） ---------- */

    /** 管理端运行期切换的模型；为空时回落到配置文件默认值。 */
    private volatile String runtimeModel; // volatile：管理端保存后其他线程（分析线程）立即可见
    /** 管理端保存的厂商 id；为空时回落到配置文件推断。 */
    private volatile String runtimeVendor; // 厂商只影响请求体风格与默认展示，不影响可用性
    /** 管理端保存的接口地址；为空时回落到配置文件。 */
    private volatile String runtimeEndpoint; // 覆盖配置文件里的 endpoint
    /** 管理端保存并解密后的密钥（明文仅存在内存）；为空时回落到配置文件。 */
    private volatile String runtimeApiKey; // 明文只驻留内存，不写日志、不回传前端

    /** 实际用于调用的模型：运行期设置优先，其次配置文件。 */
    public String resolveModel() {
        String m = runtimeModel; // 先读运行期值（volatile 读一次，避免多次读被并发改）
        return (m == null || m.isBlank()) ? model : m; // 空则回落配置文件默认值
    }

    /** 实际用于调用的接口地址：运行期设置优先，其次配置文件。 */
    public String resolveEndpoint() {
        String e = runtimeEndpoint; // 先读运行期值
        if (e != null && !e.isBlank()) return e; // 运行期有值就直接用
        return endpoint; // 否则用配置文件初始值（可能为 null）
    }

    /** 实际用于调用的密钥：运行期设置优先，其次配置文件 / 环境变量。 */
    public String resolveApiKey() {
        String k = runtimeApiKey; // 先读运行期值（管理端解密后的明文）
        if (k != null && !k.isBlank()) return k; // 运行期有值就直接用
        return apiKey; // 否则用配置文件 / 环境变量注入的值
    }

    /** 当前厂商 id；未显式设置时按接口地址反查，历史配置默认落到 custom。 */
    public String resolveVendor() {
        String v = runtimeVendor; // 先读运行期设置的厂商
        if (v != null && !v.isBlank()) return v; // 有值直接返回
        return AiVendor.detectByEndpoint(resolveEndpoint()); // 没设置过则按地址推断厂商风格
    }

    public String getRuntimeModel() { return runtimeModel; } // 供管理端读取当前覆盖值
    public void setRuntimeModel(String runtimeModel) { this.runtimeModel = runtimeModel; } // 管理端保存模型时调用
    public String getRuntimeVendor() { return runtimeVendor; } // 供管理端回显
    public void setRuntimeVendor(String runtimeVendor) { this.runtimeVendor = runtimeVendor; } // 管理端切换厂商时调用
    public String getRuntimeEndpoint() { return runtimeEndpoint; } // 供管理端回显（掩码后展示）
    public void setRuntimeEndpoint(String runtimeEndpoint) { this.runtimeEndpoint = runtimeEndpoint; } // 管理端保存地址时调用
    public String getRuntimeApiKey() { return runtimeApiKey; } // 内部使用，接口层不可直接外泄
    public void setRuntimeApiKey(String runtimeApiKey) { this.runtimeApiKey = runtimeApiKey; } // 管理端保存密钥时写入明文

    public int getTimeoutSeconds() { return timeoutSeconds; } // 配置绑定用
    public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; } // 配置绑定用

    /* ---------- 扫描件 OCR（v1.7）：复用同一网关的多模态模型 ---------- */
    private boolean ocrEnabled = true; // 是否允许对扫描件 PDF 做 OCR，默认开启
    private String ocrModel = "global:deepseek-v4.1-flash"; // OCR 使用的多模态模型名（global: 前缀表示走网关内置模型）
    private int ocrMaxPages = 3; // 最多识别前 3 页，控制时延与费用
    private int ocrDpi = 150; // 渲染分辨率：150 DPI 在清晰度与体积间折中

    public boolean isOcrEnabled() { return ocrEnabled; } // 配置绑定用
    public void setOcrEnabled(boolean ocrEnabled) { this.ocrEnabled = ocrEnabled; } // 配置绑定用
    public String getOcrModel() { return ocrModel; } // 配置绑定用
    public void setOcrModel(String ocrModel) { this.ocrModel = ocrModel; } // 配置绑定用
    public int getOcrMaxPages() { return ocrMaxPages; } // 配置绑定用
    public void setOcrMaxPages(int ocrMaxPages) { this.ocrMaxPages = ocrMaxPages; } // 配置绑定用
    public int getOcrDpi() { return ocrDpi; } // 配置绑定用
    public void setOcrDpi(int ocrDpi) { this.ocrDpi = ocrDpi; } // 配置绑定用

    /** OCR 可用：开关打开 + 网关配置完整。 */
    public boolean isOcrUsable() {
        return ocrEnabled && isUsable(); // 没有可用网关时必然无法识别
    }
}
