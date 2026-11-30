package com.sp.gateway.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sp.gateway.security.AdminAuthInterceptor;
import com.sp.gateway.security.AdminUserService;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 配置台登录拦截器注册。
 *
 * <p>只拦截配置台相关内容：
 * <ul>
 *   <li>{@code /api/admin/**}：配置读写、导出、用户管理；</li>
 *   <li>{@code /admin/**}：配置台页面（login.html 与 admin.css/js 除外）。</li>
 * </ul>
 * 业务执行接口 {@code /api/execute/**} 与运维端点 {@code /actuator/**} 不受影响。
 */
@Configuration
public class AdminSecurityConfig implements WebMvcConfigurer {

    private final AdminUserService userService;
    private final ObjectMapper objectMapper;

    public AdminSecurityConfig(AdminUserService userService, ObjectMapper objectMapper) {
        this.userService = userService;
        this.objectMapper = objectMapper;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(new AdminAuthInterceptor(userService, objectMapper))
                .addPathPatterns("/api/admin/**", "/admin/**", "/admin")
                // 登录页与静态资源必须放行，否则无法进入登录界面
                .excludePathPatterns(
                        "/admin/login.html",
                        "/admin/admin.css",
                        "/admin/login.js",
                        // 登录页的哈希计算器依赖此文件；不放行会导致 302 跳转、
                        // 页面里 window.SpPbkdf2 为 undefined，功能直接失效
                        "/admin/pbkdf2.js",
                        "/api/admin/auth/login",
                        "/api/admin/auth/captcha"
                );
    }
}