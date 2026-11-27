package cn.course.airesume;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;

@EnableAsync // 开启异步执行能力，简历解析与分析任务用 @Async 丢到线程池里跑，避免阻塞请求
@SpringBootApplication // 组合注解：自动配置 + 组件扫描 + 配置类识别，扫描范围为本包及其子包
public class ResumeApplication {
    // 程序入口：启动内嵌 Tomcat 与 Spring 容器
    public static void main(String[] args) {
        SpringApplication.run(ResumeApplication.class, args); // 以本类为配置源启动应用，args 可覆盖端口等配置
    }
}
