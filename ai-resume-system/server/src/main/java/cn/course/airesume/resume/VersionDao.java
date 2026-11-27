package cn.course.airesume.resume;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository // 简历版本表的数据访问层
public class VersionDao {
    private final JdbcTemplate jdbc; // 执行 SQL 的模板

    // 注入数据源模板
    public VersionDao(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    // 版本行记录：id 用字符串（可能是 UUID），snapshotJson 为当时的简历快照
    public record VersionRow(String id, long resumeId, int version, String sourceTaskId,
                             String note, String snapshotJson, String createdAt) {}

    // 行映射器，供各查询复用
    private static final RowMapper<VersionRow> MAPPER = (rs, i) -> map(rs);

    // 按列名逐字段组装 VersionRow
    private static VersionRow map(ResultSet rs) throws SQLException {
        return new VersionRow(
                rs.getString("id"), rs.getLong("resume_id"), rs.getInt("version"),
                rs.getString("source_task_id"), rs.getString("note"),
                rs.getString("snapshot_json"), rs.getString("created_at"));
    }

    // 公共字段列表：创建时间在 SQL 里格式化成「年-月-日 时:分」
    private static final String COLS =
            "id, resume_id, version, source_task_id, note, snapshot_json, "
            + "DATE_FORMAT(created_at, '%Y-%m-%d %H:%i') AS created_at";

    // 查某份简历的全部版本，版本号大的在前（最新版本排最上面）
    public List<VersionRow> listByResume(long resumeId) {
        return jdbc.query("SELECT " + COLS + " FROM resume_version WHERE resume_id=? ORDER BY version DESC",
                MAPPER, resumeId);
    }

    // 按「简历 + 版本号」定位单个版本，用于版本对比
    public Optional<VersionRow> findByVersion(long resumeId, int version) {
        List<VersionRow> list = jdbc.query(
                "SELECT " + COLS + " FROM resume_version WHERE resume_id=? AND version=?", MAPPER, resumeId, version);
        return list.stream().findFirst(); // 该组合有唯一索引，最多一条
    }

    // 取当前最大版本号，新版本号为它加一；没有历史版本时返回 0
    public int maxVersion(long resumeId) {
        Integer v = jdbc.queryForObject(
                "SELECT COALESCE(MAX(version), 0) FROM resume_version WHERE resume_id=?", Integer.class, resumeId); // COALESCE 保证空表也返回数字
        return v == null ? 0 : v; // 防御性判空
    }

    // 统计版本数量，用于前端提示「已保存几个版本」
    public int countByResume(long resumeId) {
        Integer c = jdbc.queryForObject(
                "SELECT COUNT(*) FROM resume_version WHERE resume_id=?", Integer.class, resumeId);
        return c == null ? 0 : c; // 判空兜底
    }

    /**
     * 插入新版本；uk_resume_version(resume_id, version) 冲突时返回 false（BR-VERSION-01 并发保护）。
     */
    public boolean tryInsert(String id, long resumeId, int version, String sourceTaskId,
                             String note, String snapshotJson) {
        try {
            jdbc.update("INSERT INTO resume_version (id, resume_id, version, source_task_id, note, snapshot_json, created_at) "
                            + "VALUES (?,?,?,?,?,?,NOW())",
                    id, resumeId, version, sourceTaskId, note, snapshotJson); // 创建时间取数据库当前时间
            return true; // 插入成功
        } catch (DuplicateKeyException e) {
            return false; // 同一简历同一版本号已存在：说明并发写入了，交给上层重试或放弃
        }
    }
}
