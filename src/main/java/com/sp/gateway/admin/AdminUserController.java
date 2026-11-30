package com.sp.gateway.admin;

import com.sp.gateway.admin.dto.ApiResponse;
import com.sp.gateway.security.AdminUserService;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 配置台用户管理（受登录拦截器保护）。
 *
 * 用户表 {@code SP_ADMIN_USER} 只存 PBKDF2 派生值，接口从不返回哈希与盐。
 */
@RestController
@RequestMapping("/api/admin/users")
public class AdminUserController {

    private final AdminUserService userService;

    public AdminUserController(AdminUserService userService) {
        this.userService = userService;
    }

    @GetMapping
    public ApiResponse<List<Map<String, Object>>> list() {
        return ApiResponse.ok(userService.listUsers());
    }

    @PostMapping
    public ApiResponse<Map<String, Object>> create(@RequestBody UserRequest req) {
        userService.createUser(req == null ? null : req.username,
                req == null ? null : req.password,
                req == null ? null : req.displayName);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("username", req.username == null ? null : req.username.trim().toUpperCase());
        data.put("created", true);
        return ApiResponse.ok("用户已创建", data);
    }

    @PostMapping("/{username}/password")
    public ApiResponse<Map<String, Object>> resetPassword(@PathVariable String username,
                                                          @RequestBody UserRequest req) {
        userService.resetPassword(username, req == null ? null : req.password);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("username", username);
        data.put("reset", true);
        return ApiResponse.ok("密码已重置", data);
    }

    @PostMapping("/{username}/enabled")
    public ApiResponse<Map<String, Object>> toggle(@PathVariable String username,
                                                    @RequestBody UserRequest req) {
        boolean enabled = req == null || req.enabled == null || req.enabled;
        userService.setEnabled(username, enabled);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("username", username);
        data.put("enabled", enabled);
        return ApiResponse.ok(enabled ? "已启用" : "已停用", data);
    }

    @DeleteMapping("/{username}")
    public ApiResponse<Map<String, Object>> delete(@PathVariable String username) {
        userService.deleteUser(username);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("username", username);
        data.put("deleted", true);
        return ApiResponse.ok("用户已删除", data);
    }

    /** 用户请求体（新建 / 改密 / 启停共用）。 */
    public static class UserRequest {
        public String username;
        public String password;
        public String displayName;
        public Boolean enabled;
    }
}