package com.sp.gateway.security;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 配置台用户与登录会话管理。
 *
 * <p>职责：
 * <ul>
 *   <li>用户表 {@code SP_ADMIN_USER} 的读写（密码只存 PBKDF2 派生值）；</li>
 *   <li>登录校验、失败计数与锁定；</li>
 *   <li>内存会话（token → 用户），供拦截器校验配置台请求。</li>
 * </ul>
 *
 * <p>会话放在进程内存而非数据库：配置台是低频管理操作，重启后重新登录即可，
 * 不必为此维护额外的会话表与清理任务。代价是多实例部署时需粘性会话（见文档）。
 */
@Service
public class AdminUserService {

    private static final Logger log = LoggerFactory.getLogger(AdminUserService.class);
    private static final Logger audit = LoggerFactory.getLogger("SP_GATEWAY_AUDIT");

    /** 连续失败多少次后锁定。 */
    private static final int MAX_FAILS = 5;
    /** 锁定时长（分钟）。 */
    private static final int LOCK_MINUTES = 10;
    /** 会话有效期（毫秒）：8 小时。 */
    private static final long SESSION_TTL_MS = 8L * 60 * 60 * 1000;

    private final JdbcTemplate jdbcTemplate;

    /** token → 会话。 */
    private final Map<String, Session> sessions = new java.util.concurrent.ConcurrentHashMap<>();

    public AdminUserService(@Qualifier("configJdbcTemplate") JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    /** 会话信息。 */
    public static final class Session {
        final String token;
        final String username;
        final String displayName;
        final long loginAt;
        volatile long lastSeenAt;

        Session(String token, String username, String displayName) {
            this.token = token;
            this.username = username;
            this.displayName = displayName;
            this.loginAt = System.currentTimeMillis();
            this.lastSeenAt = this.loginAt;
        }

        public String getToken() { return token; }
        public String getUsername() { return username; }
        public String getDisplayName() { return displayName; }
        public long getLoginAt() { return loginAt; }
    }

    /** 登录结果。 */
    public static final class LoginResult {
        private final Session session;
        private final String error;

        private LoginResult(Session session, String error) {
            this.session = session;
            this.error = error;
        }

        static LoginResult ok(Session s) { return new LoginResult(s, null); }
        static LoginResult fail(String msg) { return new LoginResult(null, msg); }

        /** 供包外调用（如测试、其他模块）构造失败结果。 */
        public static LoginResult failure(String msg) { return new LoginResult(null, msg); }

        public boolean isSuccess() { return session != null; }
        public Session getSession() { return session; }
        public String getError() { return error; }
    }

    /**
     * 首次启动时若无任何用户，创建一个初始管理员。
     *
     * 默认口令只用于让使用者能首次进入配置台；登录后应立即修改。
     * 忘记密码时请按文档「重置 admin 密码」一节处理（配置台重置或 DBA 执行 SQL），
     * 本方法只在用户表为空时生效，不会覆盖已有账号。
     */
    @PostConstruct
    public void ensureDefaultUser() {
        try {
            Long count = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM SP_ADMIN_USER", Long.class);
            if (count != null && count > 0) {
                return;
            }
            String salt = PasswordHasher.newSalt();
            String hash = PasswordHasher.hash("admin", salt, PasswordHasher.DEFAULT_ITERATIONS);
            jdbcTemplate.update(
                    "INSERT INTO SP_ADMIN_USER " +
                    "(ID, USERNAME, DISPLAY_NAME, PWD_HASH, SALT, HASH_ALGO, ITERATIONS, ENABLED) " +
                    "VALUES (SEQ_SP_ADMIN_USER.NEXTVAL, ?, ?, ?, ?, ?, ?, 'Y')",
                    "ADMIN", "管理员", hash, salt, PasswordHasher.ALGORITHM,
                    PasswordHasher.DEFAULT_ITERATIONS);
            log.warn("Created default admin user [ADMIN] with password [admin]. "
                    + "Please change it after first login.");
        } catch (RuntimeException e) {
            // 用户表不存在或库不可达时不影响网关主功能（/api/execute 仍可用）
            log.warn("Skip admin user bootstrap: {}", e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // 登录 / 会话
    // ------------------------------------------------------------------

    /** 校验用户名口令并发起会话。 */
    public LoginResult login(String username, String rawPassword, String clientIp) {
        if (username == null || username.trim().isEmpty() || rawPassword == null || rawPassword.isEmpty()) {
            return LoginResult.fail("请输入用户名和密码");
        }
        String uname = username.trim().toUpperCase(java.util.Locale.ROOT);

        Map<String, Object> row;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT ID, USERNAME, DISPLAY_NAME, PWD_HASH, SALT, ITERATIONS, ENABLED, " +
                    "       FAIL_COUNT, LOCKED_UNTIL FROM SP_ADMIN_USER WHERE USERNAME = ?", uname);
            row = rows.isEmpty() ? null : rows.get(0);
        } catch (RuntimeException e) {
            log.warn("Login failed to read user table: {}", e.getMessage());
            return LoginResult.fail("用户表不可用，请检查数据库配置");
        }

        if (row == null) {
            audit.warn("admin-login DENY user={} ip={} reason=unknown_user", uname, clientIp);
            return LoginResult.fail("用户名或密码错误");
        }
        if (!"Y".equalsIgnoreCase(String.valueOf(row.get("ENABLED")))) {
            audit.warn("admin-login DENY user={} ip={} reason=disabled", uname, clientIp);
            return LoginResult.fail("账号已停用");
        }
        Object lockedUntil = row.get("LOCKED_UNTIL");
        if (lockedUntil instanceof java.sql.Timestamp
                && ((java.sql.Timestamp) lockedUntil).getTime() > System.currentTimeMillis()) {
            audit.warn("admin-login DENY user={} ip={} reason=locked", uname, clientIp);
            return LoginResult.fail("账号已锁定，请稍后再试");
        }

        int iterations = toInt(row.get("ITERATIONS"), PasswordHasher.DEFAULT_ITERATIONS);
        String salt = String.valueOf(row.get("SALT"));
        String expected = String.valueOf(row.get("PWD_HASH"));

        if (!PasswordHasher.matches(rawPassword, salt, iterations, expected)) {
            registerFailure(uname);
            audit.warn("admin-login DENY user={} ip={} reason=bad_password", uname, clientIp);
            return LoginResult.fail("用户名或密码错误");
        }

        // 登录成功：清零失败计数，记录时间
        jdbcTemplate.update(
                "UPDATE SP_ADMIN_USER SET FAIL_COUNT = 0, LOCKED_UNTIL = NULL, LAST_LOGIN_AT = SYSDATE " +
                "WHERE USERNAME = ?", uname);

        Session session = new Session(UUID.randomUUID().toString().replace("-", ""),
                uname, str(row.get("DISPLAY_NAME")));
        sessions.put(session.token, session);
        audit.info("admin-login ALLOW user={} ip={}", uname, clientIp);
        return LoginResult.ok(session);
    }

    private void registerFailure(String username) {
        try {
            jdbcTemplate.update(
                    "UPDATE SP_ADMIN_USER SET FAIL_COUNT = NVL(FAIL_COUNT,0) + 1, " +
                    "  LOCKED_UNTIL = CASE WHEN NVL(FAIL_COUNT,0) + 1 >= ? " +
                    "                      THEN SYSDATE + ?/1440 ELSE LOCKED_UNTIL END " +
                    "WHERE USERNAME = ?", MAX_FAILS, LOCK_MINUTES, username);
        } catch (RuntimeException e) {
            log.warn("Failed to record login failure for {}: {}", username, e.getMessage());
        }
    }

    /** 取有效会话；顺带滑动续期。过期会话返回 null。 */
    public Session resolve(String token) {
        if (token == null || token.isEmpty()) {
            return null;
        }
        Session s = sessions.get(token);
        if (s == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        if (now - s.lastSeenAt > SESSION_TTL_MS) {
            sessions.remove(token);
            return null;
        }
        s.lastSeenAt = now;
        return s;
    }

    public void logout(String token) {
        if (token != null) {
            Session s = sessions.remove(token);
            if (s != null) {
                audit.info("admin-logout user={}", s.username);
            }
        }
    }

    public int activeSessionCount() {
        return sessions.size();
    }

    // ------------------------------------------------------------------
    // 用户维护
    // ------------------------------------------------------------------

    /** 列表（不含敏感字段）。 */
    public List<Map<String, Object>> listUsers() {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT ID, USERNAME, DISPLAY_NAME, ENABLED, FAIL_COUNT, " +
                "       TO_CHAR(LOCKED_UNTIL,'YYYY-MM-DD HH24:MI') AS LOCKED_UNTIL, " +
                "       TO_CHAR(LAST_LOGIN_AT,'YYYY-MM-DD HH24:MI') AS LAST_LOGIN_AT, " +
                "       TO_CHAR(CREATED_AT,'YYYY-MM-DD HH24:MI') AS CREATED_AT " +
                "FROM SP_ADMIN_USER ORDER BY USERNAME");
        return rows;
    }

    /** 新建用户。 */
    public void createUser(String username, String rawPassword, String displayName) {
        validateNewUser(username, rawPassword);
        String uname = username.trim().toUpperCase(java.util.Locale.ROOT);
        Long exists = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM SP_ADMIN_USER WHERE USERNAME = ?", Long.class, uname);
        if (exists != null && exists > 0) {
            throw new IllegalArgumentException("用户名已存在: " + uname);
        }
        String salt = PasswordHasher.newSalt();
        String hash = PasswordHasher.hash(rawPassword, salt, PasswordHasher.DEFAULT_ITERATIONS);
        jdbcTemplate.update(
                "INSERT INTO SP_ADMIN_USER " +
                "(ID, USERNAME, DISPLAY_NAME, PWD_HASH, SALT, HASH_ALGO, ITERATIONS, ENABLED) " +
                "VALUES (SEQ_SP_ADMIN_USER.NEXTVAL, ?, ?, ?, ?, ?, ?, 'Y')",
                uname, displayName, hash, salt, PasswordHasher.ALGORITHM,
                PasswordHasher.DEFAULT_ITERATIONS);
        audit.info("admin-user CREATE user={}", uname);
    }

    /** 重置密码。 */
    public void resetPassword(String username, String rawPassword) {
        if (rawPassword == null || rawPassword.trim().length() < 6) {
            throw new IllegalArgumentException("密码长度至少 6 位");
        }
        String uname = username.trim().toUpperCase(java.util.Locale.ROOT);
        String salt = PasswordHasher.newSalt();
        String hash = PasswordHasher.hash(rawPassword, salt, PasswordHasher.DEFAULT_ITERATIONS);
        int updated = jdbcTemplate.update(
                "UPDATE SP_ADMIN_USER SET PWD_HASH = ?, SALT = ?, HASH_ALGO = ?, ITERATIONS = ?, " +
                "  FAIL_COUNT = 0, LOCKED_UNTIL = NULL, UPDATED_AT = SYSDATE WHERE USERNAME = ?",
                hash, salt, PasswordHasher.ALGORITHM, PasswordHasher.DEFAULT_ITERATIONS, uname);
        if (updated == 0) {
            throw new IllegalArgumentException("用户不存在: " + uname);
        }
        // 改密后强制该用户现有会话失效
        sessions.entrySet().removeIf(e -> uname.equals(e.getValue().username));
        audit.info("admin-user RESET_PASSWORD user={}", uname);
    }

    /** 启用/停用。 */
    public void setEnabled(String username, boolean enabled) {
        String uname = username.trim().toUpperCase(java.util.Locale.ROOT);
        int updated = jdbcTemplate.update(
                "UPDATE SP_ADMIN_USER SET ENABLED = ?, UPDATED_AT = SYSDATE WHERE USERNAME = ?",
                enabled ? "Y" : "N", uname);
        if (updated == 0) {
            throw new IllegalArgumentException("用户不存在: " + uname);
        }
        if (!enabled) {
            sessions.entrySet().removeIf(e -> uname.equals(e.getValue().username));
        }
        audit.info("admin-user {} user={}", enabled ? "ENABLE" : "DISABLE", uname);
    }

    /** 删除用户；禁止删最后一个可用账号，避免把自己锁在门外。 */
    public void deleteUser(String username) {
        String uname = username.trim().toUpperCase(java.util.Locale.ROOT);
        Long enabled = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM SP_ADMIN_USER WHERE ENABLED = 'Y' AND USERNAME <> ?",
                Long.class, uname);
        if (enabled == null || enabled == 0) {
            throw new IllegalArgumentException("不能删除最后一个启用状态的账号");
        }
        int deleted = jdbcTemplate.update("DELETE FROM SP_ADMIN_USER WHERE USERNAME = ?", uname);
        if (deleted == 0) {
            throw new IllegalArgumentException("用户不存在: " + uname);
        }
        sessions.entrySet().removeIf(e -> uname.equals(e.getValue().username));
        audit.info("admin-user DELETE user={}", uname);
    }

    /** 修改自己的密码（需校验旧密码）。 */
    public void changeOwnPassword(String username, String oldPassword, String newPassword) {
        if (newPassword == null || newPassword.trim().length() < 6) {
            throw new IllegalArgumentException("新密码长度至少 6 位");
        }
        String uname = username.trim().toUpperCase(java.util.Locale.ROOT);
        Map<String, Object> row;
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT PWD_HASH, SALT, ITERATIONS FROM SP_ADMIN_USER WHERE USERNAME = ?", uname);
        if (rows.isEmpty()) {
            throw new IllegalArgumentException("用户不存在: " + uname);
        }
        row = rows.get(0);
        boolean ok = PasswordHasher.matches(oldPassword,
                String.valueOf(row.get("SALT")),
                toInt(row.get("ITERATIONS"), PasswordHasher.DEFAULT_ITERATIONS),
                String.valueOf(row.get("PWD_HASH")));
        if (!ok) {
            throw new IllegalArgumentException("原密码不正确");
        }
        resetPassword(uname, newPassword);
    }

    private void validateNewUser(String username, String rawPassword) {
        if (username == null || username.trim().isEmpty()) {
            throw new IllegalArgumentException("用户名不能为空");
        }
        String uname = username.trim();
        if (uname.length() > 64) {
            throw new IllegalArgumentException("用户名长度不能超过 64");
        }
        if (!uname.matches("[A-Za-z0-9_.-]+")) {
            throw new IllegalArgumentException("用户名只能包含字母、数字、下划线、点、连字符");
        }
        if (rawPassword == null || rawPassword.trim().length() < 6) {
            throw new IllegalArgumentException("密码长度至少 6 位");
        }
    }

    private static int toInt(Object v, int def) {
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        try {
            return v == null ? def : Integer.parseInt(String.valueOf(v));
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static String str(Object v) {
        return v == null ? null : String.valueOf(v);
    }
}