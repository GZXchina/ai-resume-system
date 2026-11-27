package cn.course.airesume.customapi;

import cn.course.airesume.common.ApiResponse;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 学生端自定义 API 配置与调用接口（v2.0）。
 *
 * <p>返回体沿用全局约定 {@code {code:0,data}} / {@code {code:1,message}}；
 * 调用类接口即使目标返回 4xx/5xx 也按 {@code code:0} 返回，由 data.ok / data.status 表达结果。
 */
@RestController // 学生端自定义 API 模块的接口
@RequestMapping("/api/user-apis") // 统一前缀，需登录，且只能操作本人配置（服务层按 user_id 过滤）
public class UserApiController {
    private final UserApiConfigService service; // 配置管理 + 实际调用

    // 构造器注入业务服务
    public UserApiController(UserApiConfigService service) {
        this.service = service; // 保存引用
    }

    /** 列表：支持关键字、分组、标签过滤，同时返回可选分组与标签。 */
    @GetMapping
    public ApiResponse<?> list(@RequestParam(value = "q", required = false) String q,
                               @RequestParam(value = "group", required = false) String group,
                               @RequestParam(value = "tag", required = false) String tag) {
        return ApiResponse.ok(service.list(q, group, tag)); // 三个条件都可为空，空则不参与过滤
    }

    // 单个配置详情（含请求头、参数等，敏感值已脱敏）
    @GetMapping("/{id}")
    public ApiResponse<?> get(@PathVariable long id) {
        return ApiResponse.ok(service.get(id)); // 服务层校验归属
    }

    // 新建配置
    @PostMapping
    public ApiResponse<?> create(@RequestBody Map<String, Object> payload) {
        payload.remove("id"); // 新建必须由数据库生成主键，先剔除前端可能带来的 id
        return ApiResponse.ok(service.save(payload)); // 走统一的保存逻辑
    }

    // 修改配置
    @PutMapping("/{id}")
    public ApiResponse<?> update(@PathVariable long id, @RequestBody Map<String, Object> payload) {
        payload.put("id", id); // 用路径 id 覆盖请求体，防止越权改他人配置
        return ApiResponse.ok(service.save(payload)); // 走统一的保存逻辑
    }

    // 删除配置
    @DeleteMapping("/{id}")
    public ApiResponse<?> remove(@PathVariable long id) {
        service.remove(id); // 服务层校验归属后删除
        return ApiResponse.ok(Map.of("id", String.valueOf(id))); // 回显被删主键
    }

    /** 复制配置项，名称自动追加「副本」并按需编号。 */
    @PostMapping("/{id}/duplicate")
    public ApiResponse<?> duplicate(@PathVariable long id) {
        return ApiResponse.ok(service.duplicate(id)); // 返回新配置的完整内容
    }

    /** 测试当前表单内容（不保存）。 */
    @PostMapping("/test")
    public ApiResponse<?> test(@RequestBody Map<String, Object> payload) {
        return ApiResponse.ok(service.test(payload)); // 用未落库的表单直接发一次请求
    }

    /** 侦测网关可用模型（临时请求，不落库）。 */
    @PostMapping("/discover-models")
    public ApiResponse<?> discoverModels(@RequestBody Map<String, Object> payload) {
        return ApiResponse.ok(service.discoverModels(payload)); // 便于用户选模型时不用手输名称
    }

    /** 调用已保存配置；body 可传 params / headers / body 覆盖项。 */
    @PostMapping("/{id}/invoke")
    public ApiResponse<?> invoke(@PathVariable long id,
                                 @RequestBody(required = false) Map<String, Object> overrides) {
        return ApiResponse.ok(service.invoke(id, overrides)); // overrides 可为空，此时完全按已保存配置调用
    }
}
