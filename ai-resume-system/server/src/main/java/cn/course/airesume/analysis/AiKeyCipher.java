package cn.course.airesume.analysis;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * API-KEY 加密存储（v1.9）：AES-256-GCM，随机 IV，密文格式 {@code enc:v1:base64(iv||cipher||tag)}。
 *
 * <p>主密钥优先级：
 * <ol>
 *   <li>配置项 {@code ai.secret-key}（Base64 或任意口令，任意口令经 SHA-256 派生）；</li>
 *   <li>本机密钥文件 {@code ~/.ai-resume/ai-secret.key}（首次启动自动生成，32 字节随机数）；</li>
 *   <li>以上都不可用时使用进程内随机密钥（仅本次运行有效，重启后密文无法解密，会回落到环境变量密钥）。</li>
 * </ol>
 *
 * <p>解密失败不抛异常，由调用方按「未配置密钥」处理，避免损坏的历史数据阻塞服务启动。
 */
@Component // 注册为 Bean：AiSettingsService 保存/读取密钥时都要用它
public class AiKeyCipher {
    private static final Logger log = LoggerFactory.getLogger(AiKeyCipher.class); // 密钥生成/解密失败时留痕，但不打印密钥本身

    private static final String PREFIX = "enc:v1:"; // 密文标记：同时用于识别「这条是不是密文」与版本化
    private static final int IV_LEN = 12; // GCM 推荐 12 字节 IV（96 bit）
    private static final int TAG_BITS = 128; // 认证标签 128 bit：防篡改
    private static final Path KEY_FILE =
            Paths.get(System.getProperty("user.home", "."), ".ai-resume", "ai-secret.key"); // 本机密钥文件位置：用户主目录下

    private final SecretKeySpec key; // 实际加密用的对称密钥（AES-256）
    private final SecureRandom random = new SecureRandom(); // 加密随机数源：用于每次生成不可预测的 IV

    // 启动时解析主密钥：配置优先，其次本机文件，最后进程内临时密钥
    public AiKeyCipher(@Value("${ai.secret-key:}") String configuredSecret) {
        this.key = new SecretKeySpec(resolveKey(configuredSecret), "AES"); // 原始字节包装成 AES 密钥
    }

    /** 是否为系统加密后的密文。 */
    public static boolean isEncrypted(String value) {
        return value != null && value.startsWith(PREFIX); // 只认 enc:v1: 前缀，历史明文不受影响
    }

    /** 加密；空值原样返回空串。 */
    public String encrypt(String plain) {
        if (plain == null || plain.isBlank()) return ""; // 空密钥不必加密，也避免产生「空密文」歧义
        try {
            byte[] iv = new byte[IV_LEN]; // 每次加密独立 IV
            random.nextBytes(iv); // 安全随机填充：同一明文两次加密结果不同
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding"); // GCM 模式：带完整性校验
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv)); // 初始化加密，指定 IV 与 tag 长度
            byte[] encrypted = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8)); // 密文尾部已含 GCM tag
            byte[] out = new byte[iv.length + encrypted.length]; // 拼接缓冲区：IV || 密文(+tag)
            System.arraycopy(iv, 0, out, 0, iv.length); // 前 12 字节放 IV
            System.arraycopy(encrypted, 0, out, iv.length, encrypted.length); // 剩余放密文
            return PREFIX + Base64.getEncoder().encodeToString(out); // 加前缀并 Base64：可直接存 varchar
        } catch (Exception e) {
            throw new IllegalStateException("API-KEY 加密失败：" + e.getMessage(), e); // 加密失败属于严重问题，直接抛
        }
    }

    /**
     * 解密；空值返回空串，历史明文（未带前缀）原样返回，解密失败返回空串。
     */
    public String decrypt(String stored) {
        if (stored == null || stored.isBlank()) return ""; // 空值直接返回
        String value = stored.trim(); // 去首尾空白，避免落库时带入空格
        if (!isEncrypted(value)) return value; // 历史明文：原样返回，保证向后兼容
        try {
            byte[] raw = Base64.getDecoder().decode(value.substring(PREFIX.length())); // 去掉前缀后 Base64 解码
            if (raw.length <= IV_LEN) return ""; // 长度不足：数据损坏，按空处理
            byte[] iv = new byte[IV_LEN]; // 复出 IV
            System.arraycopy(raw, 0, iv, 0, IV_LEN); // 前 12 字节即 IV
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding"); // 与加密端使用同一算法
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv)); // 用同一 IV 与 tag 长度初始化
            byte[] plain = cipher.doFinal(raw, IV_LEN, raw.length - IV_LEN); // 从第 12 字节开始解密（GCM 会校验 tag）
            return new String(plain, StandardCharsets.UTF_8); // 还原为 UTF-8 字符串
        } catch (Exception e) {
            log.warn("API-KEY 解密失败（密钥文件可能已更换）：{}", e.getMessage()); // 记警告但不抛：坏数据不该阻断启动
            return ""; // 调用方按「未配置密钥」处理
        }
    }

    // 主密钥解析：配置值 → Base64 原样使用（16/24/32 字节）或 SHA-256 派生；否则读/建本机密钥文件
    private static byte[] resolveKey(String configured) {
        if (configured != null && !configured.isBlank()) { // 配置了就用配置
            String s = configured.trim();
            try {
                byte[] raw = Base64.getDecoder().decode(s); // 先当作 Base64 密钥尝试
                if (raw.length == 16 || raw.length == 24 || raw.length == 32) return raw; // AES-128/192/256 合法长度
            } catch (IllegalArgumentException ignored) {
                // 非 Base64：按口令处理
            }
            return sha256(s.getBytes(StandardCharsets.UTF_8)); // 普通口令：固定长度派生，避免弱口令直接当密钥
        }
        try {
            if (Files.isRegularFile(KEY_FILE)) { // 有本机密钥文件就复用
                byte[] raw = Files.readAllBytes(KEY_FILE);
                if (raw.length == 16 || raw.length == 24 || raw.length == 32) return raw; // 长度合法直接用
                log.warn("密钥文件长度异常（{} 字节），将重新生成", raw.length); // 长度不对：视为损坏，下面重新生成
            }
            byte[] raw = new byte[32]; // 32 字节 = AES-256
            new SecureRandom().nextBytes(raw); // 安全随机生成
            Files.createDirectories(KEY_FILE.getParent()); // 确保 ~/.ai-resume 存在
            Files.write(KEY_FILE, raw,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE); // 覆盖写入（注意不是追加）
            restrictPermissions(KEY_FILE); // 收紧文件权限，尽量只允许属主读写
            log.info("已生成本机 API-KEY 加密密钥：{}", KEY_FILE); // 只打路径，不打密钥内容
            return raw; // 返回新密钥
        } catch (Exception e) {
            // 文件系统不可用（只读容器等）：退回进程内临时密钥，保证功能可用但重启后旧密文失效
            log.warn("本机密钥文件不可用（{}），本次运行使用临时密钥", e.getMessage());
            byte[] raw = new byte[32];
            new SecureRandom().nextBytes(raw); // 临时随机密钥
            return raw;
        }
    }

    // 收紧密钥文件权限：仅属主可读写（Windows 不支持 POSIX 权限，异常忽略）
    private static void restrictPermissions(Path file) {
        try {
            Files.setPosixFilePermissions(file, Set.of(
                    PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)); // rw-------
        } catch (Exception ignored) {
            // Windows 不支持 POSIX 权限，忽略
        }
    }

    // SHA-256 派生：把任意长度口令压成 32 字节密钥
    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e); // JDK 必然支持，属于不可恢复错误
        }
    }

    /** 密钥掩码：仅保留前缀 3 位与后 4 位，供前端展示。 */
    public static String mask(String plain) {
        if (plain == null || plain.isBlank()) return ""; // 无密钥显示空
        String s = plain.trim();
        if (s.length() <= 8) return "****"; // 太短：全部遮住，避免只剩几位等于泄露
        return s.substring(0, 3) + "****" + s.substring(s.length() - 4); // 例：sk-****abcd
    }
}
