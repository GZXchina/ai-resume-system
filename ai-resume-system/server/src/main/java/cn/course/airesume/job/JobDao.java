package cn.course.airesume.job;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository // 岗位表的数据访问层
public class JobDao {
    private final JdbcTemplate jdbc; // 执行 SQL 的模板

    // 注入数据源模板
    public JobDao(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    // 岗位行记录：字段与 job 表一一对应，keywords 是抽取出的 JD 关键词（逗号分隔）
    public record JobRow(long id, long userId, String title, String company, String jd,
                         String keywords, String updatedAt) {}

    // 行映射器，供各查询复用
    private static final RowMapper<JobRow> MAPPER = (rs, i) -> map(rs);

    // 按列名逐字段组装 JobRow
    private static JobRow map(ResultSet rs) throws SQLException {
        return new JobRow(
                rs.getLong("id"), rs.getLong("user_id"), rs.getString("title"),
                rs.getString("company"), rs.getString("jd"), rs.getString("keywords"),
                rs.getString("updated_at"));
    }

    // 公共字段列表：更新时间在 SQL 里直接格式化成「年-月-日 时:分」，省去前端再处理时区
    private static final String COLS =
            "id, user_id, title, company, jd, keywords, DATE_FORMAT(updated_at, '%Y-%m-%d %H:%i') AS updated_at";

    // 查某用户的岗位列表，keyword 非空时按岗位名或公司名模糊过滤
    public List<JobRow> listByUser(long userId, String keyword) {
        String sql = "SELECT " + COLS + " FROM job WHERE user_id=?"; // 先拼出不含过滤条件的基础语句
        if (keyword != null && !keyword.isBlank()) {
            String like = "%" + keyword.trim() + "%"; // 数据库端模糊匹配要自己拼百分号
            return jdbc.query(sql + " AND (title LIKE ? OR company LIKE ?) ORDER BY updated_at DESC",
                    MAPPER, userId, like, like); // 标题或公司任一命中即可，按最近更新排序
        }
        return jdbc.query(sql + " ORDER BY updated_at DESC", MAPPER, userId); // 无关键词则返回全部，同样按更新时间倒序
    }

    // 按主键查单个岗位，归属校验由业务层完成
    public Optional<JobRow> findById(long id) {
        List<JobRow> list = jdbc.query("SELECT " + COLS + " FROM job WHERE id=?", MAPPER, id);
        return list.stream().findFirst(); // 最多一条
    }

    // 新增岗位：创建时间与更新时间都取数据库当前时间
    public long insert(long userId, String title, String company, String jd, String keywords) {
        jdbc.update("INSERT INTO job (user_id, title, company, jd, keywords, created_at, updated_at) VALUES (?,?,?,?,?,NOW(),NOW())",
                userId, title, company, jd, keywords);
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class); // 取自增主键回传给前端
        return id == null ? -1 : id; // 取不到按失败处理
    }

    // 修改岗位：同时刷新 updated_at，让列表排序反映最新编辑
    public void update(long id, String title, String company, String jd, String keywords) {
        jdbc.update("UPDATE job SET title=?, company=?, jd=?, keywords=?, updated_at=NOW() WHERE id=?",
                title, company, jd, keywords, id);
    }
}
