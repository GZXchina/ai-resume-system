package cn.course.airesume.analysis;

import cn.course.airesume.common.ApiResponse;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController // 声明为 REST 控制器，方法返回值自动序列化为 JSON
@RequestMapping("/api/analyses") // 分析任务资源根路径：学生端「简历分析」相关接口都挂在这里
public class AnalysisController {
    private final AnalysisService analysisService; // 分析任务主流程服务：建任务、查任务、反馈、生成新版本
    private final InterviewService interviewService; // 模拟面试题服务：基于已完成的分析结果出题

    // 构造器注入两个服务，字段 final 保证运行期不被替换
    public AnalysisController(AnalysisService analysisService, InterviewService interviewService) {
        this.analysisService = analysisService; // 保存分析服务引用
        this.interviewService = interviewService; // 保存面试题服务引用
    }

    @PostMapping // POST /api/analyses：新建一次分析任务（body 含 resumeId、jobId、model、demo 等）
    public ApiResponse<?> create(@RequestBody Map<String, Object> body) {
        return ApiResponse.ok(analysisService.create(body)); // 业务异常由全局异常处理器转成统一错误码
    }

    @GetMapping // GET /api/analyses?status=&q=：分析记录列表，支持按状态与关键词筛选
    public ApiResponse<?> list(@RequestParam(value = "status", required = false) String status,
                               @RequestParam(value = "q", required = false) String q) {
        // required=false 表示两个参数都可省略；为空时由 service 决定是否加过滤条件
        return ApiResponse.ok(analysisService.list(status, q)); // 返回列表数据
    }

    @GetMapping("/{id}") // GET /api/analyses/{id}：查询单个任务，前端轮询进度就用这个接口
    public ApiResponse<?> get(@PathVariable String id) {
        return ApiResponse.ok(analysisService.get(id)); // id 从路径变量取，含归属校验（只能看自己的）
    }

    @PostMapping("/{id}/feedback") // POST /api/analyses/{id}/feedback：提交「有用 / 无用」反馈
    public ApiResponse<?> feedback(@PathVariable String id, @RequestBody Map<String, String> body) {
        // body 形如 {type: "useful"|"useless", note: "可选备注"}
        return ApiResponse.ok(analysisService.feedback(id, body)); // 返回落库后的反馈对象
    }

    @PostMapping("/{id}/versions") // POST /api/analyses/{id}/versions：采纳建议，生成简历新版本
    public ApiResponse<?> createVersion(@PathVariable String id, @RequestBody Map<String, Object> body) {
        // body 含 note（必填说明）、summary、skills、projects，用于覆盖新版本快照
        return ApiResponse.ok(analysisService.createVersion(id, body)); // 返回新版本号等信息
    }

    /** 模拟面试题生成（FR-INTERVIEW-01），仅本人成功的分析任务可用。 */
    @PostMapping("/{id}/interview") // POST /api/analyses/{id}/interview：按任务结果生成面试题
    public ApiResponse<?> interview(@PathVariable String id) {
        // 不接收请求体：题目完全由该任务的简历/岗位/建议内容推导，避免前端传参被篡改
        return ApiResponse.ok(interviewService.generate(id)); // 返回按类别分组的问题列表
    }
}
