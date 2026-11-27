package cn.course.airesume.auth;

import cn.course.airesume.common.ApiResponse;
import cn.course.airesume.common.BizException;
import cn.course.airesume.user.UserDao;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 认证接口：注册 / 登录 / 登出 / 当前用户（FR-USER-01、FR-USER-02）。 */
@RestController // 声明为 REST 控制器，方法返回值直接序列化成 JSON
@RequestMapping("/api/auth") // 本类所有接口统一挂在 /api/auth 前缀下
public class AuthController {
    private final UserDao userDao; // 用户表访问层，负责查账号、插用户、改密码
    private final TokenService tokenService; // 令牌服务，负责签发与吊销登录凭证

    // 构造器注入依赖，便于测试时替换实现
    public AuthController(UserDao userDao, TokenService tokenService) {
        this.userDao = userDao; // 保存用户访问层引用
        this.tokenService = tokenService; // 保存令牌服务引用
    }

    // 注册新账号：校验参数 → 查重 → 写库
    @PostMapping("/register")
    public ApiResponse<?> register(@RequestBody Map<String, String> body) {
        String account = trim(body.get("account")); // 账号去空格，避免「空格账号」绕过校验
        String password = body.get("password"); // 密码原文，不做 trim（两端空格也算密码一部分）
        String name = trim(body.get("name")); // 昵称去空格

        if (name.isEmpty()) throw new BizException("昵称不能为空"); // 昵称必填
        if (name.length() > 50) throw new BizException("昵称不能超过 50 字"); // 昵称长度与库字段长度对齐
        if (account.isEmpty()) throw new BizException("账号不能为空"); // 账号必填
        if (!account.matches("[A-Za-z0-9]{4,20}")) throw new BizException("账号需为 4～20 位字母或数字"); // 限制字符集与长度，避免特殊字符
        if (password == null || password.length() < 6) throw new BizException("密码至少 6 位"); // 弱密码下限
        if (password.length() > 64) throw new BizException("密码不能超过 64 位"); // 防止超长输入拖慢散列计算
        if (userDao.findByAccount(account).isPresent()) throw new BizException("账号已存在"); // 账号唯一性检查

        long id = userDao.insert(account, Passwords.hash(password), name); // 密码只以散列形式落库，不存明文
        if (id < 0) throw new BizException("注册失败，请稍后重试"); // 插入未返回自增主键说明写库失败
        return ApiResponse.ok(Map.of("account", account)); // 只回显账号，不回传任何凭据
    }

    // 登录：校验账号密码 → 校验账号状态 → 签发令牌
    @PostMapping("/login")
    public ApiResponse<?> login(@RequestBody Map<String, String> body) {
        String account = trim(body.get("account")); // 账号去空格
        String password = body.get("password") == null ? "" : body.get("password"); // 缺省转空串，避免后续判空

        var userOpt = userDao.findByAccount(account); // 先按账号查用户（可能不存在）
        String hash = userDao.passwordHashOf(account); // 再单独取密码散列，避免用户对象里携带敏感字段
        // 账号不存在与密码错误统一提示，避免账号枚举（FR-USER-02 异常处理）
        if (userOpt.isEmpty() || hash == null || !Passwords.verify(password, hash)) {
            throw new BizException("账号或密码错误"); // 三种失败情况合并为同一提示
        }
        LoginUser user = userOpt.get(); // 取出用户记录
        if (!"ACTIVE".equals(user.status())) {
            throw new BizException("账号已禁用，请联系管理员"); // 被管理员禁用的账号不允许登录
        }
        String token = tokenService.issue(user.id()); // 签发绑定用户主键的令牌
        return ApiResponse.ok(user.toClient(token)); // 返回用户信息 + 令牌，前端存入本地并在后续请求中携带
    }

    // 登出：吊销请求头里的令牌
    @PostMapping("/logout")
    public ApiResponse<?> logout(@RequestHeader(value = "X-Token", required = false) String token) {
        tokenService.revoke(token); // 令牌可能已过期或缺失，服务层内部做容错处理
        return ApiResponse.ok(Map.of()); // 空对象表示操作成功
    }

    // 查询当前登录用户，供前端刷新页面后恢复会话
    @GetMapping("/me")
    public ApiResponse<?> me() {
        return ApiResponse.ok(AuthContext.require().toClient(null)); // 不返回令牌，避免令牌被重复下发
    }

    /**
     * 修改密码（FR-USER-02 扩展）：校验原密码 → 写入新哈希 → 吊销该用户全部旧凭证 → 返回新 token。
     * 这样其他设备上的登录会立即失效，而当前会话无需重新登录。
     */
    @PostMapping("/password")
    public ApiResponse<?> changePassword(@RequestBody Map<String, String> body) {
        LoginUser me = AuthContext.require(); // 修改密码必须已登录
        String oldPassword = body.get("oldPassword") == null ? "" : body.get("oldPassword"); // 原密码，缺省空串
        String newPassword = body.get("newPassword") == null ? "" : body.get("newPassword"); // 新密码，缺省空串

        if (newPassword.length() < 6) throw new BizException("新密码至少 6 位"); // 新密码强度下限
        if (newPassword.length() > 64) throw new BizException("新密码不能超过 64 位"); // 新密码长度上限
        if (newPassword.equals(oldPassword)) throw new BizException("新密码不能与原密码相同"); // 拒绝无意义的改密

        String hash = userDao.passwordHashOf(me.account()); // 取当前账号的密码散列
        if (hash == null || !Passwords.verify(oldPassword, hash)) {
            throw new BizException("原密码不正确"); // 原密码校验失败即拒绝，防止令牌被盗后直接改密
        }
        if (userDao.updatePassword(me.id(), Passwords.hash(newPassword)) <= 0) {
            throw new BizException("密码修改失败，请稍后重试"); // 影响行数为 0 说明更新未生效
        }
        tokenService.revokeByUser(me.id()); // 先作废该用户所有旧令牌，强制其他设备重新登录
        String token = tokenService.issue(me.id()); // 再为当前会话签发新令牌
        return ApiResponse.ok(Map.of("token", token)); // 下发新令牌，前端替换本地存储后保持登录
    }

    // 把可能为 null 的参数统一转成去空格的字符串，简化上面的判空写法
    private static String trim(String s) { return s == null ? "" : s.trim(); }
}
