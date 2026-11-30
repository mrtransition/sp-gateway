package com.sp.gateway.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.Cookie;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 配置台登录拦截器。
 *
 * <p>保护范围：{@code /api/admin/**}（配置读写、导出、用户管理）与配置台页面本身。
 * 不保护 {@code /api/execute/**}（这是给业务系统调用的，走 X-Client-Code 与
 * client-auth-mode 那套机制）与 {@code /actuator/**}（运维端点）。
 *
 * <p>凭证用 HttpOnly Cookie 承载，避免令牌暴露在 URL/JS 可读位置；
 * 同时兼容 {@code Authorization: Bearer} 头，方便脚本/CLI 调用。
 */
public class AdminAuthInterceptor implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(AdminAuthInterceptor.class);

    public static final String COOKIE_NAME = "SP_ADMIN_TOKEN";
    public static final String HEADER_NAME = "Authorization";

    private final AdminUserService userService;
    private final ObjectMapper objectMapper;

    public AdminAuthInterceptor(AdminUserService userService, ObjectMapper objectMapper) {
        this.userService = userService;
        this.objectMapper = objectMapper;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        // CORS 预检不校验
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }
        String token = extractToken(request);
        AdminUserService.Session session = userService.resolve(token);
        if (session != null) {
            request.setAttribute("adminUser", session);
            return true;
        }
        reject(request, response);
        return false;
    }

    /** 从 Cookie 或 Authorization 头提取令牌。 */
    public static String extractToken(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie c : cookies) {
                if (COOKIE_NAME.equals(c.getName()) && c.getValue() != null
                        && !c.getValue().trim().isEmpty()) {
                    return c.getValue().trim();
                }
            }
        }
        String auth = request.getHeader(HEADER_NAME);
        if (auth != null) {
            String v = auth.trim();
            if (v.regionMatches(true, 0, "Bearer ", 0, 7)) {
                v = v.substring(7).trim();
            }
            if (!v.isEmpty()) {
                return v;
            }
        }
        return null;
    }

    private void reject(HttpServletRequest request, HttpServletResponse response) throws Exception {
        String uri = request.getRequestURI();
        // 页面请求跳登录页；接口请求返回 401 JSON，前端据此跳转
        boolean apiRequest = uri.startsWith("/api/");
        if (apiRequest) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json;charset=UTF-8");
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("code", "NOT_LOGGED_IN");
            body.put("message", "未登录或会话已过期，请重新登录");
            response.getWriter().write(objectMapper.writeValueAsString(body));
        } else {
            log.debug("Redirect unauthenticated page request {} to login", uri);
            response.sendRedirect("/admin/login.html");
        }
    }
}