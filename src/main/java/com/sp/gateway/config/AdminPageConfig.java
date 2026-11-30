package com.sp.gateway.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.ViewControllerRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 配置台首页路由。
 *
 * <p>配置台是静态页面（{@code static/admin/index.html}）。Spring Boot 默认会把
 * {@code /admin/} 映射到 {@code index.html}，但当登录拦截器介入后该默认行为不再生效，
 * {@code /admin/} 会直接 404。这里显式注册视图映射：
 * <ul>
 *   <li>{@code /admin} 与 {@code /admin/} → 转发到 {@code /admin/index.html}</li>
 * </ul>
 * 转发目标本身受拦截器保护，因此未登录仍会被重定向到登录页。
 */
@Configuration
public class AdminPageConfig implements WebMvcConfigurer {

    @Override
    public void addViewControllers(ViewControllerRegistry registry) {
        registry.addRedirectViewController("/admin", "/admin/index.html");
        registry.addRedirectViewController("/admin/", "/admin/index.html");
    }
}
