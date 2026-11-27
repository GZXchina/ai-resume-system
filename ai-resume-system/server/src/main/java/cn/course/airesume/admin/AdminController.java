package cn.course.airesume.admin;

import cn.course.airesume.analysis.AiSettingsService;
import cn.course.airesume.common.ApiResponse;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController // 后台管理接口
@RequestMapping("/api/admin") // 该前缀已被拦截器限定为仅管理员可访问
public class AdminController {
    private final AdminService adminService; // 用户管理、任务列表、统计
    private final AiSettingsService aiSettingsService; // AI 配置读写与连通性测试

    // 构造器注入两个服务
    public AdminController(AdminService adminService, AiSettingsService aiSettingsService) {
        this.adminService = adminService; // 保存管理服务
        this.aiSettingsService = aiSettingsService; // 保存 AI 配置服务
    }

    // 用户列表，支持按账号/昵称搜索
    @GetMapping("/users")
    public ApiResponse<?> users(@RequestParam(value = "q", required = false) String q) {
        return ApiResponse.ok(adminService.users(q)); // 返回脱敏后的用户信息（不含密码散列）
    }

    // 启用/禁用账号：PATCH 语义只改状态字段，不需要提交完整用户信息
    @PatchMapping("/users/{id}/status")
    public ApiResponse<?> toggleUser(@PathVariable long id) {
        return ApiResponse.ok(adminService.toggleUser(id)); // 服务层负责在 ACTIVE / DISABLED 之间切换并吊销凭证
    }

    // 全平台分析任务列表，可按状态与关键词过滤
    @GetMapping("/analyses")
    public ApiResponse<?> tasks(@RequestParam(value = "status", required = false) String status,
                                @RequestParam(value = "q", required = false) String q) {
        return ApiResponse.ok(adminService.tasks(status, q)); // status 为空表示不限状态
    }

    // 概览统计：用户数、任务数、成功率等
    @GetMapping("/stats")
    public ApiResponse<?> stats() {
        return ApiResponse.ok(adminService.stats()); // 供后台首页卡片展示
    }

    /** 质量与反馈统计（FR-STAT-02）：反馈有用率、方式分布、降级次数、Top 缺失关键词。 */
    @GetMapping("/quality")
    public ApiResponse<?> quality() {
        return ApiResponse.ok(adminService.quality()); // 供质量看板展示
    }

    /** AI 模型清单（FR-ADMIN-03）：服务端代理网关 /models，密钥不出后端。 */
    @GetMapping("/ai/models")
    public ApiResponse<?> aiModels(@RequestParam(value = "refresh", defaultValue = "false") boolean refresh) {
        return ApiResponse.ok(aiSettingsService.models(refresh)); // refresh=true 时绕过缓存，强制重新拉取
    }

    /** 当前分析模型设置。 */
    @GetMapping("/ai/settings")
    public ApiResponse<?> aiSettings() {
        return ApiResponse.ok(aiSettingsService.settings()); // 密钥只返回是否已配置与掩码，不回传明文
    }

    /** 厂商清单（v1.9）：默认地址、默认模型、密钥格式与获取指引，供前端下拉与实时校验使用。 */
    @GetMapping("/ai/vendors")
    public ApiResponse<?> aiVendors() {
        return ApiResponse.ok(aiSettingsService.vendors()); // 静态清单，不涉及用户数据
    }

    /** 连通性测试（v1.9）：不落库，仅用提交的厂商/地址/密钥探测是否可用。 */
    @PostMapping("/ai/test")
    public ApiResponse<?> testAiSettings(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(aiSettingsService.testConnection(body)); // 保存前先测通，避免存下不可用的配置
    }

    /**
     * 保存 AI 配置。
     * 兼容两种请求：仅含 model 时沿用 v1.7 的「切换模型」语义；
     * 含 vendor/endpoint/apiKey/clearApiKey 任一字段时按 v1.9 厂商配置处理（校验 + 连通性测试 + 加密落库）。
     */
    @PutMapping("/ai/settings")
    public ApiResponse<?> saveAiSettings(@RequestBody Map<String, Object> body) {
        boolean vendorMode = body.containsKey("vendor") || body.containsKey("endpoint")
                || body.containsKey("apiKey") || body.containsKey("clearApiKey"); // 出现任一厂商字段就判定为新版请求
        if (vendorMode) return ApiResponse.ok(aiSettingsService.updateSettings(body)); // 新版：走完整校验与加密保存
        Object v = body.get("model");
        return ApiResponse.ok(aiSettingsService.updateModel(v == null ? "" : String.valueOf(v))); // 旧版：只切模型，null 转空串
    }
}
