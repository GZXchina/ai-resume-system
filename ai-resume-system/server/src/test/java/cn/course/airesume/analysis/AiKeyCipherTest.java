package cn.course.airesume.analysis;

// 断言工具：相等 / 不等 / 真假三类比较
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

// Base64 用于把 32 字节密钥转成字符串配置（与配置文件里的写法一致）
import java.util.Base64;
// @BeforeEach：每个用例前重建被测对象
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * API-KEY 加密单元测试（v1.9）：AES-256-GCM 往返、随机 IV、密文格式、历史明文与掩码。
 */
// 被测类：AES-256-GCM 加解密与密钥掩码工具
class AiKeyCipherTest {

    // 每个用例前重新构造，避免用例之间共享状态
    private AiKeyCipher cipher;

    // @BeforeEach：准备一个确定性的 32 字节密钥
    @BeforeEach
    void setUp() {
        // AES-256 要求密钥正好 32 字节
        byte[] key = new byte[32];
        // 用 i*7+1 生成非全零字节，保证密钥有区分度
        for (int i = 0; i < key.length; i++) key[i] = (byte) (i * 7 + 1);
        // Base64 编码后传入构造器
        cipher = new AiKeyCipher(Base64.getEncoder().encodeToString(key));
    }

    // 往返测试：加密结果必须能还原成原明文
    @Test
    @DisplayName("加密后可解密还原，且带 enc:v1: 前缀")
    void encryptAndDecryptRoundTrip() {
        // 模拟一个真实的 sk- 前缀密钥
        String plain = "sk-abcdefghijklmnop123456";
        // 加密，得到准备入库的密文串
        String stored = cipher.encrypt(plain);
        // 工具应能识别该串是密文
        assertTrue(AiKeyCipher.isEncrypted(stored));
        // 密文格式固定 enc:v1: 前缀，便于将来平滑升级加密版本
        assertTrue(stored.startsWith("enc:v1:"));
        // 密文与原文必然不同
        assertNotEquals(plain, stored);
        // 密文里不能残留明文片段，否则等于「假加密」
        assertFalse(stored.contains(plain));
        // 解密后与原文完全一致，验证往返无损
        assertEquals(plain, cipher.decrypt(stored));
    }

    // 同一明文两次加密结果不同，原因是用随机 IV
    @Test
    @DisplayName("同一明文两次加密结果不同（随机 IV）")
    void randomIvProducesDifferentCipherText() {
        // 同一条明文
        String plain = "sk-abcdefghijklmnop123456";
        // 两次加密结果必须不同，否则退化为确定性加密、可被彩虹表反查
        assertNotEquals(cipher.encrypt(plain), cipher.encrypt(plain));
    }

    // 历史数据兼容：升级前存的是明文，升级后仍要能读
    @Test
    @DisplayName("历史明文（未加密）原样返回，便于平滑迁移")
    // 未加密的值原样返回，不做猜测性解密
    void legacyPlainTextIsReturnedAsIs() {
        assertEquals("sk-legacy-plain-text", cipher.decrypt("sk-legacy-plain-text"));
    }

    // 异常输入一律返回空串，避免「读不到密钥」变成 500
    @Test
    @DisplayName("空值与损坏密文返回空串，不抛异常")
    void blankAndBrokenValue() {
        // 空串加密得空串
        assertEquals("", cipher.encrypt(""));
        // null 加密得空串
        assertEquals("", cipher.encrypt(null));
        // null 解密得空串
        assertEquals("", cipher.decrypt(null));
        // 前缀正确但内容不是合法 Base64
        assertEquals("", cipher.decrypt("enc:v1:not-base64!!"));
        // Base64 合法但长度不足以容纳 IV 与认证标签
        assertEquals("", cipher.decrypt("enc:v1:" + Base64.getEncoder().encodeToString(new byte[8])));
        // 长度足够但 GCM 校验会失败（密文被篡改或伪造）
        assertEquals("", cipher.decrypt("enc:v1:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"));
    }

    // 掩码规则：只保留前 3 位与后 4 位，中间固定 ****
    @Test
    @DisplayName("掩码只保留前 3 位与后 4 位")
    // 正常长度密钥的掩码结果
    void mask() {
        // 长度足够时露出首尾两位片段
        assertEquals("sk-****cdef", AiKeyCipher.mask("sk-abcdefghijcdef"));
        // 过短（5 位）无法露出首尾，整体替换为 ****
        assertEquals("****", AiKeyCipher.mask("short"));
        // null 返回空串
        assertEquals("", AiKeyCipher.mask(null));
        // 纯空格返回空串
        assertEquals("", AiKeyCipher.mask("   "));
    }
}
