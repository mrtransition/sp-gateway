package com.sp.gateway.security;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 密码哈希：只存不可逆派生值，且同一密码每次盐不同。
 */
class PasswordHasherTest {

    /** 测试用低迭代次数，避免拖慢用例。 */
    private static final int ITER = 1000;

    @Test
    void samePasswordWithSameSaltProducesSameHash() {
        String salt = PasswordHasher.newSalt();
        String h1 = PasswordHasher.hash("s3cret!", salt, ITER);
        String h2 = PasswordHasher.hash("s3cret!", salt, ITER);
        assertEquals(h1, h2, "同盐同密码必须得到相同派生值（否则无法校验）");
    }

    @Test
    void differentSaltProducesDifferentHash() {
        String saltA = PasswordHasher.newSalt();
        String saltB = PasswordHasher.newSalt();
        assertNotEquals(saltA, saltB, "每次生成的盐必须不同");
        assertNotEquals(PasswordHasher.hash("same", saltA, ITER),
                PasswordHasher.hash("same", saltB, ITER));
    }

    @Test
    void hashIsNotThePlaintext() {
        String salt = PasswordHasher.newSalt();
        String hash = PasswordHasher.hash("admin", salt, ITER);
        assertFalse(hash.contains("admin"), "派生值不得包含明文：" + hash);
        assertFalse(hash.equalsIgnoreCase("admin"));
    }

    @Test
    void matchesAcceptsCorrectPassword() {
        String salt = PasswordHasher.newSalt();
        String hash = PasswordHasher.hash("pass1234", salt, ITER);
        assertTrue(PasswordHasher.matches("pass1234", salt, ITER, hash));
    }

    @Test
    void matchesRejectsWrongPassword() {
        String salt = PasswordHasher.newSalt();
        String hash = PasswordHasher.hash("pass1234", salt, ITER);
        assertFalse(PasswordHasher.matches("pass1235", salt, ITER, hash));
        assertFalse(PasswordHasher.matches("", salt, ITER, hash));
        assertFalse(PasswordHasher.matches(null, salt, ITER, hash));
    }

    @Test
    void matchesRejectsTamperedHash() {
        String salt = PasswordHasher.newSalt();
        assertFalse(PasswordHasher.matches("pass1234", salt, ITER, "AAAA"));
    }

    @Test
    void matchesFailsSafelyOnInvalidInputs() {
        assertFalse(PasswordHasher.matches("x", null, ITER, "h"));
        assertFalse(PasswordHasher.matches("x", "c2FsdA==", 0, "h"));
        assertFalse(PasswordHasher.matches("x", "c2FsdA==", ITER, null));
    }

    @Test
    void iterationsAffectResult() {
        // 迭代次数随记录保存，改算法强度后旧记录仍能按自己的次数校验
        String salt = PasswordHasher.newSalt();
        String h1000 = PasswordHasher.hash("abc123", salt, 1000);
        String h2000 = PasswordHasher.hash("abc123", salt, 2000);
        assertNotEquals(h1000, h2000);
        assertTrue(PasswordHasher.matches("abc123", salt, 1000, h1000));
        assertTrue(PasswordHasher.matches("abc123", salt, 2000, h2000));
    }

    @Test
    void invalidSaltLengthGivesReadableError() {
        // 手工输入少打一个 '=' 是最常见的手误，必须给出可读原因而非 JDK 内部异常
        IllegalArgumentException ex = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalArgumentException.class,
                () -> PasswordHasher.hash("abc123", "mGu7Kwm8pUBqPwZOcpnOw=", ITER));
        org.junit.jupiter.api.Assertions.assertTrue(
                ex.getMessage().contains("4 的倍数"), ex.getMessage());
    }

    @Test
    void invalidSaltMakesLoginFailRatherThanThrow() {
        // 库里盐损坏时应判为"密码不对"，而不是让登录接口 500
        assertFalse(PasswordHasher.matches("abc123", "broken!", ITER, "whatever"));
        assertFalse(PasswordHasher.matches("abc123", "", ITER, "whatever"));
    }

    @Test
    void randomSaltIsAlwaysValidBase64() {
        for (int i = 0; i < 50; i++) {
            String salt = PasswordHasher.newSalt();
            org.junit.jupiter.api.Assertions.assertEquals(0, salt.length() % 4,
                    "盐长度必须是 4 的倍数：" + salt);
            String hash = PasswordHasher.hash("x", salt, ITER);
            assertTrue(PasswordHasher.matches("x", salt, ITER, hash), salt);
        }
    }
}