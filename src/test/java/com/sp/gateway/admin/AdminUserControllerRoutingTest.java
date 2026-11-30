package com.sp.gateway.admin;

import com.sp.gateway.admin.dto.ApiResponse;
import com.sp.gateway.security.AdminUserService;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.hamcrest.Matchers.is;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 用户管理接口的路由契约。
 *
 * 背景：前端请求函数默认拼 {@code /api/admin/config} 前缀，导致用户管理被请求成
 * {@code /api/admin/config/users} 而 404。这里按"前端实际会用的路径"逐个断言，
 * 一旦有人改动 Controller 的 {@code @RequestMapping}，测试会立刻失败。
 */
class AdminUserControllerRoutingTest {

    private static MockMvc mvc(AdminUserService svc) {
        return MockMvcBuilders.standaloneSetup(new AdminUserController(svc)).build();
    }

    @Test
    void listUsersIsServedAtApiAdminUsers() throws Exception {
        AdminUserService svc = mock(AdminUserService.class);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("USERNAME", "ADMIN");
        row.put("ENABLED", "Y");
        when(svc.listUsers()).thenReturn(Collections.singletonList(row));

        mvc(svc).perform(get("/api/admin/users"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is("OK")))
                .andExpect(jsonPath("$.data[0].USERNAME", is("ADMIN")));
    }

    @Test
    void createUserIsServedAtApiAdminUsers() throws Exception {
        AdminUserService svc = mock(AdminUserService.class);
        mvc(svc).perform(post("/api/admin/users")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"app_admin\",\"password\":\"secret1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code", is("OK")));

        verify(svc).createUser(anyString(), anyString(), any());
    }

    @Test
    void resetPasswordRoute() throws Exception {
        AdminUserService svc = mock(AdminUserService.class);
        mvc(svc).perform(post("/api/admin/users/APP_ADMIN/password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"password\":\"secret1\"}"))
                .andExpect(status().isOk());
        verify(svc).resetPassword("APP_ADMIN", "secret1");
    }

    @Test
    void toggleRoute() throws Exception {
        AdminUserService svc = mock(AdminUserService.class);
        mvc(svc).perform(post("/api/admin/users/APP_ADMIN/enabled")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled", is(false)));
        verify(svc).setEnabled("APP_ADMIN", false);
    }

    @Test
    void deleteRoute() throws Exception {
        AdminUserService svc = mock(AdminUserService.class);
        mvc(svc).perform(delete("/api/admin/users/APP_ADMIN"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.deleted", is(true)));
        verify(svc).deleteUser("APP_ADMIN");
    }

    @Test
    void loginRouteIsUnderAuthNotConfig() throws Exception {
        AdminUserService svc = mock(AdminUserService.class);
        when(svc.login(anyString(), anyString(), any()))
                .thenReturn(AdminUserService.LoginResult.failure("用户名或密码错误"));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new AdminAuthController(svc)).build();

        // 认证接口在 /api/admin/auth/**，与配置前缀 /api/admin/config 平级
        mvc.perform(post("/api/admin/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"admin\",\"password\":\"x\"}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code", is("NOT_LOGGED_IN")));
    }

    @Test
    void apiResponseShapeIsStable() {
        // 前端按 {code,message,data} 解析，字段名不能漂移
        ApiResponse<Map<String, Object>> resp = ApiResponse.ok("msg", Collections.emptyMap());
        org.junit.jupiter.api.Assertions.assertEquals("OK", resp.getCode());
        org.junit.jupiter.api.Assertions.assertEquals("msg", resp.getMessage());
        org.junit.jupiter.api.Assertions.assertNotNull(resp.getData());
    }
}