package cn.course.airesume.analysis;

import cn.course.airesume.auth.AuthContext;
import cn.course.airesume.auth.LoginUser;
import cn.course.airesume.common.BizException;
import cn.course.airesume.job.JobDao;
import cn.course.airesume.resume.ResumeDao;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;

/**
 * 模拟面试题生成（FR-INTERVIEW-01）。
 * 基于已成功的分析任务、岗位 JD 关键词与简历项目经历，用模板组合出结构化面试题；
 * 不调用大模型、不落库，同一任务每次生成的题目一致，便于课堂演示与复述练习。
 */
@Service // 业务服务层：被 AnalysisController 注入调用
public class InterviewService {
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"); // 生成时间统一格式化到分钟

    private final AnalysisDao analysisDao; // 读分析任务，用状态/分数/缺失词作为出题依据
    private final JobDao jobDao; // 读岗位，取 JD 关键词与公司名
    private final ResumeDao resumeDao; // 读简历项目经历，用于项目深挖题

    // 构造器注入三个 DAO：本服务只读不写，所有数据都来自既有记录
    public InterviewService(AnalysisDao analysisDao, JobDao jobDao, ResumeDao resumeDao) {
        this.analysisDao = analysisDao; // 保存分析任务 DAO
        this.jobDao = jobDao; // 保存岗位 DAO
        this.resumeDao = resumeDao; // 保存简历 DAO
    }

    // 入口：按任务号生成面试题，返回可直接给前端渲染的结构化数据
    public Map<String, Object> generate(String taskId) {
        LoginUser me = AuthContext.require(); // 取当前登录用户；未登录会直接抛出未授权异常
        AnalysisDao.TaskRow task = analysisDao.findById(taskId) // 按任务号查记录
                .orElseThrow(() -> new BizException("分析任务不存在")); // 不存在时给业务异常（统一错误码）
        if (task.userId() != me.id()) throw new BizException("无权访问该分析记录"); // 归属校验：只能看自己的任务
        if (!"SUCCESS".equals(task.status())) throw new BizException("仅成功的分析可以生成模拟面试题"); // 失败/进行中的任务没有可用内容

        JobDao.JobRow job = jobDao.findById(task.jobId()) // 取任务关联的岗位
                .orElseThrow(() -> new BizException("岗位不存在，无法生成面试题")); // 岗位被删则无法出题

        List<String> keywords = split(job.keywords()); // 岗位关键词（逗号分隔字符串 → 列表）
        if (keywords.isEmpty()) keywords = RuleEngine.extractKeywords(job.jd()); // 未填关键词时从 JD 正文兜底抽取
        List<String> missing = split(task.missingKeywords()); // 上次分析算出的「简历未覆盖关键词」
        // 未覆盖的关键词优先提问，其次才是已覆盖的关键词
        Set<String> ordered = new LinkedHashSet<>(missing); // LinkedHashSet：天然去重且保留插入顺序
        ordered.addAll(keywords); // 追加已覆盖关键词，排到队列尾部

        List<Map<String, String>> questions = new ArrayList<>(); // 题目容器，元素为 {category, question, tip}
        addProjectQuestions(task.resumeId(), questions); // 第一类：项目经历深挖（来自简历）
        addKeywordQuestions(ordered, missing, questions); // 第二类：技术深挖（来自 JD 关键词）
        addMatchQuestions(task, job, questions); // 第三类：动机匹配 + 反问环节

        Map<String, Object> result = new LinkedHashMap<>(); // 响应体，字段顺序固定便于前端与联调
        result.put("taskId", task.id()); // 来源任务号
        result.put("resumeName", task.resumeName()); // 简历名，用于弹窗副标题
        result.put("jobTitle", task.jobTitle()); // 岗位名，用于弹窗副标题
        result.put("generatedAt", LocalDateTime.now().format(TS)); // 生成时间（不落库，仅展示）
        result.put("mode", "rule"); // 标记为模板生成，前端据此显示「规则模板生成」
        result.put("questions", questions); // 题目列表
        return result; // 返回给控制器
    }

    /** 项目经历深挖：优先取前两个有标题的项目，避免泛泛而谈。 */
    private void addProjectQuestions(long resumeId, List<Map<String, String>> out) {
        List<ResumeDao.Project> projects = resumeDao.listProjects(resumeId).stream() // 取该简历的全部项目
                .filter(p -> p.title() != null && !p.title().isBlank()) // 过滤掉没有标题的脏数据
                .limit(2) // 最多两个项目，题量可控
                .toList(); // 收集为不可变列表
        if (projects.isEmpty()) { // 没有可用项目时只给一道通用题，保证弹窗不空
            out.add(q("项目经历", "请介绍一段你最有代表性的项目经历：背景、你的职责和最终结果。",
                    "按 STAR 组织；结果尽量量化（耗时、QPS、数据量、覆盖率）。"));
            return; // 没有项目就不继续往下出题
        }
        for (ResumeDao.Project p : projects) { // 每个项目出两道题：介绍题 + 难点取舍题
            String title = p.title().trim(); // 项目名去掉首尾空格后嵌进题干
            out.add(q("项目经历", "请用 2 分钟介绍「" + title + "」：项目要解决什么问题，你具体负责哪部分？",
                    "先讲背景与目标，再讲你的职责边界，避免把团队成果说成个人成果。"));
            out.add(q("项目经历", "「" + title + "」中你遇到的最大技术难点是什么？当时有哪些备选方案，为什么选最终方案？",
                    "准备一个真实的取舍过程：约束条件 → 备选方案 → 选择理由 → 结果与代价。"));
        }
    }

    /** 技术深挖：围绕 JD 关键词逐个核对掌握程度，未覆盖关键词优先。 */
    private void addKeywordQuestions(Set<String> ordered, List<String> missing, List<Map<String, String>> out) {
        int i = 0; // 已出题计数
        for (String k : ordered) { // 按「缺失优先」的顺序遍历关键词
            if (i >= 3) break; // 最多 3 道技术题，避免弹窗过长
            boolean gap = missing.contains(k); // 判断该关键词是否属于简历未覆盖项
            if (gap) {
                // 缺失关键词：追问是否接触过 + 如何补齐，防止候选人虚构
                out.add(q("技术深挖", "JD 要求「" + k + "」，但简历中没有体现。你是否接触过？如果接触过，请说明使用场景；如果没有，打算如何补齐？",
                        "如实回答，不要虚构经历；给出可验证的学习计划（课程、练手项目、时间点）。"));
            } else {
                // 已覆盖关键词：追问具体用法与局限，检验是否真懂
                out.add(q("技术深挖", "简历中提到了「" + k + "」，请结合具体项目说明你的使用方式，以及它在该场景下的局限。",
                        "准备「用法 + 原理 + 踩坑 + 边界」四层，能说出局限比只背优点更可信。"));
            }
            i++; // 计数自增
        }
    }

    /** 动机与匹配度、反问环节。 */
    private void addMatchQuestions(AnalysisDao.TaskRow task, JobDao.JobRow job, List<Map<String, String>> out) {
        // 岗位显示名：有公司名时拼成「岗位（公司）」，公司为空则只显示岗位
        String jobName = job.title() + (job.company() == null || job.company().isBlank() ? "" : "（" + job.company() + "）");
        out.add(q("岗位匹配", "你为什么应聘「" + jobName + "」？请用三点说明你与这个岗位的匹配之处。",
                "每点都要有简历中的事实支撑：技能 + 项目证据 + 求职动机。"));
        if (task.score() != null) { // 仅当分析分数存在时才出这道「自评分」题
            out.add(q("岗位匹配", "如果让你给自己这次简历与岗位的匹配度打分（当前系统评估 " + task.score()
                            + " 分），你会打多少？差距主要在哪里？",
                    "分数不重要，重点是能说清差距和补强路径。"));
        }
        out.add(q("反问环节", "面试最后，你想向面试官了解什么？", // 固定收尾题
                "准备 2~3 个与团队、业务、成长相关的问题，避免只问薪资与加班。"));
    }

    // 统一构造单条题目：固定 category/question/tip 三个字段，前端按 category 分组渲染
    private static Map<String, String> q(String category, String question, String tip) {
        Map<String, String> m = new LinkedHashMap<>(); // 保持字段顺序 category → question → tip
        m.put("category", category); // 题目分类：项目经历 / 技术深挖 / 岗位匹配 / 反问环节
        m.put("question", question); // 题干
        m.put("tip", tip); // 回答提示
        return m; // 返回单题对象
    }

    // 拆分逗号分隔字符串（关键词、缺失词复用）：空值安全、去空格、过滤空项
    private static List<String> split(String text) {
        if (text == null || text.isBlank()) return new ArrayList<>(); // 空串直接给空列表
        return Arrays.stream(text.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList(); // 拆分 → 去空格 → 过滤
    }
}
