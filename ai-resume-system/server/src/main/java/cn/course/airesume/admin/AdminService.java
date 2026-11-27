package cn.course.airesume.admin;

import cn.course.airesume.analysis.AiProperties;
import cn.course.airesume.analysis.AnalysisDao;
import cn.course.airesume.analysis.AnalysisService;
import cn.course.airesume.auth.AuthContext;
import cn.course.airesume.auth.LoginUser;
import cn.course.airesume.auth.TokenService;
import cn.course.airesume.common.BizException;
import cn.course.airesume.user.UserDao;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 管理端业务（FR-ADMIN-01/02、FR-STAT-01/02）。 */
@Service // 后台管理业务层，所有方法入口都会再校验一次管理员身份
public class AdminService {
    private final JdbcTemplate jdbc; // 统计类聚合查询直接用 JDBC 写 SQL
    private final UserDao userDao; // 用户查询与状态修改
    private final AnalysisDao analysisDao; // 分析任务统计与列表
    private final TokenService tokenService; // 禁用账号后吊销其凭证
    private final AiProperties aiProperties; // 读取 AI 是否启用等系统配置

    // 构造器注入五个依赖
    public AdminService(JdbcTemplate jdbc, UserDao userDao, AnalysisDao analysisDao,
                        TokenService tokenService, AiProperties aiProperties) {
        this.jdbc = jdbc; // 保存 JDBC 模板
        this.userDao = userDao; // 保存用户访问层
        this.analysisDao = analysisDao; // 保存分析任务访问层
        this.tokenService = tokenService; // 保存令牌服务
        this.aiProperties = aiProperties; // 保存 AI 配置
    }

    /** 用户列表（仅学生），附分析/简历数量。 */
    public List<Map<String, Object>> users(String q) {
        AuthContext.requireAdmin(); // 二次校验：非管理员直接抛异常
        StringBuilder sql = new StringBuilder(
                "SELECT id, account, name, role, status, DATE_FORMAT(created_at,'%Y-%m-%d') AS created_at "
                        + "FROM sys_user WHERE role='STUDENT'"); // 只列学生，管理员自身不进列表
        var args = new ArrayList<Object>(); // 动态条件对应的参数，与 SQL 占位符一一对应
        if (q != null && !q.isBlank()) {
            sql.append(" AND (account LIKE ? OR name LIKE ?)"); // 关键词同时匹配账号与昵称
            String like = "%" + q.trim() + "%"; // 数据库端模糊匹配要自己拼百分号
            args.add(like); // 账号条件参数
            args.add(like); // 昵称条件参数（复用同一个值）
        }
        sql.append(" ORDER BY created_at"); // 先注册的排前面，便于按时间浏览
        return jdbc.query(sql.toString(), (rs, i) -> { // 行映射里再补两类计数
            Map<String, Object> m = new LinkedHashMap<String, Object>(); // 单个用户的结果对象
            long uid = rs.getLong("id"); // 取主键，用于统计该用户的数据量
            m.put("id", String.valueOf(uid)); // 主键转字符串，避免前端精度问题
            m.put("account", rs.getString("account")); // 账号
            m.put("name", rs.getString("name")); // 昵称
            m.put("role", "student"); // 列表只含学生，角色固定下发 student
            m.put("status", "ACTIVE".equals(rs.getString("status")) ? "active" : "disabled"); // 状态转前端小写枚举
            m.put("createdAt", rs.getString("created_at")); // 已格式化的注册日期
            m.put("analyses", countOf("SELECT COUNT(*) FROM analysis_task WHERE user_id=" + uid)); // 该用户的分析任务数
            m.put("resumes", countOf("SELECT COUNT(*) FROM resume WHERE user_id=" + uid)); // 该用户的简历数
            return m; // 返回该行
        }, args.toArray()); // 把收集到的参数展开传给查询
    }

    /** 启用/禁用账号；禁用后立即使凭证失效（BR-USER-04）；不能操作自身（BR-ADMIN-02）。 */
    public Map<String, Object> toggleUser(long id) {
        LoginUser me = AuthContext.requireAdmin(); // 取当前管理员
        if (id == me.id()) throw new BizException("不能禁用当前登录的管理员账号"); // 防止把自己锁在系统外
        var user = userDao.findById(id).orElseThrow(() -> new BizException("用户不存在")); // 目标用户必须存在
        String next = "ACTIVE".equals(user.status()) ? "DISABLED" : "ACTIVE"; // 在两种状态间取反
        userDao.updateStatus(id, next); // 写库更新状态
        if ("DISABLED".equals(next)) tokenService.revokeByUser(id); // 禁用时立刻吊销该用户所有令牌，实现即时踢下线
        return userDao.findById(id).map(u -> { // 回读最新状态返回给前端
            Map<String, Object> m = new LinkedHashMap<String, Object>(); // 返回体
            m.put("id", String.valueOf(u.id())); // 主键
            m.put("account", u.account()); // 账号
            m.put("name", u.name()); // 昵称
            m.put("role", u.roleForClient()); // 角色（前端枚举）
            m.put("status", "ACTIVE".equals(u.status()) ? "active" : "disabled"); // 更新后的状态
            return m; // 返回该对象
        }).orElseThrow(); // 理论上刚更新过，查不到属于异常情况
    }

    /**
     * 任务监管列表（只读，BR-ADMIN-01：不返回简历正文与建议全文，仅元信息）。
     */
    public List<Map<String, Object>> tasks(String status, String q) {
        AuthContext.requireAdmin(); // 仅管理员可查看全平台任务
        return analysisDao.listAll(AnalysisService.dbStatus(status), q).stream().map(t -> { // 状态先转成库里的枚举再查询
            Map<String, Object> m = new LinkedHashMap<String, Object>(); // 单条任务的结果对象
            m.put("id", t.id()); // 任务主键
            m.put("userId", String.valueOf(t.userId())); // 任务所属用户主键
            m.put("userName", userDao.findById(t.userId()).map(LoginUser::name).orElse("未知用户")); // 补上用户名，用户被删时给默认值
            m.put("resumeId", String.valueOf(t.resumeId())); // 关联简历主键
            m.put("jobId", String.valueOf(t.jobId())); // 关联岗位主键
            m.put("resumeName", t.resumeName()); // 简历名称（元信息）
            m.put("jobTitle", t.jobTitle()); // 岗位名称（元信息）
            m.put("status", switch (t.status()) { // 把库里的状态枚举转成前端使用的小写值
                case "RUNNING" -> "analyzing"; // 运行中 → analyzing
                case "SUCCESS" -> "success"; // 成功 → success
                case "FAILED" -> "failed"; // 失败 → failed
                default -> t.status().toLowerCase(); // 其他情况统一转小写兜底
            });
            m.put("mode", "RULE".equals(t.mode()) ? "rule" : "ai"); // 分析方式：规则引擎还是大模型
            m.put("score", t.score()); // 综合得分
            m.put("duration", t.duration()); // 耗时
            m.put("reason", t.reason()); // 失败或降级原因
            m.put("createdAt", t.createdAt()); // 创建时间
            // 明确不包含 suggestions / missing / 简历正文
            return m; // 返回该行
        }).toList(); // 收集成列表
    }

    /** 基础统计（FR-STAT-01）：数值与任务列表同库同口径，保证一致。 */
    public Map<String, Object> stats() {
        AuthContext.requireAdmin(); // 仅管理员可看
        int total = analysisDao.countAll(); // 任务总数
        int success = analysisDao.countByStatus("SUCCESS"); // 成功数
        int failed = analysisDao.countByStatus("FAILED"); // 失败数
        int running = analysisDao.countByStatus("RUNNING"); // 进行中数量
        int rule = analysisDao.countByMode("RULE"); // 规则模式数量（含降级）

        Map<String, Object> m = new LinkedHashMap<>(); // 统计结果对象
        m.put("users", countOf("SELECT COUNT(*) FROM sys_user WHERE role='STUDENT'")); // 学生总数
        m.put("activeUsers", countOf("SELECT COUNT(*) FROM sys_user WHERE role='STUDENT' AND status='ACTIVE'")); // 其中处于启用状态的
        m.put("analyses", total); // 任务总数
        m.put("success", success); // 成功数
        m.put("failed", failed); // 失败数
        m.put("analyzing", running); // 进行中数量
        m.put("rule", rule); // 规则模式数量
        m.put("successRate", total == 0 ? 0 : Math.round(success * 100.0 / total)); // 成功率百分比，总数为 0 时避免除零
        m.put("ruleShare", total == 0 ? 0 : Math.round(rule * 100.0 / total)); // 规则模式占比，同上处理
        m.put("avgScore", (int) Math.round(analysisDao.avgScoreOfSuccess())); // 成功任务的平均分

        // 近 7 天趋势（无数据的日期补 0）
        Map<String, int[]> byDay = new LinkedHashMap<>(); // 日期 → [任务数, 成功数]
        for (Object[] row : analysisDao.dailyCounts()) {
            byDay.put((String) row[0], new int[]{(Integer) row[1], (Integer) row[2]}); // 把库里的分组结果转成查表结构
        }
        List<Map<String, Object>> chart = new ArrayList<>(); // 折线图数据点
        DateTimeFormatter dayKey = DateTimeFormatter.ISO_LOCAL_DATE; // 与库里日期字符串格式一致，用于查表
        DateTimeFormatter label = DateTimeFormatter.ofPattern("MM-dd"); // 前端展示用的短日期
        for (int i = 6; i >= 0; i--) { // 从 6 天前遍历到今天，保证顺序由早到晚
            LocalDate d = LocalDate.now().minusDays(i); // 逐个倒推日期
            int[] c = byDay.getOrDefault(d.format(dayKey), new int[]{0, 0}); // 当天没数据就补 0，曲线不会断
            Map<String, Object> point = new LinkedHashMap<>(); // 单个数据点
            point.put("day", d.format(label)); // 横轴标签
            point.put("count", c[0]); // 当天任务总数
            point.put("success", c[1]); // 当天成功数
            chart.add(point); // 加入序列
        }
        m.put("chart", chart); // 挂到返回体上
        return m; // 返回统计结果
    }

    /**
     * 质量与反馈统计（FR-STAT-02）：反馈有用率、分析方式分布、降级次数、Top 缺失关键词与系统信息。
     * 所有数值与任务列表同库同口径；不返回简历正文与建议全文。
     */
    public Map<String, Object> quality() {
        AuthContext.requireAdmin(); // 仅管理员可看
        int success = analysisDao.countByStatus("SUCCESS"); // 成功任务总数，作为多项比例的基数

        Map<String, Integer> feedbackCounts = new HashMap<>(); // 反馈类型 → 数量
        jdbc.query("SELECT feedback_type, COUNT(*) AS c FROM analysis_task WHERE status='SUCCESS' GROUP BY feedback_type",
                rs -> {
                    String type = rs.getString("feedback_type"); // 反馈类型，可能为 null（未评价）
                    feedbackCounts.put(type == null ? "NONE" : type.toUpperCase(java.util.Locale.ROOT), rs.getInt("c")); // 统一转大写作为键，null 归入 NONE
                });
        int useful = feedbackCounts.getOrDefault("USEFUL", 0); // 评价「有用」的数量
        int useless = feedbackCounts.getOrDefault("USELESS", 0); // 评价「无用」的数量
        int feedbackTotal = useful + useless; // 已评价总数（不含未评价）

        Map<String, Object> feedback = new LinkedHashMap<>(); // 反馈统计块
        feedback.put("successTotal", success); // 分母：成功任务数
        feedback.put("useful", useful); // 有用数
        feedback.put("useless", useless); // 无用数
        feedback.put("none", Math.max(0, success - feedbackTotal)); // 未评价数，用 max 兜底防止出现负数
        feedback.put("total", feedbackTotal); // 已评价总数
        feedback.put("usefulRate", feedbackTotal == 0 ? 0 : Math.round(useful * 100.0f / feedbackTotal)); // 有用率（占已评价的比例）
        feedback.put("coverage", success == 0 ? 0 : Math.round(feedbackTotal * 100.0f / success)); // 评价覆盖率（占全部成功任务的比例）

        Map<String, Map<String, Object>> modeMap = new LinkedHashMap<>(); // 分析方式 → 统计项，预置两种方式
        for (String mode : List.of("ai", "rule")) {
            Map<String, Object> item = new LinkedHashMap<>(); // 单个方式的统计项
            item.put("mode", mode); // 方式标识
            item.put("count", 0); // 任务数，先填 0，后面按库中数据覆盖
            item.put("avgScore", 0); // 平均分，先填 0
            item.put("share", 0); // 占比，先填 0
            modeMap.put(mode, item); // 放入映射，保证没有数据的方式也出现在结果里
        }
        jdbc.query("SELECT mode, COUNT(*) AS c, AVG(score) AS a FROM analysis_task "
                + "WHERE status='SUCCESS' GROUP BY mode", rs -> {
            String mode = "RULE".equalsIgnoreCase(rs.getString("mode")) ? "rule" : "ai"; // 库里的枚举归一到小写键
            Map<String, Object> item = modeMap.get(mode); // 取出对应统计项
            int count = rs.getInt("c"); // 该方式的任务数
            item.put("count", count); // 覆盖任务数
            item.put("avgScore", (int) Math.round(rs.getDouble("a"))); // 平均分四舍五入成整数
            item.put("share", success == 0 ? 0 : Math.round(count * 100.0f / success)); // 占成功任务的比例
        });

        int fallbackCount = countOf(
                "SELECT COUNT(*) FROM analysis_task WHERE mode='RULE' AND reason LIKE '%降级%'"); // 通过原因里是否含「降级」识别 AI 失败后转规则的情况

        List<String> missingRows = jdbc.queryForList(
                "SELECT missing_keywords FROM analysis_task WHERE status='SUCCESS' "
                        + "AND missing_keywords IS NOT NULL AND missing_keywords <> ''", String.class); // 取出所有缺失关键词串，跳过空值
        Map<String, Integer> keywordCounts = new HashMap<>(); // 关键词 → 出现次数
        for (String row : missingRows) {
            for (String keyword : row.split(",")) { // 每行是逗号分隔的多个关键词
                String k = keyword.trim(); // 去掉两端空白
                if (!k.isEmpty()) keywordCounts.merge(k, 1, Integer::sum); // 累计出现次数
            }
        }
        List<Map<String, Object>> topMissing = keywordCounts.entrySet().stream()
                .sorted(Map.Entry.<String, Integer>comparingByValue(Comparator.reverseOrder())
                        .thenComparing(Map.Entry.comparingByKey())) // 先按次数倒序，次数相同按关键词字典序，保证结果稳定
                .limit(8) // 只取前 8 个
                .map(e -> {
                    Map<String, Object> item = new LinkedHashMap<>(); // 单个关键词统计项
                    item.put("keyword", e.getKey()); // 关键词
                    item.put("count", e.getValue()); // 缺失次数
                    return item; // 返回该项
                })
                .toList();

        Map<String, Object> system = new LinkedHashMap<>(); // 系统信息块
        system.put("aiEnabled", aiProperties.isEnabled()); // AI 是否启用
        system.put("aiUsable", aiProperties.isUsable()); // AI 当前是否可用（配置完整）
        system.put("aiModel", aiProperties.resolveModel()); // 当前解析出的模型名
        system.put("dbVersion", jdbc.queryForObject("SELECT VERSION()", String.class)); // 数据库版本，便于排查环境差异
        system.put("storage", "本机 MySQL"); // 存储方式说明
        system.put("tokenStore", "数据库 auth_token（重启后仍有效）"); // 凭证存储方式说明
        system.put("tokenActive", tokenService.activeCount()); // 当前有效登录凭证数

        Map<String, Object> result = new LinkedHashMap<>(); // 最终返回结构
        result.put("feedback", feedback); // 反馈统计
        result.put("modes", new ArrayList<>(modeMap.values())); // 方式分布（转成列表保证顺序）
        result.put("fallbackCount", fallbackCount); // 降级次数
        result.put("topMissing", topMissing); // Top 缺失关键词
        result.put("system", system); // 系统信息
        return result; // 返回给控制器
    }

    // 执行 COUNT 类查询并转成 int，结果为 null 时按 0 处理
    private int countOf(String sql) {
        Integer c = jdbc.queryForObject(sql, Integer.class); // 单值查询
        return c == null ? 0 : c; // 避免拆箱空指针
    }
}
