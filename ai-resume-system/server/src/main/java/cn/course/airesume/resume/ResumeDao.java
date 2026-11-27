package cn.course.airesume.resume;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository // 简历主表与各子表的数据访问层
public class ResumeDao {
    private final JdbcTemplate jdbc; // 执行 SQL 的模板

    // 注入数据源模板
    public ResumeDao(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    /** resume 主表行（updated_at 直接格式化为前端约定的 "yyyy-MM-dd HH:mm"）。 */
    public record ResumeRow(long id, long userId, String name, String personName, String target,
                            String phone, String email, String summary, int version,
                            int completeness, String updatedAt) {}

    // 行映射器，供各查询复用
    private static final RowMapper<ResumeRow> MAPPER = (rs, i) -> map(rs);

    // 按列名逐字段组装 ResumeRow
    private static ResumeRow map(ResultSet rs) throws SQLException {
        return new ResumeRow(
                rs.getLong("id"), rs.getLong("user_id"), rs.getString("name"),
                rs.getString("person_name"), rs.getString("target"),
                rs.getString("phone"), rs.getString("email"), rs.getString("summary"),
                rs.getInt("version"), rs.getInt("completeness"), rs.getString("updated_at"));
    }

    // 公共字段列表：更新时间在 SQL 里直接格式化成前端要的字符串格式
    private static final String COLS =
            "id, user_id, name, person_name, target, phone, email, summary, version, completeness, "
            + "DATE_FORMAT(updated_at, '%Y-%m-%d %H:%i') AS updated_at";

    // 不分页的重载：内部转调带分页的版本，limit 传 0 表示不分页
    public List<ResumeRow> listByUser(long userId, String keyword) {
        return listByUser(userId, keyword, 0, 0);
    }

    /**
     * 列表查询，支持可选分页：limit ≤ 0 表示不分页（保持旧行为，避免影响既有调用）。
     * offset 仅在 limit &gt; 0 时生效。
     */
    public List<ResumeRow> listByUser(long userId, String keyword, int limit, int offset) {
        StringBuilder sql = new StringBuilder("SELECT " + COLS + " FROM resume WHERE user_id = ?"); // 基础条件：只看本人简历
        List<Object> args = new ArrayList<>(); // 与占位符顺序一致的参数列表
        args.add(userId); // 先放用户主键
        if (keyword != null && !keyword.isBlank()) {
            sql.append(" AND (name LIKE ? OR target LIKE ?)"); // 关键词匹配简历名称或求职意向
            String like = "%" + keyword.trim() + "%"; // 数据库端模糊匹配要自己拼百分号
            args.add(like); // 名称条件
            args.add(like); // 意向条件（复用同一值）
        }
        sql.append(" ORDER BY updated_at DESC"); // 最近编辑的排前面
        if (limit > 0) {
            sql.append(" LIMIT ? OFFSET ?"); // 只有传了正数分页大小才拼分页子句
            args.add(limit); // 每页条数
            args.add(Math.max(0, offset)); // 偏移量不允许为负
        }
        return jdbc.query(sql.toString(), MAPPER, args.toArray()); // 参数展开传入，避免拼接字符串导致注入
    }

    // 按主键查简历
    public Optional<ResumeRow> findById(long id) {
        List<ResumeRow> list = jdbc.query("SELECT " + COLS + " FROM resume WHERE id = ?", MAPPER, id);
        return list.stream().findFirst(); // 最多一条
    }

    /** 事务内锁定简历行（BR-ANALYSIS-02）：同一简历的发起请求串行化。 */
    public Optional<ResumeRow> findByIdForUpdate(long id) {
        List<ResumeRow> list = jdbc.query("SELECT " + COLS + " FROM resume WHERE id = ? FOR UPDATE", MAPPER, id); // FOR UPDATE 加行锁，事务结束才释放
        return list.stream().findFirst();
    }

    // 新增简历：版本号固定从 1 开始，创建与更新时间取数据库当前时间
    public long insert(long userId, String name, String personName, String target,
                       String phone, String email, String summary, int completeness) {
        jdbc.update("INSERT INTO resume (user_id, name, person_name, target, phone, email, summary, version, completeness, created_at, updated_at) "
                        + "VALUES (?,?,?,?,?,?,?,1,?,NOW(),NOW())",
                userId, name, personName, target, phone, email, summary, completeness); // version 位在 SQL 里写死为 1
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class); // 回传自增主键
        return id == null ? -1 : id; // 取不到按失败处理
    }

    // 编辑简历内容：只更新基本信息与完整度，版本号不动（版本由采纳建议时推进）
    public void updateContent(long id, String name, String personName, String target,
                              String phone, String email, String summary, int completeness) {
        jdbc.update("UPDATE resume SET name=?, person_name=?, target=?, phone=?, email=?, summary=?, completeness=?, updated_at=NOW() WHERE id=?",
                name, personName, target, phone, email, summary, completeness, id);
    }

    /** 采纳建议时：只更新内容字段并同步版本号。 */
    public void applyVersion(long id, String summary, int version, int completeness) {
        jdbc.update("UPDATE resume SET summary=?, version=?, completeness=?, updated_at=NOW() WHERE id=?",
                summary, version, completeness, id); // 采纳后自我评价与版本号一起推进
    }

    /* ---------- 子模块 ---------- */

    // 教育经历行记录
    public record Education(long id, String school, String major, String degree, String period, String gpa) {}

    // 查教育经历，按 sort_no 保持用户排定的顺序
    public List<Education> listEducation(long resumeId) {
        return jdbc.query("SELECT id, school, major, degree, period, gpa FROM resume_education WHERE resume_id=? ORDER BY sort_no",
                (rs, i) -> new Education(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6)), // 这里用列序号取值，与 SELECT 顺序对应
                resumeId);
    }

    // 项目经历行记录
    public record Project(long id, String title, String role, String period, String description) {}

    // 查项目经历，同样按 sort_no 排序
    public List<Project> listProjects(long resumeId) {
        return jdbc.query("SELECT id, title, role, period, description FROM resume_project WHERE resume_id=? ORDER BY sort_no",
                (rs, i) -> new Project(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)), // 列序号取值
                resumeId);
    }

    // 查技能标签，只取技能文本
    public List<String> listSkills(long resumeId) {
        return jdbc.query("SELECT skill FROM resume_skill WHERE resume_id=? ORDER BY sort_no",
                (rs, i) -> rs.getString(1), resumeId); // 单列查询用简化映射器
    }

    // 整体替换三个子表：先清空再按顺序重插，避免逐条比对增删
    public void replaceSubModules(long resumeId, List<Education> edus, List<Project> projects, List<String> skills) {
        jdbc.update("DELETE FROM resume_education WHERE resume_id=?", resumeId); // 清空原教育经历
        jdbc.update("DELETE FROM resume_project WHERE resume_id=?", resumeId); // 清空原项目经历
        jdbc.update("DELETE FROM resume_skill WHERE resume_id=?", resumeId); // 清空原技能
        for (int i = 0; i < edus.size(); i++) {
            Education e = edus.get(i); // 取出第 i 条教育经历
            jdbc.update("INSERT INTO resume_education (resume_id, school, major, degree, period, gpa, sort_no) VALUES (?,?,?,?,?,?,?)",
                    resumeId, e.school(), e.major(), e.degree(), e.period(), e.gpa(), i); // 用循环下标作为排序号，保留前端顺序
        }
        for (int i = 0; i < projects.size(); i++) {
            Project p = projects.get(i); // 取出第 i 个项目
            jdbc.update("INSERT INTO resume_project (resume_id, title, role, period, description, sort_no) VALUES (?,?,?,?,?,?)",
                    resumeId, p.title(), p.role(), p.period(), p.description(), i); // 下标即排序号
        }
        for (int i = 0; i < skills.size(); i++) {
            jdbc.update("INSERT INTO resume_skill (resume_id, skill, sort_no) VALUES (?,?,?)", resumeId, skills.get(i), i); // 技能按下标排序
        }
    }

    /** 采纳建议时只替换技能与项目（教育经历保留）。 */
    public void replaceSkillsAndProjects(long resumeId, List<Project> projects, List<String> skills) {
        jdbc.update("DELETE FROM resume_project WHERE resume_id=?", resumeId); // 清空原项目
        jdbc.update("DELETE FROM resume_skill WHERE resume_id=?", resumeId); // 清空原技能
        for (int i = 0; i < projects.size(); i++) {
            Project p = projects.get(i); // 取出第 i 个项目
            jdbc.update("INSERT INTO resume_project (resume_id, title, role, period, description, sort_no) VALUES (?,?,?,?,?,?)",
                    resumeId, p.title(), p.role(), p.period(), p.description(), i); // 重新插入
        }
        for (int i = 0; i < skills.size(); i++) {
            jdbc.update("INSERT INTO resume_skill (resume_id, skill, sort_no) VALUES (?,?,?)", resumeId, skills.get(i), i); // 重新插入技能
        }
    }

    /**
     * 删除简历前先清理关联的分析任务：
     * analysis_task.resume_id 是 RESTRICT 外键，不先删会直接被数据库拒绝。
     * 只删当前用户名下的任务，避免越权。
     */
    public int deleteAnalysesByResume(long resumeId, long userId) {
        return jdbc.update("DELETE FROM analysis_task WHERE resume_id = ? AND user_id = ?", resumeId, userId); // 条件带 user_id 做越权保护
    }

    /** 删除简历；条件带 user_id，确保只能删自己的（其余子表由外键 CASCADE 处理）。 */
    public int deleteByIdAndUser(long id, long userId) {
        return jdbc.update("DELETE FROM resume WHERE id = ? AND user_id = ?", id, userId); // 返回影响行数，供上层统计删除数量
    }
}
