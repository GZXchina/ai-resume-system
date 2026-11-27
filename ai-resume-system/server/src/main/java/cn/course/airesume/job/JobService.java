package cn.course.airesume.job;

import cn.course.airesume.auth.AuthContext;
import cn.course.airesume.auth.LoginUser;
import cn.course.airesume.common.BizException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** 岗位与 JD 管理（FR-JOB-01）。校验口径：岗位名称必填 ≤50 字，JD 必填 10～5000 字。 */
@Service // 岗位业务逻辑，负责参数校验与归属校验
public class JobService {
    private final JobDao jobDao; // 岗位表访问层

    // 注入岗位访问层
    public JobService(JobDao jobDao) { this.jobDao = jobDao; }

    // 列表：只返回当前登录用户自己的岗位
    public List<Map<String, Object>> list(String q) {
        LoginUser me = AuthContext.require(); // 取登录用户，未登录直接抛异常
        return jobDao.listByUser(me.id(), q).stream().map(JobService::toClient).toList(); // 先查库再统一转成前端结构
    }

    // 详情：先校验归属再返回
    public Map<String, Object> get(long id) {
        LoginUser me = AuthContext.require(); // 取登录用户
        return toClient(requireOwn(id, me)); // requireOwn 内部会校验岗位是否属于本人
    }

    // 保存（新增或更新由 payload 里是否有 id 决定）
    public Map<String, Object> save(Map<String, Object> payload) {
        LoginUser me = AuthContext.require(); // 取登录用户，新岗位要绑定到该用户
        String title = str(payload.get("title")); // 岗位名称，统一去空格
        String company = str(payload.get("company")); // 公司名称，可为空
        String jd = str(payload.get("jd")); // 岗位描述正文
        List<String> keywords = new ArrayList<>(); // 技能关键词集合
        if (payload.get("keywords") instanceof List<?> list) {
            for (Object o : list) {
                String k = str(o); // 逐个转成字符串并去空格
                if (!k.isEmpty()) keywords.add(k); // 丢掉空关键词，避免拼出多余逗号
            }
        }

        if (title.isEmpty()) throw new BizException("岗位名称不能为空"); // 名称必填
        if (title.length() > 50) throw new BizException("岗位名称不能超过 50 字"); // 与库字段长度对齐
        if (company.length() > 50) throw new BizException("公司名称不能超过 50 字"); // 与库字段长度对齐
        if (jd.length() < 10) throw new BizException("JD 文本不能少于 10 字"); // 太短的 JD 无法做关键词匹配
        if (jd.length() > 5000) throw new BizException("JD 文本不能超过 5000 字"); // 防止超大文本拖慢分析
        String keywordStr = String.join(",", keywords); // 关键词统一用逗号拼成字符串存一个字段
        if (keywordStr.length() > 500) throw new BizException("技能关键词总长度不能超过 500 字"); // 与库字段长度对齐

        Long id = payload.get("id") == null || String.valueOf(payload.get("id")).isBlank()
                ? null : Long.valueOf(String.valueOf(payload.get("id"))); // 前端可能传空串，需先判空再转型

        if (id == null) {
            long newId = jobDao.insert(me.id(), title, company, jd, keywordStr); // 无 id：新增
            if (newId < 0) throw new BizException("保存失败，请稍后重试"); // 插入失败
            return toClient(jobDao.findById(newId).orElseThrow()); // 回读刚插入的记录，保证返回的是库里的最终值
        }
        JobDao.JobRow existing = requireOwn(id, me); // 有 id：先确认该岗位属于本人，防止越权覆盖
        jobDao.update(existing.id(), title, company, jd, keywordStr); // 执行更新
        return toClient(jobDao.findById(existing.id()).orElseThrow()); // 回读更新后的记录返回
    }

    // 归属校验：岗位必须存在且属于当前用户
    public JobDao.JobRow requireOwn(long jobId, LoginUser me) {
        JobDao.JobRow j = jobDao.findById(jobId)
                .orElseThrow(() -> new BizException("岗位不存在")); // 不存在直接报错
        if (j.userId() != me.id()) throw new BizException("无权访问该岗位"); // 存在但不属于本人：按越权拒绝
        return j; // 校验通过返回岗位记录
    }

    // 把库里的岗位行转成前端约定的 JSON 结构
    static Map<String, Object> toClient(JobDao.JobRow j) {
        Map<String, Object> m = new LinkedHashMap<>(); // 保证字段顺序稳定
        m.put("id", String.valueOf(j.id())); // 主键转字符串，避免前端精度问题
        m.put("title", j.title()); // 岗位名称
        m.put("company", j.company() == null ? "" : j.company()); // 空公司名转空串，前端无需判 null
        m.put("jd", j.jd()); // 岗位描述正文
        m.put("keywords", j.keywords() == null || j.keywords().isBlank()
                ? List.of()
                : Arrays.stream(j.keywords().split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList()); // 把逗号串还原成数组，顺手过滤空项
        m.put("updatedAt", j.updatedAt()); // 已格式化的更新时间
        return m; // 返回组装结果
    }

    // 任意对象转去空格字符串，null 视为空串，简化上面的取参代码
    private static String str(Object o) { return o == null ? "" : String.valueOf(o).trim(); }
}
