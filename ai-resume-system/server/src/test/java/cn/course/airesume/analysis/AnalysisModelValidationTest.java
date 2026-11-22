package cn.course.airesume.analysis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import cn.course.airesume.common.BizException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 学生端选模型时的入参校验（v2.7）。 */
class AnalysisModelValidationTest {

    @Test
    @DisplayName("未选择模型时返回 null，表示沿用默认模型")
    void blankMeansDefault() {
        assertNull(AnalysisService.normalizeModel(null));
        assertNull(AnalysisService.normalizeModel(""));
        assertNull(AnalysisService.normalizeModel("   "));
    }

    @Test
    @DisplayName("网关常见模型名允许通过，并去掉首尾空格")
    void acceptsGatewayModelNames() {
        assertEquals("cn:deepseek-v4.1-flash", AnalysisService.normalizeModel(" cn:deepseek-v4.1-flash "));
        assertEquals("global:glm-5.3-flash", AnalysisService.normalizeModel("global:glm-5.3-flash"));
        assertEquals("gpt-4o-mini", AnalysisService.normalizeModel("gpt-4o-mini"));
        assertEquals("Qwen/Qwen2.5-7B", AnalysisService.normalizeModel("Qwen/Qwen2.5-7B"));
        assertEquals("llama3.1_8b", AnalysisService.normalizeModel("llama3.1_8b"));
    }

    @Test
    @DisplayName("超长模型名被拒绝")
    void rejectsTooLong() {
        BizException e = assertThrows(BizException.class,
                () -> AnalysisService.normalizeModel("a".repeat(81)));
        assertTrue(e.getMessage().contains("80"), e.getMessage());
    }

    @Test
    @DisplayName("包含空格或特殊字符的模型名被拒绝")
    void rejectsIllegalCharacters() {
        assertThrows(BizException.class, () -> AnalysisService.normalizeModel("gpt 4o"));
        assertThrows(BizException.class, () -> AnalysisService.normalizeModel("model;drop"));
        assertThrows(BizException.class, () -> AnalysisService.normalizeModel("<script>"));
    }
}
