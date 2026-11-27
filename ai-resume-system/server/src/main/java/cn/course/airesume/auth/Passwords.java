package cn.course.airesume.auth;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.spec.KeySpec;
import java.util.Base64;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * PBKDF2-HMAC-SHA256 密码散列，格式：iterations:base64(salt):base64(hash)。
 * 与 db/data.sql 种子数据一致（120000 次迭代、32 字节输出）。
 */
public final class Passwords {
    private static final int ITERATIONS = 120000; // 迭代次数，越高越难暴力破解，需与种子数据里的取值一致
    private static final int KEY_BITS = 256; // 派生密钥长度（位），即散列结果 32 字节
    private static final SecureRandom RANDOM = new SecureRandom(); // 密码学安全随机源，用于生成每个用户独立的盐值

    // 私有构造：纯静态工具类，禁止实例化
    private Passwords() {}

    // 生成可存库的密码串：迭代次数与盐值一并写入，便于日后平滑升级迭代次数
    public static String hash(String password) {
        byte[] salt = new byte[16]; // 16 字节盐，保证相同明文密码得到不同散列
        RANDOM.nextBytes(salt); // 用安全随机源填充盐值
        // 拼成「迭代次数:base64(盐):base64(散列)」三段式字符串，冒号分隔便于解析
        return ITERATIONS + ":" + Base64.getEncoder().encodeToString(salt) + ":"
                + Base64.getEncoder().encodeToString(derive(password, salt, ITERATIONS));
    }

    // 校验明文密码与库中散列是否匹配
    public static boolean verify(String password, String stored) {
        try {
            String[] parts = stored.split(":"); // 拆出三段：迭代次数、盐、期望散列
            int it = Integer.parseInt(parts[0]); // 迭代次数以库中记录为准，兼容历史数据
            byte[] salt = Base64.getDecoder().decode(parts[1]); // 还原盐值
            byte[] expect = Base64.getDecoder().decode(parts[2]); // 还原库中保存的散列
            byte[] actual = derive(password, salt, it); // 用相同参数重新计算散列
            return MessageDigest.isEqual(expect, actual); // 常量时间比较，避免时序攻击
        } catch (Exception e) {
            return false; // 格式异常（脏数据、空值）一律视为校验失败，不向调用方泄露细节
        }
    }

    // 核心派生：把明文密码、盐、迭代次数换算成定长散列值
    private static byte[] derive(String password, byte[] salt, int iterations) {
        try {
            KeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, KEY_BITS); // 描述 PBKDF2 的输入参数
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(); // 执行派生并取原始字节
        } catch (Exception e) {
            throw new IllegalStateException("密码散列计算失败", e); // 算法不可用时属于环境错误，抛未检查异常暴露问题
        }
    }
}
