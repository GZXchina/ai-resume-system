package cn.course.airesume.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

@Configuration // 配置类，Spring 启动时加载并应用下面的拦截器规则
public class WebConfig implements WebMvcConfigurer {
    private final AuthInterceptor authInterceptor; // 需要注册的登录/角色拦截器

    // 构造器注入拦截器实例
    public WebConfig(AuthInterceptor authInterceptor) {
        this.authInterceptor = authInterceptor; // 保存引用
    }

    // 注册拦截器并声明生效路径
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(authInterceptor) // 挂上认证拦截器
                .addPathPatterns("/api/**") // 所有接口默认都要校验令牌
                .excludePathPatterns("/api/auth/login", "/api/auth/register"); // 登录与注册本身不能要求已登录，否则无法进入
    }
}
