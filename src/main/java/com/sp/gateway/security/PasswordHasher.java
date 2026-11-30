package com.sp.gateway.security;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.security.spec.InvalidKeySpecException;
import java.util.Base64;

/**
 * 配置台密码哈希（PBKDF2-HMAC-SHA256）。
 *
 * <p>只存派生结果与随机盐，不存明文，也不使用可逆加密。
 * 迭代次数随记录保存在 {@code SP_ADMIN_USER.ITERATIONS}，
 * 将来提高强度时，旧记录仍可按自己的次数校验，无需强制重置。
 *
 * <p>不使用 BCrypt 之类需要额外依赖的算法，是为了保持"仅 Spring Boot 标准依赖"这一约束。
 */
public final class PasswordHasher {

    /** 当前默认算法。 */
    public static final String ALGORITHM = "PBKDF2WithHmacSHA256";
    /** 当前默认迭代次数（越高越慢，120k 在现代机器上约几十毫秒）。 */
    public static final int DEFAULT_ITERATIONS = 120_000;
    private static final int SALT_BYTES = 16;
    private static final int KEY_BITS = 256;

    private static final SecureRandom RANDOM = new SecureRandom();

    private PasswordHasher() {}

    /** 生成 Base64 编码的随机盐。 */
    public static String newSalt() {
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        return Base64.getEncoder().encodeToString(salt);
    }

    /** 用给定盐与迭代次数计算派生密钥（Base64）。 */
    public static String hash(String rawPassword, String base64Salt, int iterations) {
        if (rawPassword == null) {
            throw new IllegalArgumentException("密码不能为空");
        }
        try {
            byte[] salt = Base64.getDecoder().decode(base64Salt);
            PBEKeySpec spec = new PBEKeySpec(rawPassword.toCharArray(), salt, iterations, KEY_BITS);
            SecretKeyFactory factory = SecretKeyFactory.getInstance(ALGORITHM);
            byte[] key = factory.generateSecret(spec).getEncoded();
            spec.clearPassword();
            return Base64.getEncoder().encodeToString(key);
        } catch (NoSuchAlgorithmException | InvalidKeySpecException | IllegalArgumentException e) {
            throw new IllegalStateException("密码哈希计算失败: " + e.getMessage(), e);
        }
    }

    /**
     * 校验密码。
     *
     * @param rawPassword 用户输入
     * @param base64Salt  库里的盐
     * @param iterations  库里的迭代次数
     * @param expected   库里的派生结果（Base64）
     */
    public static boolean matches(String rawPassword, String base64Salt, int iterations, String expected) {
        if (rawPassword == null || base64Salt == null || expected == null || iterations <= 0) {
            return false;
        }
        String actual = hash(rawPassword, base64Salt, iterations);
        // 常量时间比较，避免通过响应时间逐位猜测
        return MessageDigest.isEqual(
                actual.getBytes(java.nio.charset.StandardCharsets.UTF_8),
                expected.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
}