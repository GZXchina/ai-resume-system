package cn.course.airesume.auth;

import jakarta.annotation.PostConstruct;
import java.sql.Timestamp;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 登录凭证服务（v1.7 起持久化到 auth_token 表）。
 *
 * <p>与 v1.6 内存实现的差异：
 * <ul>
 *   <li>凭证落库，服务重启后仍有效，学生无需重新登录；</li>
 *   <li>过期时间滑动续期（默认 12 小时），续期写库做 5 分钟节流，避免每个请求一次 UPDATE；</li>
 *   <li>内存只保留 30 秒短 TTL 缓存，减少鉴权查库；</li>
 *   <li>账号禁用/删除时同时清库与清缓存，保证本实例立即踢下线（BR-USER-04）；</li>
 *   <li>auth_token.user_id 上有 ON DELETE CASCADE，删除用户自动清理凭证。</li>
 * </ul>
 * 多实例部署时缓存最多滞后 30 秒；如需强一致可把 CACHE_TTL_MILLIS 调小。
 */
@Component // 交给 Spring 管理，被拦截器和认证接口共用同一个单例
public class TokenService {
    private static final Logger log = LoggerFactory.getLogger(TokenService.class); // 记录启动自愈与续期失败的日志

    /** 缓存有效期：期间不再查库，跨实例场景下最迟 30 秒感知凭证被删除 */
    private static final long CACHE_TTL_MILLIS = 30_000;
    /** 滑动续期写库节流：同一凭证 5 分钟内只更新一次 expires_at */
    private static final long SLIDE_INTERVAL_MILLIS = 5 * 60_000L;
    /** 缓存容量上限，超出后先清过期项，再退化为整体重建 */
    private static final int CACHE_MAX = 20_000;

    // 凭证表的建表语句：启动时执行 IF NOT EXISTS，缺表也能自动补上
    private static final String CREATE_SQL = """
            CREATE TABLE IF NOT EXISTS auth_token (
              token        VARCHAR(64) NOT NULL,
              user_id      BIGINT      NOT NULL,
              created_at   DATETIME    NOT NULL,
              expires_at   DATETIME    NOT NULL,
              last_seen_at DATETIME    NOT NULL,
              PRIMARY KEY (token),
              KEY idx_token_user (user_id),
              KEY idx_token_expires (expires_at),
              CONSTRAINT fk_token_user FOREIGN KEY (user_id) REFERENCES sys_user (id) ON DELETE CASCADE
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_general_ci""";

    // 缓存的单条内容：记录令牌属于谁、何时过期、何时校验过、何时续期过
    private static final class Entry {
        final long userId; // 令牌绑定的用户主键，鉴权通过后返回给上层
        volatile long expiresAt; // 过期时间戳（毫秒），续期时会被就地更新
        volatile long checkedAt; // 最近一次校验时间，用于判断是否已超过缓存 TTL
        volatile long lastSlide; // 最近一次滑动续期写库时间，用于节流

        // 新建缓存项时把三个时间戳都初始化为当前时刻
        Entry(long userId, long expiresAt, long now) {
            this.userId = userId; // 绑定用户
            this.expiresAt = expiresAt; // 保存过期时间
            this.checkedAt = now; // 刚查过库，校验时间记为当前
            this.lastSlide = now; // 刚写过库，续期时间记为当前
        }
    }

    private final JdbcTemplate jdbc; // 凭证表读写入口
    private final long ttlMillis; // 令牌有效期（毫秒），由配置项换算而来
    private final Map<String, Entry> cache = new ConcurrentHashMap<>(); // 令牌到缓存项的映射，支撑并发鉴权

    // 注入数据源与有效期配置，ttlHours 缺省 12 小时
    public TokenService(JdbcTemplate jdbc, @Value("${auth.token-ttl-hours:12}") long ttlHours) {
        this.jdbc = jdbc; // 保存数据源引用
        this.ttlMillis = Math.max(1, ttlHours) * 3600_000L; // 小时换算成毫秒，并保证至少 1 小时，防止配置写 0 导致立即过期
    }

    /** 启动自愈：表缺失时自动建表（避免忘记执行迁移脚本），并清理历史过期凭证。 */
    @PostConstruct // 容器初始化完成后执行一次
    void initStorage() {
        try {
            jdbc.execute(CREATE_SQL); // 建表（已存在则跳过）
            int removed = jdbc.update("DELETE FROM auth_token WHERE expires_at < ?",
                    new Timestamp(System.currentTimeMillis())); // 清掉历史过期令牌，避免表无限增长
            if (removed > 0) log.info("启动清理过期登录凭证 {} 条", removed); // 有清理时打一条日志便于排查
        } catch (Exception e) {
            log.error("登录凭证表初始化失败，登录将不可用：{}", e.getMessage()); // 建表失败不阻断启动，但登录功能会异常，需告警
        }
    }

    // 签发新令牌：写库 + 写缓存 + 顺手清理该用户的过期令牌
    public String issue(long userId) {
        String token = UUID.randomUUID().toString().replace("-", ""); // 用 UUID 去掉横线得到 32 位随机令牌，不可预测
        long now = System.currentTimeMillis(); // 当前时间戳，作为创建时间与基准
        long expires = now + ttlMillis; // 过期时间 = 当前 + 有效期
        Timestamp ts = new Timestamp(now); // 复用同一个时间对象，保证创建时间与最后活跃时间一致
        jdbc.update("INSERT INTO auth_token (token, user_id, created_at, expires_at, last_seen_at) VALUES (?,?,?,?,?)",
                token, userId, ts, new Timestamp(expires), ts); // 凭证落库，重启后仍可校验
        // 顺手清理该用户已过期凭证，避免表无限增长
        jdbc.update("DELETE FROM auth_token WHERE user_id = ? AND expires_at < ?", userId, ts);
        putCache(token, new Entry(userId, expires, now)); // 写入内存缓存，下一次请求无需查库
        return token; // 返回令牌给前端保存
    }

    /** 返回 userId；无效或过期返回 null。 */
    public Long resolve(String token) {
        if (token == null || token.isBlank()) return null; // 未携带令牌：直接判定为未登录
        long now = System.currentTimeMillis(); // 本次鉴权的基准时间
        Entry e = cache.get(token); // 先查内存缓存，命中可省一次查库
        if (e != null) {
            if (now >= e.expiresAt) {
                cache.remove(token); // 缓存里已过期：先清缓存
                jdbc.update("DELETE FROM auth_token WHERE token = ?", token); // 再删库中记录，避免残留
                return null; // 过期视为无效
            }
            if (now - e.checkedAt < CACHE_TTL_MILLIS) {
                slide(token, e, now); // 缓存仍新鲜：顺便尝试滑动续期（内部有节流）
                return e.userId; // 直接返回绑定的用户主键
            }
        }
        return loadFromDb(token, now); // 缓存未命中或已过 TTL：回源查库
    }

    // 回源查库校验令牌，并完成滑动续期与回填缓存
    private Long loadFromDb(String token, long now) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT user_id, expires_at FROM auth_token WHERE token = ?", token); // 只取判断所需的两个字段
        if (rows.isEmpty()) {
            cache.remove(token); // 库里没有：可能是已被登出或吊销，清掉可能的脏缓存
            return null; // 令牌无效
        }
        Map<String, Object> row = rows.get(0); // 令牌是主键，最多一行
        long userId = ((Number) row.get("user_id")).longValue(); // 数字字段统一按 Number 取值，避免类型差异
        long expiresAt = ((java.util.Date) row.get("expires_at")).getTime(); // DATETIME 映射为 Date，转成毫秒时间戳
        if (expiresAt <= now) {
            jdbc.update("DELETE FROM auth_token WHERE token = ?", token); // 已过期：顺便删除，起惰性清理作用
            cache.remove(token); // 同步清缓存
            return null; // 过期视为无效
        }
        long newExpires = now + ttlMillis; // 滑动续期：每次有效访问都把过期时间往后推
        jdbc.update("UPDATE auth_token SET expires_at = ?, last_seen_at = ? WHERE token = ?",
                new Timestamp(newExpires), new Timestamp(now), token); // 回源时必然写库一次，无需再节流
        putCache(token, new Entry(userId, newExpires, now)); // 用最新过期时间回填缓存
        return userId; // 鉴权通过
    }

    // 缓存命中路径下的滑动续期：受 5 分钟节流限制，减少写库压力
    private void slide(String token, Entry e, long now) {
        if (now - e.lastSlide < SLIDE_INTERVAL_MILLIS) return; // 距上次写库不足节流窗口：本次跳过
        long newExpires = now + ttlMillis; // 计算新的过期时间
        try {
            jdbc.update("UPDATE auth_token SET expires_at = ?, last_seen_at = ? WHERE token = ?",
                    new Timestamp(newExpires), new Timestamp(now), token); // 把续期结果落库
        } catch (Exception ex) {
            // 续期失败不影响本次鉴权，下次命中缓存时再试
            log.warn("凭证续期失败：{}", ex.getMessage()); // 仅告警，不向上抛异常
            return; // 提前返回，缓存里的时间戳保持原样
        }
        e.expiresAt = newExpires; // 同步缓存中的过期时间
        e.lastSlide = now; // 记录本次写库时间，供下次节流判断
        e.checkedAt = now; // 续期相当于一次有效校验，刷新校验时间
    }

    // 登出/主动作废单个令牌
    public void revoke(String token) {
        if (token == null || token.isBlank()) return; // 没带令牌时无需处理
        cache.remove(token); // 先清缓存，保证本实例立即失效
        jdbc.update("DELETE FROM auth_token WHERE token = ?", token); // 再删库，保证其他实例最迟 30 秒后失效
    }

    /** 账号被禁用/状态变化时，使其全部凭证立即失效（BR-USER-04）。 */
    public void revokeByUser(long userId) {
        cache.entrySet().removeIf(e -> e.getValue().userId == userId); // 清掉该用户名下所有缓存项
        jdbc.update("DELETE FROM auth_token WHERE user_id = ?", userId); // 删掉该用户的全部令牌记录
    }

    // 写缓存，并在容量达到上限时先清理再兜底重建
    private void putCache(String token, Entry e) {
        if (cache.size() >= CACHE_MAX) {
            long now = System.currentTimeMillis(); // 取当前时间用于判断过期项
            cache.entrySet().removeIf(en -> now >= en.getValue().expiresAt); // 先清掉已过期的缓存项
            if (cache.size() >= CACHE_MAX) cache.clear(); // 清完仍满（都是有效令牌）：整体重建，宁可多查库也不撑爆内存
        }
        cache.put(token, e); // 写入（或覆盖）缓存项
    }

    /** 供管理端展示：当前有效凭证数量。 */
    public int activeCount() {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM auth_token WHERE expires_at > ?",
                Integer.class, new Timestamp(System.currentTimeMillis())); // 只统计未过期的令牌
        return n == null ? 0 : n; // 查询结果为 null 时按 0 处理，避免拆箱空指针
    }
}
