package cn.course.airesume.analysis;

// JUnit 5 静态断言导入：直接写 assertEquals(...)，失败时能给出期望值与实际值
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

// 被测服务（提供 normalizeModel 静态方法）与校验失败时抛出的业务异常
import cn.course.airesume.common.BizException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 学生端选模型时的入参校验（v2.7）。 */
// 模型名校验的单元测试：只测纯函数，不启动 Spring 容器，执行快、可离线跑
class AnalysisModelValidationTest {

    // 空输入统一归一为 null，表示「沿用默认模型」
    @Test
    @DisplayName("未选择模型时返回 null，表示沿用默认模型")
    void blankMeansDefault() {
        // null 原样返回 null
        assertNull(AnalysisService.normalizeModel(null));
        // 空串归一为 null
        assertNull(AnalysisService.normalizeModel(""));
        // 纯空格同样视为未设置（先去首尾空格再判断）
        assertNull(AnalysisService.normalizeModel("   "));
    }

    // 网关里常见的几种模型命名风格都应被接受
    @Test
    @DisplayName("网关常见模型名允许通过，并去掉首尾空格")
    void acceptsGatewayModelNames() {
        // 首尾空格被去掉，其余部分保持原样
        assertEquals("cn:deepseek-v4.1-flash", AnalysisService.normalizeModel(" cn:deepseek-v4.1-flash "));
        // global: 前缀（境外模型）
        assertEquals("global:glm-5.3-flash", AnalysisService.normalizeModel("global:glm-5.3-flash"));
        // OpenAI 风格短名
        assertEquals("gpt-4o-mini", AnalysisService.normalizeModel("gpt-4o-mini"));
        // 带斜杠的开源模型路径
        assertEquals("Qwen/Qwen2.5-7B", AnalysisService.normalizeModel("Qwen/Qwen2.5-7B"));
        // 带下划线与版本号的模型名
        assertEquals("llama3.1_8b", AnalysisService.normalizeModel("llama3.1_8b"));
    }

    // 长度上限：超过 80 字符视为非法，避免超长串写入 model 列
    @Test
    @DisplayName("超长模型名被拒绝")
    void rejectsTooLong() {
        // 断言抛出业务异常（而不是静默截断或返回 null）
        BizException e = assertThrows(BizException.class,
                // 81 个 a，刚好越界 1 个字符
                () -> AnalysisService.normalizeModel("a".repeat(81)));
        // 错误信息里带出上限 80，前端可直接提示用户
        assertTrue(e.getMessage().contains("80"), e.getMessage());
    }

    // 字符白名单：模型名只允许约定的安全字符
    @Test
    @DisplayName("包含空格或特殊字符的模型名被拒绝")
    void rejectsIllegalCharacters() {
        // 中间带空格
        assertThrows(BizException.class, () -> AnalysisService.normalizeModel("gpt 4o"));
        // 带分号，模拟注入 SQL 片段的尝试
        assertThrows(BizException.class, () -> AnalysisService.normalizeModel("model;drop"));
        // 带尖括号，模拟注入 HTML/脚本的尝试
        assertThrows(BizException.class, () -> AnalysisService.normalizeModel("<script>"));
    }
// 类结束（未写 public：JUnit 5 允许包级可见的测试类）
}
