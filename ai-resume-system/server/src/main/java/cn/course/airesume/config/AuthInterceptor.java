package cn.course.airesume.config;

import cn.course.airesume.auth.AuthContext;
import cn.course.airesume.auth.LoginUser;
import cn.course.airesume.auth.TokenService;
import cn.course.airesume.user.UserDao;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

/**
 * 登录与角色拦截器（BR-USER-01/03/04）：
 * - /api/** 受保护（除登录注册外），校验 X-Token；
 * - 账号被禁用 → 立即拒绝并注销凭证；
 * - /api/admin/** 仅管理员可访问。
 * 未登录/越权统一返回 HTTP 401/403 + {code:1,message}，前端据此跳转登录页或提示。
 */
@Component // 注册为组件，由 WebConfig 装配到拦截器链上
public class AuthInterceptor implements HandlerInterceptor {
    private final TokenService tokenService; // 令牌服务：把 X-Token 换回用户主键
    private final UserDao userDao; // 每次请求都查库取最新用户，保证禁用状态即时生效
    private final ObjectMapper objectMapper = new ObjectMapper(); // 用于把拒绝原因手写成 JSON 响应体

    // 构造器注入两个依赖
    public AuthInterceptor(TokenService tokenService, UserDao userDao) {
        this.tokenService = tokenService; // 保存令牌服务
        this.userDao = userDao; // 保存用户访问层
    }

    // 进入控制器之前执行：校验令牌、账号状态与访问权限
    @Override
    public boolean preHandle(HttpServletRequest req, HttpServletResponse res, Object handler) throws Exception {
        String path = req.getRequestURI(); // 当前请求路径，用于判断是否为后台接口
        String token = req.getHeader("X-Token"); // 前端把令牌放在自定义请求头里
        Long userId = tokenService.resolve(token); // 校验令牌并滑动续期，无效返回 null
        if (userId == null) {
            return reject(res, 401, "登录状态已失效，请重新登录"); // 未登录或已过期：401，放行标记返回 false
        }
        var userOpt = userDao.findById(userId); // 令牌有效，但用户可能已被删除
        if (userOpt.isEmpty()) {
            return reject(res, 401, "登录状态已失效，请重新登录"); // 用户不存在：等同未登录
        }
        LoginUser user = userOpt.get(); // 取出最新用户状态
        if (!"ACTIVE".equals(user.status())) {
            tokenService.revoke(token); // 账号已被禁用：顺手吊销当前令牌
            return reject(res, 401, "账号已禁用，请联系管理员"); // 提示禁用原因，前端不再保留会话
        }
        if (path.startsWith("/api/admin/") && !user.isAdmin()) {
            return reject(res, 403, "无权访问该功能"); // 学生访问后台接口：403，区分于未登录的 401
        }
        AuthContext.set(user); // 校验全部通过：把用户放入请求线程上下文，供业务代码直接取用
        return true; // 放行，继续执行控制器
    }

    // 请求处理结束后清理线程上下文，防止线程复用导致身份串号
    @Override
    public void afterCompletion(HttpServletRequest req, HttpServletResponse res, Object handler, Exception ex) {
        AuthContext.clear(); // 无论成功失败都要清理
    }

    // 统一的拒绝逻辑：写状态码与 JSON 响应体，并返回 false 终止后续处理
    private boolean reject(HttpServletResponse res, int status, String message) throws Exception {
        res.setStatus(status); // 设置 401 或 403，前端 axios 层据此区分处理
        res.setContentType("application/json;charset=UTF-8"); // 明确响应类型与编码，避免中文乱码
        res.getWriter().write(objectMapper.writeValueAsString(
                Map.of("code", 1, "message", message))); // 手写统一返回体，与正常接口格式保持一致
        return false; // false 表示拦截，不再调用控制器
    }
}
