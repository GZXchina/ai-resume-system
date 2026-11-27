package cn.course.airesume.analysis;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository // 数据访问层：只做 SQL，不掺业务判断
public class AnalysisDao {
    private final JdbcTemplate jdbc; // Spring 提供的 JDBC 模板，省去连接/关流样板代码

    public AnalysisDao(JdbcTemplate jdbc) { this.jdbc = jdbc; } // 构造器注入，单例复用

    // 分析任务行：与 analysis_task 表字段一一对应，DAO 内部与 Service 之间用不可变 record 传递
    public record TaskRow(String id, long userId, long resumeId, long jobId,
                          String resumeName, String jobTitle, String status, String mode,
                          Integer score, double duration, String missingKeywords,
                          String suggestionsJson, String reason,
                          String feedbackType, String feedbackNote, String feedbackAt,
                          boolean demoFail, String createdAt, String model) {}

    /** 启动时补齐 v2.7 新增的 model 列，避免漏跑迁移脚本导致查询失败。 */
    @jakarta.annotation.PostConstruct // Bean 初始化后执行一次，属于「启动自检」
    void ensureModelColumn() {
        try {
            // 查 information_schema：当前库的 analysis_task 表是否存在 model 列
            Integer exists = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.columns "
                            + "WHERE table_schema=DATABASE() AND table_name='analysis_task' AND column_name='model'",
                    Integer.class);
            if (exists != null && exists == 0) { // 计数为 0 表示缺列
                jdbc.execute("ALTER TABLE analysis_task ADD COLUMN model VARCHAR(80) NULL AFTER mode"); // 就地补列，位置紧跟 mode
            }
        } catch (Exception e) {
            // 建表脚本已含该列或权限不足时忽略，不阻断启动
        }
    }

    private static final RowMapper<TaskRow> MAPPER = (rs, i) -> map(rs); // 复用同一个映射函数，避免每个查询都写 lambda

    // 结果集 → TaskRow：字段顺序必须与 COLS 常量一致
    private static TaskRow map(ResultSet rs) throws SQLException {
        Integer score = rs.getObject("score") == null ? null : rs.getInt("score"); // score 可为 NULL，用 getObject 先判空
        return new TaskRow(
                rs.getString("id"), rs.getLong("user_id"), rs.getLong("resume_id"), rs.getLong("job_id"), // 主键与两个外键
                rs.getString("resume_name"), rs.getString("job_title"), rs.getString("status"), rs.getString("mode"), // 冗余名称与状态机字段
                score, rs.getDouble("duration"), rs.getString("missing_keywords"), rs.getString("suggestions_json"), // 结果：分数、耗时、缺失词、建议 JSON
                rs.getString("reason"), rs.getString("feedback_type"), rs.getString("feedback_note"), // 失败/降级原因与反馈
                rs.getString("feedback_at"), rs.getInt("demo_fail") == 1, rs.getString("created_at"), // 反馈时间、演示标记（0/1 → boolean）、创建时间
                rs.getString("model")); // v2.7 实际使用的模型名
    }

    // 统一列清单：时间字段在 SQL 层就格式化成「yyyy-MM-dd HH:mm」，前端直接展示，免二次处理
    private static final String COLS =
            "id, user_id, resume_id, job_id, resume_name, job_title, status, mode, model, score, duration, "
            + "missing_keywords, suggestions_json, reason, feedback_type, feedback_note, "
            + "DATE_FORMAT(feedback_at, '%Y-%m-%d %H:%i') AS feedback_at, demo_fail, "
            + "DATE_FORMAT(created_at, '%Y-%m-%d %H:%i') AS created_at";

    public void insert(TaskRow t) {
        // 新建任务：只写前 10 个字段 + demo_fail；结果类字段先留 NULL，由异步执行器后续 UPDATE
        jdbc.update("INSERT INTO analysis_task (id, user_id, resume_id, job_id, resume_name, job_title, status, mode, model, "
                        + "score, duration, missing_keywords, suggestions_json, reason, demo_fail, created_at, updated_at) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,?,0,NULL,NULL,NULL,?,NOW(),NOW())", // 10 个 ? 对应前 10 列，duration 固定 0，3 个结果列 NULL，第 11 个 ? 是 demo_fail
                t.id(), t.userId(), t.resumeId(), t.jobId(), t.resumeName(), t.jobTitle(), // 主键、用户、简历、岗位、两个冗余名称
                t.status(), t.mode(), t.model(), t.score(), t.demoFail() ? 1 : 0); // 状态、方式、模型、分数（新建时为 null）、演示标记转 tinyint
    }

    public Optional<TaskRow> findById(String id) {
        List<TaskRow> list = jdbc.query("SELECT " + COLS + " FROM analysis_task WHERE id=?", MAPPER, id); // 按主键查，最多一行
        return list.stream().findFirst(); // 统一用 Optional 表达「可能不存在」
    }

    // 学生端列表：强制带 user_id 条件（数据隔离），状态与关键词可选
    public List<TaskRow> listByUser(long userId, String status, String q) {
        StringBuilder sql = new StringBuilder("SELECT " + COLS + " FROM analysis_task WHERE user_id=?"); // 基础条件：只看自己的
        var args = new java.util.ArrayList<Object>(); // 参数与 SQL 片段同步追加，避免占位符错位
        args.add(userId); // 第 1 个参数恒为用户 ID
        if (status != null && !status.isBlank()) { // 传了状态才加过滤
            sql.append(" AND status=?"); // 状态精确匹配（大写枚举）
            args.add(status); // 追加对应参数
        }
        if (q != null && !q.isBlank()) { // 传了关键词才加模糊搜索
            sql.append(" AND (resume_name LIKE ? OR job_title LIKE ?)"); // 简历名或岗位名任一命中
            String like = "%" + q.trim() + "%"; // 前后加 % 实现包含匹配
            args.add(like); // 对应 resume_name
            args.add(like); // 对应 job_title
        }
        sql.append(" ORDER BY created_at DESC"); // 最新在前
        return jdbc.query(sql.toString(), MAPPER, args.toArray()); // 执行并把参数展开成可变参数
    }

    /** 管理端：按状态/关键词只读查询全部任务元信息。 */
    public List<TaskRow> listAll(String status, String q) {
        StringBuilder sql = new StringBuilder("SELECT " + COLS + " FROM analysis_task WHERE 1=1"); // 1=1 便于后续统一追加 AND
        var args = new java.util.ArrayList<Object>();
        if (status != null && !status.isBlank()) { // 状态过滤（可选）
            sql.append(" AND status=?");
            args.add(status);
        }
        if (q != null && !q.isBlank()) { // 关键词过滤：管理端额外支持按用户 ID 搜
            sql.append(" AND (resume_name LIKE ? OR job_title LIKE ? OR CAST(user_id AS CHAR) LIKE ?)"); // 数字列转字符串才能 LIKE
            String like = "%" + q.trim() + "%";
            args.add(like); // resume_name
            args.add(like); // job_title
            args.add(like); // user_id
        }
        sql.append(" ORDER BY created_at DESC"); // 最新在前
        return jdbc.query(sql.toString(), MAPPER, args.toArray());
    }

    // 并发闸门：同一简历是否已有 RUNNING 任务（配合 Service 里的行锁使用）
    public boolean existsRunning(long resumeId) {
        Integer c = jdbc.queryForObject(
                "SELECT COUNT(*) FROM analysis_task WHERE resume_id=? AND status='RUNNING'", Integer.class, resumeId); // 只数运行中的
        return c != null && c > 0; // 计数大于 0 即存在
    }

    // 成功收尾：写分数、耗时、缺失词与建议，并清空 reason（成功时不该有原因文案）
    public void markSuccess(String id, int score, double duration, String missingKeywords, String suggestionsJson) {
        jdbc.update("UPDATE analysis_task SET status='SUCCESS', score=?, duration=?, missing_keywords=?, suggestions_json=?, "
                        + "reason=NULL, demo_fail=0, updated_at=NOW() WHERE id=?", // demo_fail 归零：演示标记只影响当次执行
                score, duration, missingKeywords, suggestionsJson, id);
    }

    // 失败收尾：只记状态、耗时与原因，不动已有分数（失败任务本就没有分数）
    public void markFailed(String id, double duration, String reason) {
        jdbc.update("UPDATE analysis_task SET status='FAILED', duration=?, reason=?, demo_fail=0, updated_at=NOW() WHERE id=?",
                duration, reason, id);
    }

    /**
     * AI 服务不可达时降级为规则模式（BR-ANALYSIS-04）：任务仍为成功，但分析方式改为 RULE，
     * 并在 reason 中保留降级原因，前端据此展示提示。
     */
    public void markRuleFallback(String id, int score, double duration, String missingKeywords,
                                 String suggestionsJson, String reason) {
        // 与 markSuccess 的区别：mode 改写为 RULE、reason 保留原因（前端用黄色横幅提示「已降级」）
        jdbc.update("UPDATE analysis_task SET status='SUCCESS', mode='RULE', score=?, duration=?, "
                        + "missing_keywords=?, suggestions_json=?, reason=?, demo_fail=0, updated_at=NOW() WHERE id=?",
                score, duration, missingKeywords, suggestionsJson, reason, id);
    }

    // 反馈覆盖写入：直接 UPDATE 同一行，天然实现「一条任务只保留一条反馈」
    public void saveFeedback(String id, String type, String note) {
        jdbc.update("UPDATE analysis_task SET feedback_type=?, feedback_note=?, feedback_at=NOW(), updated_at=NOW() WHERE id=?",
                type, note, id);
    }

    // 只取岗位标题：个别场景（如审计/展示）不需要整行数据
    public Optional<String> findJobTitleById(String taskId) {
        List<String> list = jdbc.query("SELECT job_title FROM analysis_task WHERE id=?",
                (rs, i) -> rs.getString(1), taskId); // 直接用列序号取第一个字段
        return list.stream().findFirst();
    }

    /* ---------- 统计（FR-STAT-01） ---------- */

    // 按状态计数：管理端看板「分析中/成功/失败」三块
    public int countByStatus(String status) {
        Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM analysis_task WHERE status=?", Integer.class, status);
        return c == null ? 0 : c; // COUNT 不会为 null，这里只是防御
    }

    // 全表计数：总分析量
    public int countAll() {
        Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM analysis_task", Integer.class);
        return c == null ? 0 : c;
    }

    // 按分析方式计数：AI 模式与规则模式各自占比
    public int countByMode(String mode) {
        Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM analysis_task WHERE mode=?", Integer.class, mode);
        return c == null ? 0 : c;
    }

    // 成功任务的平均分：用 COALESCE 把「无数据」的 NULL 变 0，避免上层判空
    public double avgScoreOfSuccess() {
        Double d = jdbc.queryForObject(
                "SELECT COALESCE(AVG(score),0) FROM analysis_task WHERE status='SUCCESS'", Double.class);
        return d == null ? 0 : d;
    }

    /** 近 7 天（含今天）按日统计：count / success。 */
    public List<Object[]> dailyCounts() {
        // 按天分组统计总量与成功量；CURDATE()-6 天保证包含今天共 7 天（没有数据的日子不会出现在结果里，前端需补零）
        return jdbc.query("SELECT DATE_FORMAT(created_at,'%Y-%m-%d'), COUNT(*), "
                        + "SUM(CASE WHEN status='SUCCESS' THEN 1 ELSE 0 END) "
                        + "FROM analysis_task WHERE created_at >= DATE_SUB(CURDATE(), INTERVAL 6 DAY) "
                        + "GROUP BY DATE_FORMAT(created_at,'%Y-%m-%d')",
                (rs, i) -> new Object[]{rs.getString(1), rs.getInt(2), rs.getInt(3)}); // 每行：[日期, 总数, 成功数]
    }
}
