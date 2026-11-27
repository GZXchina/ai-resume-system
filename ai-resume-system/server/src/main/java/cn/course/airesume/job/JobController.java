package cn.course.airesume.job;

import cn.course.airesume.common.ApiResponse;
import cn.course.airesume.common.BizException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController // 岗位模块的 REST 接口
@RequestMapping("/api/jobs") // 统一前缀，需登录才能访问
public class JobController {
    private final JobService jobService; // 岗位增删改查业务
    private final JobMatchService jobMatchService; // 岗位与简历的匹配/对比业务

    // 构造器注入两个业务服务
    public JobController(JobService jobService, JobMatchService jobMatchService) {
        this.jobService = jobService; // 保存岗位服务
        this.jobMatchService = jobMatchService; // 保存匹配服务
    }

    // 岗位列表，支持按关键词模糊搜索
    @GetMapping
    public ApiResponse<?> list(@RequestParam(value = "q", required = false) String q) {
        return ApiResponse.ok(jobService.list(q)); // 只返回当前登录用户自己的岗位
    }

    /** 岗位匹配度排序（FR-JOB-02）：按本人简历与各岗位 JD 关键词覆盖率倒序。 */
    @GetMapping("/match")
    public ApiResponse<?> match(@RequestParam long resumeId,
                                @RequestParam(value = "q", required = false) String q) {
        return ApiResponse.ok(jobMatchService.match(resumeId, q)); // 以指定简历为基准计算所有岗位的匹配分
    }

    /** 多简历对比（FR-JOB-03）：同一岗位下 2~3 份本人简历横向对比。 */
    @GetMapping("/{id}/resumes/compare")
    public ApiResponse<?> compareResumes(@PathVariable long id,
                                         @RequestParam(required = false) String resumeIds) {
        if (resumeIds == null || resumeIds.isBlank()) throw new BizException("请选择 2~3 份简历进行对比"); // 至少要有简历 id
        List<Long> ids = new ArrayList<>(); // 收集解析后的简历主键
        for (String part : resumeIds.split(",")) { // 前端以逗号分隔传递多个 id
            if (part.isBlank()) continue; // 忽略连续逗号产生的空段
            try {
                ids.add(Long.parseLong(part.trim())); // 去空格后转数字
            } catch (NumberFormatException e) {
                throw new BizException("简历参数格式不正确"); // 非数字说明参数被篡改，直接拒绝
            }
        }
        return ApiResponse.ok(jobMatchService.compare(id, ids)); // 由业务层校验份数与归属后再对比
    }

    // 岗位详情
    @GetMapping("/{id}")
    public ApiResponse<?> get(@PathVariable long id) {
        return ApiResponse.ok(jobService.get(id)); // 业务层会校验该岗位是否属于当前用户
    }

    // 新建岗位
    @PostMapping
    public ApiResponse<?> create(@RequestBody Map<String, Object> payload) {
        return ApiResponse.ok(jobService.save(payload)); // 复用 save：payload 无 id 时走插入
    }

    // 修改岗位
    @PutMapping("/{id}")
    public ApiResponse<?> update(@PathVariable long id, @RequestBody Map<String, Object> payload) {
        payload.put("id", id); // 用路径上的 id 覆盖请求体，避免两者不一致造成越权改他人数据
        return ApiResponse.ok(jobService.save(payload)); // 复用 save：payload 有 id 时走更新
    }
}
