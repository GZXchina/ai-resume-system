package cn.course.airesume.job;

import cn.course.airesume.analysis.RuleEngine;
import cn.course.airesume.auth.AuthContext;
import cn.course.airesume.auth.LoginUser;
import cn.course.airesume.common.BizException;
import cn.course.airesume.resume.ResumeDao;
import cn.course.airesume.resume.ResumeService;
import cn.course.airesume.resume.ResumeTextService;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/**
 * 岗位匹配度排序（FR-JOB-02）与多简历对比（FR-JOB-03）。
 * 用与规则分析完全相同的文本口径（ResumeTextService）计算 JD 关键词覆盖率，
 * 覆盖率 = 命中关键词数 / 关键词总数；仅用于排序与横向对比，不写入分析记录。
 */
@Service // 匹配与对比业务，只计算不落库
public class JobMatchService {
    private final JobDao jobDao; // 岗位表访问层
    private final ResumeService resumeService; // 简历服务，主要用于归属校验
    private final ResumeTextService resumeTextService; // 把简历拼成纯文本，供关键词命中判断
    private final ResumeDao resumeDao; // 简历表访问层，对比时需要技能数与项目数

    // 构造器注入四个依赖
    public JobMatchService(JobDao jobDao, ResumeService resumeService,
                           ResumeTextService resumeTextService, ResumeDao resumeDao) {
        this.jobDao = jobDao; // 保存岗位访问层
        this.resumeService = resumeService; // 保存简历服务
        this.resumeTextService = resumeTextService; // 保存简历文本服务
        this.resumeDao = resumeDao; // 保存简历访问层
    }

    // 岗位匹配度排序：以一份简历为基准，给该用户所有岗位打分后倒序
    public Map<String, Object> match(long resumeId, String q) {
        LoginUser me = AuthContext.require(); // 取登录用户
        // 归属校验（BR-USER-02）：只能用自己的简历与岗位做匹配
        resumeService.requireOwn(resumeId, me);
        String text = resumeTextService.build(resumeId).toLowerCase(); // 简历文本统一转小写，后面做不区分大小写的包含判断

        List<Map<String, Object>> rows = new ArrayList<>(); // 收集每个岗位的匹配结果
        for (JobDao.JobRow job : jobDao.listByUser(me.id(), q)) { // 遍历本人岗位（q 为可选的搜索词）
            KeywordHit hit = evaluate(job, text); // 计算该岗位的关键词命中情况与得分
            Map<String, Object> m = new LinkedHashMap<>(); // 单个岗位的结果对象
            m.put("id", String.valueOf(job.id())); // 岗位主键
            m.put("title", job.title()); // 岗位名称
            m.put("company", job.company() == null ? "" : job.company()); // 公司名空值转空串
            m.put("jd", job.jd()); // 岗位描述，前端用于展开查看
            m.put("keywords", hit.keywords()); // 本次参与计算的关键词集合
            m.put("updatedAt", job.updatedAt()); // 更新时间，用于次级排序
            m.put("matchScore", hit.score()); // 匹配得分（0～100）
            m.put("matched", hit.matched()); // 简历中已命中的关键词
            m.put("missing", hit.missing()); // 简历中缺失的关键词，前端可提示补充
            m.put("keywordCount", hit.keywords().size()); // 关键词总数
            m.put("keywordSource", hit.fallback() ? "jd" : "manual"); // 关键词来源：手动填写还是从 JD 自动抽取
            rows.add(m); // 加入结果集
        }
        // 排序规则：先按匹配得分倒序；得分相同时按更新时间倒序，保证列表顺序稳定
        rows.sort(Comparator.<Map<String, Object>>comparingInt(m -> (Integer) m.get("matchScore"))
                .reversed()
                .thenComparing(m -> String.valueOf(m.get("updatedAt")), Comparator.reverseOrder()));

        Map<String, Object> result = new LinkedHashMap<>(); // 最终返回结构
        result.put("resumeId", String.valueOf(resumeId)); // 回显基准简历 id，便于前端标注
        result.put("jobs", rows); // 排好序的岗位列表
        return result; // 返回给控制器
    }

    /**
     * 多简历对比（FR-JOB-03）：同一岗位下 2~3 份本人简历的匹配度、完整度与关键词覆盖。
     * 不做业务写入，只返回对比视图所需数据。
     */
    public Map<String, Object> compare(long jobId, List<Long> resumeIds) {
        LoginUser me = AuthContext.require(); // 取登录用户
        JobDao.JobRow job = jobDao.findById(jobId)
                .orElseThrow(() -> new BizException("岗位不存在")); // 岗位必须存在
        if (job.userId() != me.id()) throw new BizException("无权访问该岗位"); // 且必须属于本人
        if (resumeIds == null || resumeIds.size() < 2) throw new BizException("请选择 2~3 份简历进行对比"); // 少于两份没有对比意义
        if (resumeIds.size() > 3) throw new BizException("最多同时对比 3 份简历"); // 超过三份前端展示不下
        List<Long> distinct = new ArrayList<>(new LinkedHashSet<>(resumeIds)); // 用 LinkedHashSet 去重且保留原有顺序
        if (distinct.size() != resumeIds.size()) throw new BizException("请勿重复选择同一份简历"); // 数量变化说明有重复

        List<Map<String, Object>> items = new ArrayList<>(); // 收集每份简历的对比数据
        for (Long resumeId : distinct) {
            ResumeDao.ResumeRow resume = resumeService.requireOwn(resumeId, me); // 逐份校验归属，防止越权查看他人简历
            KeywordHit hit = evaluate(job, resumeTextService.build(resumeId).toLowerCase()); // 用同一岗位关键词评估该简历
            Map<String, Object> m = new LinkedHashMap<>(); // 单份简历的对比项
            m.put("resumeId", String.valueOf(resume.id())); // 简历主键
            m.put("name", resume.name()); // 简历名称
            m.put("personName", resume.personName()); // 简历中的姓名
            m.put("target", resume.target()); // 求职意向
            m.put("version", resume.version()); // 简历版本号
            m.put("completeness", resume.completeness()); // 简历自身的完整度评分
            m.put("skillCount", resumeDao.listSkills(resumeId).size()); // 技能条目数
            m.put("projectCount", resumeDao.listProjects(resumeId).size()); // 项目条目数
            m.put("matchScore", hit.score()); // 与该岗位的匹配得分
            m.put("matched", hit.matched()); // 已命中的关键词
            m.put("missing", hit.missing()); // 缺失的关键词
            m.put("keywordCount", hit.keywords().size()); // 关键词总数
            m.put("keywordSource", hit.fallback() ? "jd" : "manual"); // 关键词来源标记
            items.add(m); // 加入对比集合
        }
        // 排序：先比匹配度，再比完整度，让最合适的简历排在最前
        items.sort(Comparator.<Map<String, Object>>comparingInt(m -> (Integer) m.get("matchScore"))
                .reversed()
                .thenComparing(m -> (Integer) m.get("completeness"), Comparator.reverseOrder()));

        String bestMatch = String.valueOf(items.get(0).get("resumeId")); // 排序后第一项即匹配度最高的简历
        String bestCompleteness = items.stream()
                .max(Comparator.comparingInt(m -> (Integer) m.get("completeness"))) // 单独找出完整度最高的一份
                .map(m -> String.valueOf(m.get("resumeId"))).orElse(bestMatch); // 取不到时退化为匹配度最高者
        for (Map<String, Object> m : items) {
            m.put("bestMatch", bestMatch.equals(String.valueOf(m.get("resumeId")))); // 标记「匹配度最佳」角标
            m.put("bestCompleteness", bestCompleteness.equals(String.valueOf(m.get("resumeId")))); // 标记「完整度最佳」角标
        }

        Map<String, Object> jobInfo = new LinkedHashMap<>(); // 对比页顶部展示的岗位信息
        jobInfo.put("id", String.valueOf(job.id())); // 岗位主键
        jobInfo.put("title", job.title()); // 岗位名称
        jobInfo.put("company", job.company() == null ? "" : job.company()); // 公司名
        jobInfo.put("keywordCount", items.get(0).get("keywordCount")); // 各简历共用同一岗位，关键词数取任意一项即可
        jobInfo.put("keywordSource", items.get(0).get("keywordSource")); // 关键词来源同理

        Map<String, Object> result = new LinkedHashMap<>(); // 最终返回结构
        result.put("job", jobInfo); // 岗位信息
        result.put("items", items); // 已排好序的简历对比项
        result.put("bestMatchResumeId", bestMatch); // 匹配度最佳的简历 id
        result.put("bestCompletenessResumeId", bestCompleteness); // 完整度最佳的简历 id
        result.put("notes", List.of(
                "匹配度 = 岗位 JD 关键词在该简历中的覆盖率，仅用于横向参考", // 说明一：口径与用途
                "完整度来自简历自身评分，与岗位无关", // 说明二：避免用户误解为岗位相关
                "正式分析结果以「简历分析」任务为准")); // 说明三：指引用户去看完整分析
        return result; // 返回给控制器
    }

    // 核心评估：统计关键词在简历文本中的命中与缺失，并折算成百分制得分
    private KeywordHit evaluate(JobDao.JobRow job, String text) {
        List<String> keywords = splitKeywords(job.keywords()); // 先用手动填写的关键词
        boolean fallback = keywords.isEmpty(); // 没填关键词时走兜底
        if (fallback) keywords = RuleEngine.extractKeywords(job.jd()); // 兜底：从 JD 正文用规则引擎抽取关键词
        List<String> matched = new ArrayList<>(); // 命中的关键词
        List<String> missing = new ArrayList<>(); // 缺失的关键词
        for (String k : keywords) {
            if (k == null || k.isBlank()) continue; // 跳过空关键词，避免污染分母
            if (text.contains(k.trim().toLowerCase())) matched.add(k.trim()); // 简历文本里出现即算命中（两边都已转小写）
            else missing.add(k.trim()); // 否则记为缺失
        }
        int score = keywords.isEmpty() ? 0 : (int) Math.round(matched.size() * 100.0 / keywords.size()); // 覆盖率转百分制并四舍五入
        return new KeywordHit(keywords, matched, missing, score, fallback); // 打包返回
    }

    // 内部结果载体：关键词集合、命中列表、缺失列表、得分、是否走了 JD 兜底
    private record KeywordHit(List<String> keywords, List<String> matched, List<String> missing,
                              int score, boolean fallback) {}

    // 把库里的逗号串拆成关键词列表，顺手去空格并过滤空项
    private static List<String> splitKeywords(String keywords) {
        if (keywords == null || keywords.isBlank()) return new ArrayList<>(); // 空字段直接返回空列表，触发上面的兜底逻辑
        return Arrays.stream(keywords.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList(); // split 后逐项规整
    }
}
