package cn.course.airesume.auth;

import java.util.Map;

/** 当前登录用户（由 AuthInterceptor 写入 AuthContext）。 */
// record 自动生成构造器与 id/account/name/role/status 的读取方法，字段分别是主键、账号、昵称、角色、启用状态
public record LoginUser(long id, String account, String name, String role, String status) {
    // 角色字段在库中存英文枚举，这里统一判断是否为管理员
    public boolean isAdmin() { return "ADMIN".equals(role); }

    /** 前端约定的角色值：student / admin */
    // 把库里的 ADMIN/STUDENT 转成前端直接可用的角色字符串，前端据此切换菜单与页面
    public String roleForClient() { return isAdmin() ? "admin" : "student"; }

    // 组装返回给前端的用户信息；token 为空时不下发（如 /api/auth/me 只回用户信息）
    public Map<String, Object> toClient(String token) {
        var m = new java.util.LinkedHashMap<String, Object>(); // 用 LinkedHashMap 保证输出字段顺序稳定，便于调试
        m.put("id", String.valueOf(id)); // 主键转字符串下发，避免前端大整数精度丢失
        m.put("account", account); // 账号，前端用于展示登录身份
        m.put("name", name); // 昵称，页面右上角显示
        m.put("role", roleForClient()); // 归一化后的角色，前端据此判断是否显示管理入口
        if (token != null) m.put("token", token); // 登录成功时带上令牌，后续请求放进 X-Token 头
        return m; // 返回组装好的用户信息
    }
}
