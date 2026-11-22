package cn.course.airesume.analysis;

import cn.course.airesume.common.ApiResponse;
import cn.course.airesume.common.BizException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 学生端模型清单（v2.7）：供「选择模型」下拉使用。
 *
 * <p>与 {@code /api/admin/ai/models} 的区别：这里只返回模型 id 与展示名，
 * 不返回积分倍率、网关地址等管理端信息；未启用 AI 时返回空列表而不是报错，
 * 前端据此显示「默认 / 无其他模型」。
 */
@RestController
@RequestMapping("/api/ai")
public class AiModelController {
    private final AiSettingsService aiSettingsService;
    private final AiProperties props;

    public AiModelController(AiSettingsService aiSettingsService, AiProperties props) {
        this.aiSettingsService = aiSettingsService;
        this.props = props;
    }

    @GetMapping("/models")
    public ApiResponse<?> models() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("current", props.resolveModel());
        out.put("available", props.isUsable());
        if (!props.isUsable()) {
            out.put("models", List.of());
            out.put("note", "AI 服务未启用或未配置密钥，将使用默认模型");
            return ApiResponse.ok(out);
        }
        try {
            Map<String, Object> raw = aiSettingsService.models(false);
            out.put("models", trim(raw.get("models")));
            out.put("note", String.valueOf(raw.getOrDefault("note", "")));
        } catch (BizException e) {
            out.put("models", List.of());
            out.put("available", false);
            out.put("note", e.getMessage());
        }
        return ApiResponse.ok(out);
    }

    /** 只保留 id 与展示名，去掉管理端才需要的积分倍率等字段。 */
    private static List<Map<String, Object>> trim(Object raw) {
        List<Map<String, Object>> models = new ArrayList<>();
        if (!(raw instanceof List<?> list)) return models;
        for (Object o : list) {
            if (!(o instanceof Map<?, ?> m)) continue;
            String id = String.valueOf(m.get("id"));
            if (id.isBlank() || "null".equals(id)) continue;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id);
            Object name = m.get("name");
            item.put("name", name == null ? id : String.valueOf(name));
            models.add(item);
        }
        return models;
    }
}
