package cn.course.airesume.auth;

import cn.course.airesume.common.BizException;

/** 请求线程内的登录用户上下文。 */
public final class AuthContext {
    // 每个请求线程独立保存一份登录用户，避免多线程并发请求互相覆盖
    private static final ThreadLocal<LoginUser> HOLDER = new ThreadLocal<>();

    // 私有构造：纯静态工具类，禁止外部 new 实例
    private AuthContext() {}

    // 登录成功后由拦截器把当前用户放进本线程的上下文
    public static void set(LoginUser user) { HOLDER.set(user); }

    // 请求结束时清理线程变量，防止线程被复用时残留上一个用户的信息
    public static void clear() { HOLDER.remove(); }

    // 只读获取当前用户，未登录时返回 null（供可不登录的分支自行判断）
    public static LoginUser get() { return HOLDER.get(); }

    /** 要求已登录，否则抛业务异常（前端收到后跳转登录页）。 */
    public static LoginUser require() {
        LoginUser u = HOLDER.get(); // 取出拦截器写入的登录用户
        if (u == null) throw new BizException("登录状态已失效，请重新登录"); // 未登录：直接中断并提示重新登录
        return u; // 已登录：把用户对象交回给业务代码使用
    }

    /** 要求管理员角色（BR-USER-03）。 */
    public static LoginUser requireAdmin() {
        LoginUser u = require(); // 先保证已登录，未登录时会在这一步抛出异常
        if (!u.isAdmin()) throw new BizException("无权访问该功能"); // 角色不是管理员：拒绝访问后台接口
        return u; // 校验通过：返回管理员用户
    }
}
