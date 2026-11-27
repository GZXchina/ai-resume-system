package cn.course.airesume.auth;

// 断言工具
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
// Mockito 参数匹配器：anyString() 匹配任意字符串
import static org.mockito.ArgumentMatchers.anyString;
// mock：创建替身对象，不连真实数据库
import static org.mockito.Mockito.mock;
// never：验证某方法从未被调用
import static org.mockito.Mockito.never;
// verify：验证调用确实发生（可校验参数）
import static org.mockito.Mockito.verify;
// when：设定替身的返回值
import static org.mockito.Mockito.when;

// 统一响应包装（code + data + message）
import cn.course.airesume.common.ApiResponse;
// 业务异常，校验失败时抛出
import cn.course.airesume.common.BizException;
// 被测控制器依赖的用户数据访问对象
import cn.course.airesume.user.UserDao;
// 改密接口返回的响应体是 Map
import java.util.Map;
// 每个用例后清理登录上下文
import org.junit.jupiter.api.AfterEach;
// 每个用例前准备替身与数据
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** 修改密码：原密码校验、强度校验、改密后吊销旧凭证。 */
// 改密用例：用 Mock 替代数据库与令牌服务，只验证控制器内的校验逻辑与调用顺序
class AuthControllerPasswordTest {

    // 用户 DAO 替身
    private UserDao userDao;
    // 令牌服务替身
    private TokenService tokenService;
    // 被测控制器
    private AuthController controller;
    // 模拟已登录用户（id / 账号 / 姓名 / 角色 / 状态）
    private final LoginUser me = new LoginUser(1L, "linzhiyuan", "林知远", "STUDENT", "ACTIVE");
    // 库里现存的旧密码哈希，由 setUp 生成
    private String oldHash;

    // @BeforeEach：搭好替身与登录上下文
    @BeforeEach
    void setUp() {
        // Mock 出 DAO，不连数据库
        userDao = mock(UserDao.class);
        // Mock 出令牌服务
        tokenService = mock(TokenService.class);
        // 把替身注入控制器（构造器注入）
        controller = new AuthController(userDao, tokenService);
        // 模拟拦截器已把当前用户放入 ThreadLocal
        AuthContext.set(me);
        // 用生产同一套 PBKDF2 生成旧哈希，保证校验逻辑真实
        oldHash = Passwords.hash("old-pass-1");
        // 查询旧哈希时返回上面构造的值
        when(userDao.passwordHashOf(me.account())).thenReturn(oldHash);
        // 更新密码固定返回影响 1 行
        when(userDao.updatePassword(org.mockito.ArgumentMatchers.eq(1L), anyString())).thenReturn(1);
        // 签发新令牌固定返回 new-token
        when(tokenService.issue(1L)).thenReturn("new-token");
    }

    // @AfterEach：清空 ThreadLocal，避免登录态泄漏到下一个用例
    @AfterEach
    void tearDown() {
        // 清空当前用户
        AuthContext.clear();
    }

    // 构造改密请求体的辅助方法
    private Map<String, String> body(String oldPwd, String newPwd) {
        // 只关心两个字段：原密码与新密码
        return Map.of("oldPassword", oldPwd, "newPassword", newPwd);
    }

    // 原密码错误必须拒绝
    @Test
    @DisplayName("原密码错误时拒绝修改")
    void rejectsWrongOldPassword() {
        // 期望抛出业务异常（而不是返回 code=1）
        BizException e = assertThrows(BizException.class,
                // 用错误的原密码调用改密
                () -> controller.changePassword(body("wrong-pass", "new-pass-1")));
        // 错误信息要定位到「原密码不正确」
        assertTrue(e.getMessage().contains("原密码不正确"), e.getMessage());
        // 关键断言：校验失败时绝不能写库
        verify(userDao, never()).updatePassword(org.mockito.ArgumentMatchers.eq(1L), anyString());
    }

    // 新密码强度：长度不在允许区间时拒绝
    @Test
    @DisplayName("新密码过短或过长时拒绝")
    void rejectsWeakNewPassword() {
        // 5 位过短
        assertThrows(BizException.class, () -> controller.changePassword(body("old-pass-1", "12345")));
        // 65 位过长
        assertThrows(BizException.class,
                // 用 x 重复 65 次构造超长密码
                () -> controller.changePassword(body("old-pass-1", "x".repeat(65))));
        // 强度校验失败时不能吊销旧凭证
        verify(tokenService, never()).revokeByUser(1L);
    }

    // 新旧密码相同没有意义，应拒绝
    @Test
    @DisplayName("新旧密码相同时拒绝")
    void rejectsSamePassword() {
        // 捕获异常以便断言错误信息
        BizException e = assertThrows(BizException.class,
                // 新密码与旧密码完全一致
                () -> controller.changePassword(body("old-pass-1", "old-pass-1")));
        // 错误信息提示「不能与原密码相同」
        assertTrue(e.getMessage().contains("不能与原密码相同"), e.getMessage());
    }

    // 成功路径：写新哈希 + 吊销旧令牌 + 返回新 token
    @Test
    @DisplayName("修改成功：写入新哈希、吊销旧凭证、返回新 token")
    void changesPasswordAndRotatesToken() {
        // 调用改密
        ApiResponse<?> res = controller.changePassword(body("old-pass-1", "brand-new-pass"));

        // 业务码 0 表示成功
        assertEquals(0, res.getCode());
        // 必须返回数据（含新 token）
        assertNotNull(res.getData());
        // 关闭泛型强制转换的未检查警告
        @SuppressWarnings("unchecked")
        // 把 data 转成 Map 取值
        Map<String, Object> data = (Map<String, Object>) res.getData();
        // 返回的 token 应是令牌服务新签发的那个
        assertEquals("new-token", data.get("token"));
        // 旧凭证被吊销：按 userId 批量失效
        verify(tokenService).revokeByUser(1L);
        // 新哈希必须能校验通过，且与原哈希不同（PBKDF2 每次随机盐）
        // 捕获实际写入的哈希参数，供下面两条断言使用
        ArgumentCaptor<String> captor = ArgumentCaptor.forClass(String.class);
        // 验证 updatePassword 被调用并取出第二个参数（新哈希）
        verify(userDao).updatePassword(org.mockito.ArgumentMatchers.eq(1L), captor.capture());
        // 新哈希能通过生产校验逻辑，证明用的是同一套 PBKDF2 参数
        assertTrue(Passwords.verify("brand-new-pass", captor.getValue()), "新哈希应能校验通过");
        // 新旧哈希不同：PBKDF2 每次随机盐，同一密码两次哈希也不同
        assertTrue(!captor.getValue().equals(oldHash), "新旧哈希不应相同");
    }

    // 未登录不允许改密码
    @Test
    @DisplayName("未登录时不允许改密码")
    void requiresLogin() {
        // 清空登录态，模拟未登录
        AuthContext.clear();
        // 应抛出业务异常（而不是空指针异常）
        assertThrows(BizException.class, () -> controller.changePassword(body("old-pass-1", "new-pass-1")));
    }
}
