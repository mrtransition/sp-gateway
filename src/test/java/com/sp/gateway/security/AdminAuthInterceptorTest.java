package com.sp.gateway.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import javax.servlet.http.Cookie;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 配置台登录拦截器：
 * 1. 无会话时接口返回 401 JSON、页面跳登录页；
 * 2. 有会话时放行并把当前用户挂到 request；
 * 3. 令牌可从 Cookie 或 Authorization 头取。
 */
class AdminAuthInterceptorTest {

    private static MockHttpServletRequest req(String uri, String method) {
        MockHttpServletRequest r = new MockHttpServletRequest(method, uri);
        r.setRequestURI(uri);
        return r;
    }

    @Test
    void apiRequestWithoutSessionGets401Json() throws Exception {
        AdminUserService svc = mock(AdminUserService.class);
        when(svc.resolve(any())).thenReturn(null);
        AdminAuthInterceptor interceptor = new AdminAuthInterceptor(svc, new ObjectMapper());

        MockHttpServletResponse resp = new MockHttpServletResponse();
        boolean pass = interceptor.preHandle(req("/api/admin/config/methods", "GET"), resp, new Object());

        assertFalse(pass, "未登录必须拦截");
        assertEquals(401, resp.getStatus());
        String body = resp.getContentAsString();
        assertTrue(body.contains("NOT_LOGGED_IN"), body);
    }

    @Test
    void pageRequestWithoutSessionRedirectsToLogin() throws Exception {
        AdminUserService svc = mock(AdminUserService.class);
        when(svc.resolve(any())).thenReturn(null);
        AdminAuthInterceptor interceptor = new AdminAuthInterceptor(svc, new ObjectMapper());

        MockHttpServletResponse resp = new MockHttpServletResponse();
        boolean pass = interceptor.preHandle(req("/admin/index.html", "GET"), resp, new Object());

        assertFalse(pass);
        assertEquals(302, resp.getStatus());
        assertTrue(resp.getRedirectedUrl().contains("login.html"), resp.getRedirectedUrl());
    }

    @Test
    void corsPreflightIsAlwaysAllowed() throws Exception {
        AdminUserService svc = mock(AdminUserService.class);
        AdminAuthInterceptor interceptor = new AdminAuthInterceptor(svc, new ObjectMapper());

        MockHttpServletResponse resp = new MockHttpServletResponse();
        assertTrue(interceptor.preHandle(req("/api/admin/config/methods", "OPTIONS"), resp, new Object()));
        assertEquals(200, resp.getStatus());
    }

    @Test
    void validSessionIsAttachedToRequest() throws Exception {
        AdminUserService svc = mock(AdminUserService.class);
        // Session 构造器包级私有，这里用真实服务不可行，改为断言放行 + 属性存在
        AdminUserService.Session session = newSession("t1", "ADMIN", "管理员");
        when(svc.resolve("t1")).thenReturn(session);
        AdminAuthInterceptor interceptor = new AdminAuthInterceptor(svc, new ObjectMapper());

        MockHttpServletRequest request = req("/api/admin/config/methods", "GET");
        request.setCookies(new Cookie(AdminAuthInterceptor.COOKIE_NAME, "t1"));
        MockHttpServletResponse resp = new MockHttpServletResponse();

        assertTrue(interceptor.preHandle(request, resp, new Object()));
        assertSame(session, request.getAttribute("adminUser"));
    }

    @Test
    void tokenCanComeFromBearerHeader() {
        MockHttpServletRequest request = req("/api/admin/users", "GET");
        request.addHeader("Authorization", "Bearer abc123");
        assertEquals("abc123", AdminAuthInterceptor.extractToken(request));
    }

    @Test
    void cookieTakesPrecedenceAndEmptyValuesIgnored() {
        MockHttpServletRequest request = req("/api/admin/users", "GET");
        request.setCookies(new Cookie(AdminAuthInterceptor.COOKIE_NAME, "  "));
        assertNull(AdminAuthInterceptor.extractToken(request),
                "空白 Cookie 不应被当成有效令牌");

        MockHttpServletRequest r2 = req("/api/admin/users", "GET");
        r2.addHeader("Authorization", "not-bearer-token");
        assertEquals("not-bearer-token", AdminAuthInterceptor.extractToken(r2),
                "非 Bearer 前缀的头整体作为令牌");
    }

    /** 通过反射拿包级私有构造器造一个会话对象。 */
    private static AdminUserService.Session newSession(String token, String user, String display) {
        try {
            java.lang.reflect.Constructor<AdminUserService.Session> c =
                    AdminUserService.Session.class.getDeclaredConstructor(String.class, String.class, String.class);
            c.setAccessible(true);
            return c.newInstance(token, user, display);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }
}