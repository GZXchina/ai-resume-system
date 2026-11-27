package cn.course.airesume.user;

import cn.course.airesume.auth.LoginUser;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

@Repository // 声明为数据访问层组件，供认证与后台管理复用
public class UserDao {
    private final JdbcTemplate jdbc; // 底层用 JdbcTemplate 直接执行 SQL

    // 注入数据源模板
    public UserDao(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    // 行映射器：把结果集的一行转成 LoginUser，供所有查询复用
    private static final RowMapper<LoginUser> MAPPER = (rs, i) -> map(rs);

    // 具体映射逻辑：按列名取值，列名与 SELECT 语句中的字段保持一致
    private static LoginUser map(ResultSet rs) throws SQLException {
        return new LoginUser(
                rs.getLong("id"), // 主键
                rs.getString("account"), // 登录账号
                rs.getString("name"), // 昵称
                rs.getString("role"), // 角色：ADMIN / STUDENT
                rs.getString("status")); // 账号状态：ACTIVE / DISABLED
    }

    // 按主键查用户，供拦截器根据令牌里的 userId 还原登录身份
    public Optional<LoginUser> findById(long id) {
        List<LoginUser> list = jdbc.query(
                "SELECT id, account, name, role, status FROM sys_user WHERE id = ?", MAPPER, id); // 显式列出字段，避免带出密码散列
        return list.stream().findFirst(); // 最多一条，统一包装成 Optional 让调用方处理不存在的情况
    }

    // 按账号查用户，注册查重与登录校验都会用到
    public Optional<LoginUser> findByAccount(String account) {
        List<LoginUser> list = jdbc.query(
                "SELECT id, account, name, role, status FROM sys_user WHERE account = ?", MAPPER, account);
        return list.stream().findFirst(); // 未查到则为空 Optional
    }

    // 单独取密码散列：与用户信息分开查询，避免敏感字段到处传递
    public String passwordHashOf(String account) {
        List<String> list = jdbc.query(
                "SELECT password_hash FROM sys_user WHERE account = ?",
                (rs, i) -> rs.getString(1), account); // 单列查询用简化映射器，直接取第一列
        return list.isEmpty() ? null : list.get(0); // 无记录返回 null，由调用方按「校验失败」处理
    }

    // 新增用户：角色固定为学生、状态默认启用，创建时间取数据库当前时间
    public long insert(String account, String passwordHash, String name) {
        jdbc.update(
                "INSERT INTO sys_user (account, password_hash, name, role, status, created_at) VALUES (?,?,?,'STUDENT','ACTIVE',NOW())",
                account, passwordHash, name); // 只接收已散列的密码，明文永不入库
        Long id = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class); // 取本次连接上的自增主键
        return id == null ? -1 : id; // 取不到返回 -1，由上层判定为注册失败
    }

    // 启用/禁用账号，后台管理使用；禁用后该用户已有令牌会被一并吊销
    public void updateStatus(long id, String status) {
        jdbc.update("UPDATE sys_user SET status = ? WHERE id = ?", status, id);
    }

    /** 修改密码：只写新的 PBKDF2 哈希，明文不落库。 */
    public int updatePassword(long id, String passwordHash) {
        return jdbc.update("UPDATE sys_user SET password_hash = ? WHERE id = ?", passwordHash, id); // 返回影响行数供上层判断是否成功
    }
}
