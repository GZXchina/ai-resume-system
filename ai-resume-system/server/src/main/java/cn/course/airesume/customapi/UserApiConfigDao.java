package cn.course.airesume.customapi;

import jakarta.annotation.PostConstruct;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

/**
 * 学生自定义 API 配置的数据访问（v2.0）。
 *
 * <p>配置项按 user_id 隔离；headers/params 以 JSON 文本存储，tags 以逗号分隔，
 * 标签过滤使用 MySQL 的 FIND_IN_SET，避免 LIKE 误命中。
 */
@Repository // 自定义 API 配置表的数据访问层
public class UserApiConfigDao {
    private static final Logger log = LoggerFactory.getLogger(UserApiConfigDao.class); // 记录建表与补列的结果

    // 建表语句：启动时执行 IF NOT EXISTS，缺表自动补上
    private static final String CREATE_SQL = """
            CREATE TABLE IF NOT EXISTS user_api_config (
              id           BIGINT AUTO_INCREMENT PRIMARY KEY,
              user_id      BIGINT       NOT NULL,
              name         VARCHAR(60)  NOT NULL,
              method       VARCHAR(10)  NOT NULL DEFAULT 'GET',
              url          VARCHAR(500) NOT NULL,
              headers_json TEXT         NULL,
              params_json  TEXT         NULL,
              extra_json   TEXT         NULL,
              body_type    VARCHAR(20)  NOT NULL DEFAULT 'none',
              body_json    TEXT         NULL,
              group_name   VARCHAR(40)  NOT NULL DEFAULT '默认分组',
              tags         VARCHAR(200) NOT NULL DEFAULT '',
              timeout_ms   INT          NOT NULL DEFAULT 15000,
              retries      INT          NOT NULL DEFAULT 0,
              enabled      TINYINT      NOT NULL DEFAULT 1,
              created_at   DATETIME     NOT NULL,
              updated_at   DATETIME     NOT NULL,
              KEY idx_uac_user (user_id),
              CONSTRAINT fk_uac_user FOREIGN KEY (user_id) REFERENCES sys_user (id) ON DELETE CASCADE
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci""";

    // 公共字段列表：两个时间字段都格式化成「年-月-日 时:分」
    private static final String COLS = "id, user_id, name, method, url, headers_json, params_json, extra_json, "
            + "body_type, body_json, group_name, tags, timeout_ms, retries, enabled, "
            + "DATE_FORMAT(created_at, '%Y-%m-%d %H:%i') AS created_at, "
            + "DATE_FORMAT(updated_at, '%Y-%m-%d %H:%i') AS updated_at";

    private final JdbcTemplate jdbc; // 执行 SQL 的模板

    // 注入数据源模板
    public UserApiConfigDao(JdbcTemplate jdbc) {
        this.jdbc = jdbc; // 保存引用
    }

    // 配置行记录：headersJson/paramsJson/bodyJson 都是 JSON 字符串，enabled 用 boolean 表达
    public record Row(long id, long userId, String name, String method, String url,
                      String headersJson, String paramsJson, String bodyType, String bodyJson,
                      String groupName, String tags, int timeoutMs, int retries, boolean enabled,
                      String createdAt, String updatedAt, String extraJson) {
    }

    /** 启动时自动补建表，并补齐 v2.6 新增的 extra_json 列，避免漏跑迁移脚本。 */
    @PostConstruct // 容器初始化后执行一次
    void ensureTable() {
        try {
            jdbc.execute(CREATE_SQL); // 建表（已存在则跳过）
            Integer hasExtra = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.columns "
                            + "WHERE table_schema=DATABASE() AND table_name='user_api_config' AND column_name='extra_json'",
                    Integer.class); // 查系统表确认新列是否存在
            if (hasExtra != null && hasExtra == 0) {
                jdbc.execute("ALTER TABLE user_api_config ADD COLUMN extra_json TEXT NULL AFTER params_json"); // 老库补列
                log.info("user_api_config 已自动补充 extra_json 列（v2.6）"); // 补列成功留痕
            }
        } catch (Exception e) {
            log.warn("user_api_config 表初始化失败（请执行 db/migration-v2.0-custom-api.sql 与 "
                    + "db/migration-v2.6-custom-api-model.sql）：{}", e.getMessage()); // 自愈失败时提示手动执行迁移脚本
        }
    }

    // 行映射器，供各查询复用
    private static final RowMapper<Row> MAPPER = (rs, i) -> map(rs);

    // 按列名逐字段组装 Row
    private static Row map(ResultSet rs) throws SQLException {
        return new Row(
                rs.getLong("id"), rs.getLong("user_id"), rs.getString("name"),
                rs.getString("method"), rs.getString("url"),
                rs.getString("headers_json"), rs.getString("params_json"),
                rs.getString("body_type"), rs.getString("body_json"),
                rs.getString("group_name"), rs.getString("tags"),
                rs.getInt("timeout_ms"), rs.getInt("retries"), rs.getInt("enabled") == 1, // 0/1 转成布尔值
                rs.getString("created_at"), rs.getString("updated_at"), rs.getString("extra_json"));
    }

    // 列表查询：关键字、分组、标签三个条件可任意组合
    public List<Row> listByUser(long userId, String q, String group, String tag) {
        StringBuilder sql = new StringBuilder("SELECT " + COLS + " FROM user_api_config WHERE user_id=?"); // 基础条件：只看本人
        List<Object> args = new ArrayList<>(); // 与占位符顺序一致的参数
        args.add(userId); // 用户主键
        if (q != null && !q.isBlank()) {
            sql.append(" AND (name LIKE ? OR url LIKE ? OR tags LIKE ? OR extra_json LIKE ?)"); // 关键字匹配名称、地址、标签与扩展配置
            String like = "%" + q.trim() + "%"; // 数据库端模糊匹配要自己拼百分号
            args.add(like); // 名称条件
            args.add(like); // 地址条件
            args.add(like); // 标签条件
            args.add(like); // 扩展配置条件
        }
        if (group != null && !group.isBlank()) {
            sql.append(" AND group_name=?"); // 分组精确匹配
            args.add(group.trim());
        }
        if (tag != null && !tag.isBlank()) {
            sql.append(" AND FIND_IN_SET(?, tags) > 0"); // 用 FIND_IN_SET 做逗号列表的精确成员判断，避免 LIKE 误命中子串
            args.add(tag.trim());
        }
        sql.append(" ORDER BY updated_at DESC, id DESC"); // 最近编辑的排前面，同一时刻按 id 兜底保证顺序稳定
        return jdbc.query(sql.toString(), MAPPER, args.toArray()); // 参数展开传入，防止注入
    }

    // 按主键查配置，归属校验由服务层完成
    public Optional<Row> findById(long id) {
        List<Row> list = jdbc.query("SELECT " + COLS + " FROM user_api_config WHERE id=?", MAPPER, id);
        return list.stream().findFirst(); // 最多一条
    }

    /** 全量配置（仅启动时做历史明文请求头加密迁移用）。 */
    public List<Row> listAll() {
        return jdbc.query("SELECT " + COLS + " FROM user_api_config", MAPPER); // 不加 user_id 条件，调用方必须限定用途
    }

    /** 只更新请求头 JSON（迁移与敏感值重写用）。 */
    public int updateHeaders(long id, String headersJson) {
        return jdbc.update("UPDATE user_api_config SET headers_json=? WHERE id=?", headersJson, id); // 只改一列，不动更新时间
    }

    // 统计某用户的配置数量（用于额度限制）
    public int countByUser(long userId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(*) FROM user_api_config WHERE user_id=?", Integer.class, userId);
        return n == null ? 0 : n; // 判空兜底
    }

    // 统计同名配置数量（用于重名判断）
    public int countByName(long userId, String name) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM user_api_config WHERE user_id=? AND name=?", Integer.class, userId, name);
        return n == null ? 0 : n;
    }

    // 取该用户用过的分组名（去重并排序），供前端下拉
    public List<String> groups(long userId) {
        return jdbc.queryForList(
                "SELECT DISTINCT group_name FROM user_api_config WHERE user_id=? ORDER BY group_name",
                String.class, userId);
    }

    // 取该用户的标签原始串（逗号分隔），由服务层拆开去重
    public List<String> tags(long userId) {
        return jdbc.queryForList(
                "SELECT tags FROM user_api_config WHERE user_id=? AND tags<>'' ORDER BY updated_at DESC",
                String.class, userId);
    }

    /**
     * 插入并返回自增主键。
     *
     * <p>用 {@link KeyHolder} 与 INSERT 同一条语句取主键，避免连接池下
     * 「另起一次 SELECT LAST_INSERT_ID()」拿到其它连接的 0。
     */
    public long insert(long userId, String name, String method, String url,
                       String headersJson, String paramsJson, String bodyType, String bodyJson,
                       String groupName, String tags, int timeoutMs, int retries, boolean enabled,
                       String extraJson) {
        String sql = "INSERT INTO user_api_config (user_id, name, method, url, headers_json, params_json, "
                + "extra_json, body_type, body_json, group_name, tags, timeout_ms, retries, enabled, "
                + "created_at, updated_at) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,NOW(),NOW())"; // 两个时间由数据库取当前时间
        KeyHolder keyHolder = new GeneratedKeyHolder(); // 承接数据库回传的自增主键
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS); // 声明需要返回主键
            ps.setLong(1, userId); // 第 1 个占位符：所属用户
            ps.setString(2, name); // 配置名称
            ps.setString(3, method); // HTTP 方法
            ps.setString(4, url); // 请求地址
            ps.setString(5, headersJson); // 请求头 JSON
            ps.setString(6, paramsJson); // 查询参数 JSON
            ps.setString(7, extraJson); // 扩展配置（如模型名）
            ps.setString(8, bodyType); // 请求体类型
            ps.setString(9, bodyJson); // 请求体 JSON
            ps.setString(10, groupName); // 分组名
            ps.setString(11, tags); // 标签串
            ps.setInt(12, timeoutMs); // 超时毫秒
            ps.setInt(13, retries); // 重试次数
            ps.setInt(14, enabled ? 1 : 0); // 布尔转 0/1
            return ps; // 交给框架执行
        }, keyHolder);
        Number key = keyHolder.getKey(); // 取回主键
        return key == null ? -1 : key.longValue(); // 取不到按失败处理
    }

    // 更新配置：where 条件带 user_id，避免越权改他人数据
    public int update(long id, long userId, String name, String method, String url,
                      String headersJson, String paramsJson, String bodyType, String bodyJson,
                      String groupName, String tags, int timeoutMs, int retries, boolean enabled,
                      String extraJson) {
        return jdbc.update("UPDATE user_api_config SET name=?, method=?, url=?, headers_json=?, params_json=?, "
                        + "extra_json=?, body_type=?, body_json=?, group_name=?, tags=?, timeout_ms=?, retries=?, "
                        + "enabled=?, updated_at=NOW() WHERE id=? AND user_id=?",
                name, method, url, headersJson, paramsJson, extraJson, bodyType, bodyJson,
                groupName, tags, timeoutMs, retries, enabled ? 1 : 0, id, userId); // 返回影响行数供上层判断
    }

    // 删除配置：同样带 user_id 条件做越权保护
    public int delete(long id, long userId) {
        return jdbc.update("DELETE FROM user_api_config WHERE id=? AND user_id=?", id, userId);
    }
}
