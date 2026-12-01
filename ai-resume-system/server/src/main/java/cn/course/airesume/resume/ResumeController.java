package cn.course.airesume.resume;

import cn.course.airesume.common.ApiResponse;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController // 简历模块的 REST 接口
@RequestMapping("/api/resumes") // 统一前缀，需登录后访问
public class ResumeController {
    private final ResumeService resumeService; // 简历增删改查、导出、版本对比
    private final ResumeImportService resumeImportService; // 简历文件解析导入

    // 构造器注入两个服务
    public ResumeController(ResumeService resumeService, ResumeImportService resumeImportService) {
        this.resumeService = resumeService; // 保存简历服务
        this.resumeImportService = resumeImportService; // 保存导入服务
    }

    /**
     * 简历文件导入（FR-RESUME-04）与 OCR 识别入口（FR-RESUME-05）：解析为草稿，不直接入库。
     * ocr=true 表示请求来自前端「OCR 识别」入口，图片与 PDF 一律交给多模态模型识别。
     */
    @PostMapping("/import")
    public ApiResponse<?> importFile(@RequestParam("file") MultipartFile file,
                                      @RequestParam(value = "ocr", defaultValue = "false") boolean ocr) {
        return ApiResponse.ok(resumeImportService.parse(file, ocr)); // 只做解析并返回草稿，用户确认后才调保存接口
    }

    /** OCR 能力状态（FR-RESUME-05）：供前端入口展示「可用 / 未启用」及原因，不含密钥与网关地址。 */
    @GetMapping("/ocr/status")
    public ApiResponse<?> ocrStatus() {
        return ApiResponse.ok(resumeImportService.ocrStatus()); // 只读，登录后即可访问
    }

    // 简历列表，支持关键词搜索与分页（size=0 表示不分页）
    @GetMapping
    public ApiResponse<?> list(@RequestParam(value = "q", required = false) String q,
                               @RequestParam(value = "page", defaultValue = "0") int page,
                               @RequestParam(value = "size", defaultValue = "0") int size) {
        return ApiResponse.ok(resumeService.list(q, page, size)); // 只返回当前登录用户自己的简历
    }

    // 简历详情（含技能、项目等子表）
    @GetMapping("/{id}")
    public ApiResponse<?> get(@PathVariable long id) {
        return ApiResponse.ok(resumeService.get(id)); // 服务层校验归属
    }

    // 新建简历
    @PostMapping
    public ApiResponse<?> create(@RequestBody Map<String, Object> payload) {
        return ApiResponse.ok(resumeService.save(payload)); // payload 无 id 时走插入
    }

    // 修改简历
    @PutMapping("/{id}")
    public ApiResponse<?> update(@PathVariable long id, @RequestBody Map<String, Object> payload) {
        payload.put("id", id); // 用路径 id 覆盖请求体，防止越权改他人简历
        return ApiResponse.ok(resumeService.save(payload)); // 复用 save，有 id 时走更新并生成新版本
    }

    // 版本历史列表
    @GetMapping("/{id}/versions")
    public ApiResponse<?> versions(@PathVariable long id) {
        return ApiResponse.ok(resumeService.listVersions(id)); // 按时间倒序返回历史快照
    }

    /** 批量删除（也用于单份删除）：body 里传 ids 数组。 */
    @PostMapping("/batch-delete")
    public ApiResponse<?> deleteBatch(@RequestBody Map<String, Object> payload) {
        return ApiResponse.ok(resumeService.deleteBatch(parseIds(payload.get("ids")))); // 返回成功与跳过数量
    }

    /** 导出为 Markdown（默认）或纯文本，返回内容由前端触发下载。 */
    @GetMapping("/{id}/export")
    public ApiResponse<?> export(@PathVariable long id,
                                 @RequestParam(value = "format", defaultValue = "md") String format) {
        return ApiResponse.ok(resumeService.export(id, format)); // 内容以字符串返回，由前端生成文件下载
    }

    /** 兼容前端传 ["1","2"] 或 [1,2] 两种写法。 */
    private static java.util.List<Long> parseIds(Object raw) {
        java.util.List<Long> ids = new java.util.ArrayList<>(); // 收集解析后的主键
        if (raw instanceof java.util.List<?> list) { // 只有数组类型才处理，其他类型返回空列表
            for (Object o : list) {
                if (o == null) continue; // 跳过 null 元素
                try {
                    ids.add(Long.valueOf(String.valueOf(o).trim())); // 统一先转字符串再转数字，兼容数字与字符串两种写法
                } catch (NumberFormatException ignored) {
                    // 非法 id 直接跳过，由 Service 统计 skipped
                }
            }
        }
        return ids; // 返回解析结果
    }

    // 版本对比：比较同一简历两个版本号的差异
    @GetMapping("/{id}/versions/compare")
    public ApiResponse<?> compare(@PathVariable long id,
                                  @RequestParam int a, @RequestParam int b) {
        return ApiResponse.ok(resumeService.compare(id, a, b)); // a、b 为两个版本号
    }
}
