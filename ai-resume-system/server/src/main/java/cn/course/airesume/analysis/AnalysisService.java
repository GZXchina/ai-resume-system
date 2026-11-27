package cn.course.airesume.analysis;

import cn.course.airesume.auth.AuthContext;
import cn.course.airesume.auth.LoginUser;
import cn.course.airesume.common.BizException;
import cn.course.airesume.job.JobDao;
import cn.course.airesume.job.JobService;
import cn.course.airesume.resume.ResumeDao;
import cn.course.airesume.resume.ResumeService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 分析任务业务（FR-ANALYSIS-01~04）。
 * 状态机：RUNNING(分析中) → SUCCESS(成功，终态) / FAILED(失败，可重试生成新任务)。
 */
@Service // 业务层：控制器只做参数透传，状态机与事务边界都在这里
public class AnalysisService {
    private static final Logger log = LoggerFactory.getLogger(AnalysisService.class); // 记录创建/执行链路中的异常

    private final AnalysisDao analysisDao; // 分析任务表读写（插入任务、查任务、写反馈）
    private final ResumeService resumeService; // 简历服务：校验归属、加行锁、生成新版本
    private final JobService jobService; // 岗位服务：校验岗位归属
    private final AnalysisRunner runner; // 异步执行器：事务提交后真正跑分析
    private final AiProperties aiProperties; // AI 配置：判断能否走 AI 模式，不能则降级 RULE
    private final ObjectMapper objectMapper; // JSON 序列化器（此处用于统一注入，避免自建实例）
    private final TransactionTemplate txTemplate; // 编程式事务：把「校验 + 查重 + 插入」收进一个事务

    // 构造器注入：txTemplate 用传入的事务管理器现场构造，便于精确控制事务范围
    public AnalysisService(AnalysisDao analysisDao, ResumeService resumeService,
                           JobService jobService, AnalysisRunner runner,
                           AiProperties aiProperties, ObjectMapper objectMapper,
                           PlatformTransactionManager txManager) {
        this.analysisDao = analysisDao; // 保存任务 DAO
        this.resumeService = resumeService; // 保存简历服务
        this.jobService = jobService; // 保存岗位服务
        this.runner = runner; // 保存异步执行器
        this.aiProperties = aiProperties; // 保存 AI 配置
        this.objectMapper = objectMapper; // 保存 JSON 序列化器
        this.txTemplate = new TransactionTemplate(txManager); // 基于 Spring 事务管理器创建事务模板
    }

    /* ---------------- 发起任务 ---------------- */

    public Map<String, Object> create(Map<String, Object> body) {
        LoginUser me = AuthContext.require(); // 取当前登录用户，未登录直接抛未授权
        long resumeId = parseId(body.get("resumeId"), "请选择简历"); // 简历 ID：必填，非数字或空都报业务错
        long jobId = parseId(body.get("jobId"), "请选择岗位"); // 岗位 ID：同上

        // 分析方式：演示可强制规则模式；AI 未启用/未配置完整时自动降级规则模式（BR-ANALYSIS-04）
        boolean demoRule = false; // 演示开关 1：强制规则模式（不调用大模型）
        boolean demoFail = false; // 演示开关 2：模拟分析失败，用于演示失败态与重试
        if (body.get("demo") instanceof Map<?, ?> demo) { // demo 是可选对象，缺失或类型不符时保持默认
            demoRule = "rule".equals(String.valueOf(demo.get("mode"))); // demo.mode == "rule" 时置真
            demoFail = Boolean.parseBoolean(String.valueOf(demo.get("fail"))); // 字符串 "true" 也认
        }
        String mode = (demoRule || !aiProperties.isUsable()) ? "RULE" : "AI"; // 二选一：演示要求或 AI 不可用 → 规则模式
        final String analysisMode = mode; // 转 final 以便在 lambda 中捕获
        final boolean failDemo = demoFail; // 同上，供事务 lambda 使用
        // v2.7：学生可在发起前选模型；留空表示沿用管理端/配置的默认模型
        final String model = normalizeModel(body.get("model")); // 校验模型 ID 白名单，空串归一为 null

        // DR-001：锁定简历行后再检查 RUNNING 并插入，消除并发窗口（BR-ANALYSIS-02）。
        // 事务提交后再触发异步执行，避免异步线程读不到未提交的任务。
        AnalysisDao.TaskRow task = txTemplate.execute(status -> { // 事务体：下面三步要么全成功，要么全回滚
            ResumeDao.ResumeRow resume = resumeService.requireOwnForUpdate(resumeId, me); // SELECT ... FOR UPDATE：锁行防并发重复提交
            JobDao.JobRow job = jobService.requireOwn(jobId, me); // 校验岗位存在且属于当前用户
            if (analysisDao.existsRunning(resumeId)) { // 同一简历只允许一个进行中的任务
                throw new BizException("该简历已有进行中的分析任务，请稍后再试"); // 抛异常触发回滚
            }
            AnalysisDao.TaskRow t = new AnalysisDao.TaskRow( // 组装任务行（字段顺序与表结构一致）
                    ResumeService.uid("a"), me.id(), resumeId, jobId, // 任务号（a 前缀）、用户、简历、岗位
                    resume.name(), job.title() + " · " + (job.company() == null ? "" : job.company()), // 冗余存简历名与「岗位 · 公司」，列表展示免联表
                    "RUNNING", analysisMode, null, 0, null, null, null, null, null, null, failDemo, null, model); // 初始状态与空结果字段，failDemo/model 随任务落库
            analysisDao.insert(t); // 插入任务行
            return t; // 返回给外层使用（事务已提交）
        });
        if (task == null) throw new BizException("创建分析任务失败，请稍后重试"); // 事务返回 null 视为失败
        runner.run(task.id()); // 事务提交后再投递异步执行，保证异步线程能读到任务
        return toClient(analysisDao.findById(task.id()).orElseThrow()); // 重新读库返回最新快照（状态可能已被异步线程推进）
    }

    /* ---------------- 查询 ---------------- */

    public Map<String, Object> get(String id) {
        LoginUser me = AuthContext.require(); // 当前用户
        return toClient(requireOwnTask(id, me)); // 归属校验后转成前端对象
    }

    public List<Map<String, Object>> list(String status, String q) {
        LoginUser me = AuthContext.require(); // 当前用户
        return analysisDao.listByUser(me.id(), dbStatus(status), q).stream() // 按用户查；status 先转成数据库枚举，q 为关键词模糊搜索
                .map(AnalysisService::toClient).toList(); // 逐条转成前端对象，保持列表顺序
    }

    /* ---------------- 反馈（FR-ANALYSIS-04，覆盖式） ---------------- */

    public Map<String, Object> feedback(String id, Map<String, String> body) {
        LoginUser me = AuthContext.require(); // 当前用户
        AnalysisDao.TaskRow t = requireOwnTask(id, me); // 取任务并校验归属
        if (!"SUCCESS".equals(t.status())) throw new BizException("仅成功的分析可以反馈"); // 未完成的任务没有可评价的建议
        String type = body.get("type"); // 反馈类型：useful / useless
        if (!"useful".equals(type) && !"useless".equals(type)) { // 白名单校验，避免脏值入库
            throw new BizException("反馈类型必须为 useful 或 useless");
        }
        String note = body.get("note") == null ? "" : body.get("note").trim(); // 备注可选，null 归一为空串
        if (note.length() > 200) throw new BizException("反馈备注不能超过 200 字"); // 长度上限与前端 maxlength 对齐
        // 数据库统一大写（DR-005），对外 API 保持小写
        String dbType = "useful".equals(type) ? "USEFUL" : "USELESS"; // 入参小写 → 落库大写
        // 每条任务仅保留一条反馈，重复提交覆盖（BR 对应 FR-ANALYSIS-04 异常处理）
        analysisDao.saveFeedback(id, dbType, note); // UPDATE 覆盖写入，不新增行
        AnalysisDao.TaskRow updated = analysisDao.findById(id).orElseThrow(); // 读回落库后的真实值（含时间戳）
        Map<String, Object> m = new LinkedHashMap<>(); // 组装返回体
        m.put("type", "USEFUL".equals(updated.feedbackType()) ? "useful" : "useless"); // 库里的 D 大写 → 前端小写
        m.put("note", updated.feedbackNote() == null ? "" : updated.feedbackNote()); // 备注空值兜底
        m.put("at", updated.feedbackAt()); // 反馈时间，前端直接展示
        return m; // 返回单条反馈对象
    }

    /* ---------------- 采纳建议生成新版本（FR-VERSION-01） ---------------- */

    public Map<String, Object> createVersion(String taskId, Map<String, Object> body) {
        LoginUser me = AuthContext.require(); // 当前用户
        AnalysisDao.TaskRow t = requireOwnTask(taskId, me); // 取任务并校验归属
        if (!"SUCCESS".equals(t.status())) throw new BizException("仅成功的分析可以生成新版本"); // 只有成功任务才有建议可采纳

        String note = body.get("note") == null ? "" : String.valueOf(body.get("note")); // 修改说明（前端必填，这里仍做空值兜底）
        String summary = body.get("summary") == null ? "" : String.valueOf(body.get("summary")); // 个人简介，允许为空表示不修改
        List<String> skills = new ArrayList<>(); // 技能清单：前端传数组，元素逐个 trim
        if (body.get("skills") instanceof List<?> list) { // 类型不符时按「未传」处理
            for (Object o : list) { // 遍历技能项
                String s = String.valueOf(o).trim(); // 转字符串并去空格
                if (!s.isEmpty()) skills.add(s); // 丢弃空项，避免产生空技能标签
            }
        }
        List<ResumeDao.Project> projects = new ArrayList<>(); // 项目列表：前端传对象数组
        if (body.get("projects") instanceof List<?> list) {
            for (Object o : list) { // 逐项转换
                if (o instanceof Map<?, ?> m) { // 只处理对象元素
                    projects.add(new ResumeDao.Project(0, // id 传 0：新增/覆盖时由 DAO 决定真实主键
                            strOf(m.get("title")), strOf(m.get("role")), // 项目名与担任角色
                            strOf(m.get("period")), strOf(m.get("desc")))); // 时间区间与描述
                }
            }
        }
        return resumeService.createVersionFromAnalysis(t.resumeId(), taskId, note, summary, skills, projects); // 委托简历服务写版本快照（含事务）
    }

    /* ---------------- 内部工具 ---------------- */

    // 取任务并校验归属：所有按 ID 操作的入口都先过这道门，防止越权读别人的分析
    private AnalysisDao.TaskRow requireOwnTask(String id, LoginUser me) {
        AnalysisDao.TaskRow t = analysisDao.findById(id) // 按任务号查
                .orElseThrow(() -> new BizException("分析任务不存在")); // 不存在 → 业务异常
        if (t.userId() != me.id()) throw new BizException("无权访问该分析记录"); // 归属不一致 → 拒绝
        return t; // 返回任务行
    }

    /**
     * 校验并归一化前端传入的模型 ID（v2.7）：空值表示沿用默认模型。
     * 只允许字母、数字与 : . _ / - ，与网关常见模型命名一致。
     */
    static String normalizeModel(Object raw) {
        String s = raw == null ? "" : String.valueOf(raw).trim(); // null 与空白都归一成空串
        if (s.isEmpty()) return null; // 空串 → null，表示「不指定，用默认模型」
        if (s.length() > 80) throw new BizException("模型 ID 不能超过 80 个字符"); // 长度上限，防止异常长参数
        if (!s.matches("[A-Za-z0-9:._/\\-]+")) { // 白名单正则：字母数字与 : . _ / -，避免注入奇怪字符
            throw new BizException("模型 ID 只能包含字母、数字与 : . _ / - 字符");
        }
        return s; // 返回校验通过的模型 ID
    }

    private static long parseId(Object v, String emptyMsg) {        if (v == null || String.valueOf(v).isBlank()) throw new BizException(emptyMsg); // 空值：用调用方给的提示文案（如「请选择简历」）
        try {
            return Long.parseLong(String.valueOf(v)); // 字符串转长整型
        } catch (NumberFormatException e) {
            throw new BizException("参数格式不正确"); // 非数字：统一提示，不暴露内部细节
        }
    }

    private static String strOf(Object o) { return o == null ? "" : String.valueOf(o).trim(); } // 对象转字符串并去空格，null 归一为空串

    // 拆分逗号分隔字符串（缺失关键词、关键词字段复用）：空值安全、去空格、过滤空项
    private static List<String> splitKeywords(String keywords) {
        if (keywords == null || keywords.isBlank()) return new ArrayList<>(); // 空串直接返回空列表
        return Arrays.stream(keywords.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList(); // 拆分 → 去空格 → 过滤空串
    }

    // 计算耗时（秒，保留一位小数）：毫秒差除以 100 四舍五入后再除以 10
    private static double elapsed(long start) {
        return Math.round((System.currentTimeMillis() - start) / 100.0) / 10.0; // 例：12345ms → 12.3
    }

    /** 前端状态值 → 数据库存储值 */
    public static String dbStatus(String status) {
        if (status == null || status.isBlank()) return null; // 不传状态表示不过滤
        return switch (status) { // 前端小写枚举 → 数据库大写枚举
            case "analyzing" -> "RUNNING"; // 分析中
            case "success" -> "SUCCESS"; // 成功
            case "failed" -> "FAILED"; // 失败
            default -> status; // 未知值原样传给 DAO（查不到即空列表）
        };
    }

    /** 数据库存储值 → 前端展示对象（小写枚举，与原型契约一致）。 */
    public static Map<String, Object> toClient(AnalysisDao.TaskRow t) {
        Map<String, Object> m = new LinkedHashMap<>(); // 统一出口对象，字段顺序固定便于前端联调
        m.put("id", t.id()); // 任务号
        m.put("resumeId", String.valueOf(t.resumeId())); // 简历 ID 转字符串，与前端 parameter 类型一致
        m.put("jobId", String.valueOf(t.jobId())); // 岗位 ID 同上
        m.put("resumeName", t.resumeName()); // 冗余存的简历名
        m.put("jobTitle", t.jobTitle()); // 冗余存的「岗位 · 公司」
        m.put("status", switch (t.status()) { // 数据库大写状态 → 前端小写状态
            case "RUNNING" -> "analyzing"; // 分析中：前端据此启动轮询
            case "SUCCESS" -> "success"; // 成功：渲染结果卡
            case "FAILED" -> "failed"; // 失败：渲染重试入口
            default -> t.status().toLowerCase(); // 兜底转小写
        });
        m.put("mode", "RULE".equals(t.mode()) ? "rule" : "ai"); // 分析方式：大写库值 → 小写
        m.put("model", t.model() == null ? "" : t.model()); // 实际使用的模型名，未指定时给空串
        m.put("score", t.score()); // 匹配分
        m.put("duration", t.duration()); // 耗时（秒）
        m.put("missing", splitKeywords(t.missingKeywords())); // 缺失关键词：逗号串 → 数组
        m.put("suggestions", parseSuggestions(t.suggestionsJson())); // 建议：JSON 串 → 对象数组
        m.put("reason", t.reason()); // 失败原因或降级说明
        m.put("createdAt", t.createdAt()); // 创建时间（已格式化字符串）
        if (t.feedbackType() != null) { // 有反馈才挂 feedback 字段
            Map<String, Object> fb = new LinkedHashMap<>(); // 反馈子对象
            fb.put("type", "USEFUL".equals(t.feedbackType()) ? "useful" : "useless"); // 大写库值 → 小写
            fb.put("note", t.feedbackNote() == null ? "" : t.feedbackNote()); // 备注兜底
            fb.put("at", t.feedbackAt()); // 反馈时间
            m.put("feedback", fb); // 挂到主对象
        } else {
            m.put("feedback", null); // 无反馈时显式给 null，前端判断更简单
        }
        return m; // 返回前端对象
    }

    // 解析库里存的建议 JSON：任何解析失败都降级为空数组，保证接口不因脏数据 500
    private static List<Map<String, String>> parseSuggestions(String json) {
        if (json == null || json.isBlank()) return List.of(); // 空串直接给空列表
        try {
            return new ObjectMapper().readValue(json, new TypeReference<>() {}); // 反序列化为 List<Map<String,String>>
        } catch (Exception e) {
            return List.of(); // 解析失败不抛错，页面只是没有建议可展示
        }
    }
}
