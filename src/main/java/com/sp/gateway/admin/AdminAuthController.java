package com.sp.gateway.admin;

import com.sp.gateway.admin.dto.ApiResponse;
import com.sp.gateway.security.AdminAuthInterceptor;
import com.sp.gateway.security.AdminUserService;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 配置台登录 / 登出 / 当前用户。
 *
 * <p>登录成功后写 HttpOnly Cookie（8 小时），前端无需自行保存令牌；
 * 同时把 token 放在响应体里，方便脚本用 Authorization 头调用。
 */
@RestController
@RequestMapping("/api/admin/auth")
public class AdminAuthController {

    private final AdminUserService userService;

    public AdminAuthController(AdminUserService userService) {
        this.userService = userService;
    }

    @PostMapping("/login")
    public ResponseEntity<ApiResponse<Map<String, Object>>> login(@RequestBody LoginRequest req,
                                                                  HttpServletRequest http) {
        AdminUserService.LoginResult result = userService.login(
                req == null ? null : req.username,
                req == null ? null : req.password,
                clientIp(http));
        if (!result.isSuccess()) {
            return ResponseEntity.status(401).body(new ApiResponse<>("NOT_LOGGED_IN", result.getError(), null));
        }
        AdminUserService.Session s = result.getSession();
        ResponseCookie cookie = ResponseCookie.from(AdminAuthInterceptor.COOKIE_NAME, s.getToken())
                .httpOnly(true)
                .path("/")
                .maxAge(Duration.ofHours(8))
                .sameSite("Lax")
                .build();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("username", s.getUsername());
        data.put("displayName", s.getDisplayName());
        data.put("token", s.getToken());

        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, cookie.toString())
                .body(ApiResponse.ok("登录成功", data));
    }

    @PostMapping("/logout")
    public ResponseEntity<ApiResponse<Map<String, Object>>> logout(HttpServletRequest http) {
        userService.logout(AdminAuthInterceptor.extractToken(http));
        ResponseCookie cookie = ResponseCookie.from(AdminAuthInterceptor.COOKIE_NAME, "")
                .httpOnly(true).path("/").maxAge(Duration.ZERO).build();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("loggedOut", true);
        return ResponseEntity.ok()
                .header(HttpHeaders.SET_COOKIE, cookie.toString())
                .body(ApiResponse.ok("已退出", data));
    }

    /** 当前登录用户；未登录会先被拦截器挡下（401）。 */
    @GetMapping("/me")
    public ApiResponse<Map<String, Object>> me(@RequestAttribute("adminUser") AdminUserService.Session session) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("username", session.getUsername());
        data.put("displayName", session.getDisplayName());
        data.put("loginAt", session.getLoginAt());
        return ApiResponse.ok(data);
    }

    /** 修改自己的密码。 */
    @PostMapping("/change-password")
    public ApiResponse<Map<String, Object>> changePassword(@RequestBody ChangePasswordRequest req,
                                                           @RequestAttribute("adminUser") AdminUserService.Session session) {
        userService.changeOwnPassword(session.getUsername(),
                req == null ? null : req.oldPassword,
                req == null ? null : req.newPassword);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("changed", true);
        return ApiResponse.ok("密码已修改，请重新登录", data);
    }

    private static String clientIp(HttpServletRequest req) {
        if (req == null) {
            return "-";
        }
        String xff = req.getHeader("X-Forwarded-For");
        if (xff != null && !xff.trim().isEmpty()) {
            int comma = xff.indexOf(',');
            return (comma > 0 ? xff.substring(0, comma) : xff).trim();
        }
        return req.getRemoteAddr();
    }

    /** 登录请求体。 */
    public static class LoginRequest {
        public String username;
        public String password;
    }

    /** 改密请求体。 */
    public static class ChangePasswordRequest {
        public String oldPassword;
        public String newPassword;
    }
}