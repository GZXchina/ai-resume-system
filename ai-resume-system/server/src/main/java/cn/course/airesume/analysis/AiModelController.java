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
@RestController // 注册为 REST 控制器，返回值由 Jackson 序列化为 JSON
@RequestMapping("/api/ai") // 该控制器下所有接口的统一前缀，最终路径为 /api/ai/models
public class AiModelController {
    private final AiSettingsService aiSettingsService; // 后台 AI 配置服务：负责真正去网关拉取模型清单
    private final AiProperties props; // 配置属性对象：提供当前生效的模型、地址、可用性判断

    // 构造器注入：Spring 启动时把两个依赖装配进来，字段用 final 保证不可变
    public AiModelController(AiSettingsService aiSettingsService, AiProperties props) {
        this.aiSettingsService = aiSettingsService; // 保存配置服务引用
        this.props = props; // 保存配置属性引用
    }

    @GetMapping("/models") // GET /api/ai/models：学生端下拉读取模型清单
    public ApiResponse<?> models() {
        // 用 LinkedHashMap 拼装响应体，保证 JSON 字段顺序稳定（current → available → models → note）
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("current", props.resolveModel()); // 当前生效模型：运行期设置为准，其次配置文件
        out.put("available", props.isUsable()); // AI 是否可用（启用 + 地址 + 密钥齐全）
        // 不可用时不做远程调用，直接返回空清单：前端据此显示「默认」，避免下拉报错
        if (!props.isUsable()) {
            out.put("models", List.of()); // 空列表：前端判定为「无其他模型」
            out.put("note", "AI 服务未启用或未配置密钥，将使用默认模型"); // 兜底说明文案
            return ApiResponse.ok(out); // 仍是成功响应，只是数据为空（与 500 区分开）
        }
        // 可用时去向网关拉取真实模型列表；网络或业务异常都不应让页面报错，故整段捕获
        try {
            Map<String, Object> raw = aiSettingsService.models(false); // false = 不返回管理端专属字段
            out.put("models", trim(raw.get("models"))); // 裁剪成只含 id/name 的精简列表
            out.put("note", String.valueOf(raw.getOrDefault("note", ""))); // 透传网关给的提示（可能为空串）
        } catch (BizException e) {
            out.put("models", List.of()); // 拉取失败同样降级为空清单
            out.put("available", false); // 顺带把可用性改为 false，前端提示走默认模型
            out.put("note", e.getMessage()); // 用异常信息作为提示，便于演示时看到失败原因
        }
        return ApiResponse.ok(out); // 统一包成 code=0 的成功响应
    }

    /** 只保留 id 与展示名，去掉管理端才需要的积分倍率等字段。 */
    private static List<Map<String, Object>> trim(Object raw) {
        List<Map<String, Object>> models = new ArrayList<>(); // 结果容器，顺序与网关返回一致
        if (!(raw instanceof List<?> list)) return models; // 入参不是列表（null / 其他类型）时直接返回空
        for (Object o : list) { // 逐项清洗
            if (!(o instanceof Map<?, ?> m)) continue; // 非对象元素跳过，避免 ClassCastException
            String id = String.valueOf(m.get("id")); // 取模型 id；缺失时 String.valueOf(null) = "null"
            if (id.isBlank() || "null".equals(id)) continue; // 没有有效 id 的模型对前端无意义，丢弃
            Map<String, Object> item = new LinkedHashMap<>(); // 单项结果，保持 id → name 的字段顺序
            item.put("id", id); // 模型 id：真正下发给分析接口的取值
            Object name = m.get("name"); // 展示名可能缺失
            item.put("name", name == null ? id : String.valueOf(name)); // 缺展示名时回落到 id
            models.add(item); // 收进结果列表
        }
        return models; // 返回精简后的模型列表
    }
}
