package com.sp.gateway.plan;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 调用方 + 方法名的复合键规则。
 *
 * 重点验证：不同调用方的同名方法得到互不相同的缓存键，
 * 否则会出现"A 用户的配置被 B 用户复用"的静默串数据问题。
 */
class ConfigKeyTest {

    @Test
    void differentClientsSameMethodProduceDifferentKeys() {
        ConfigKey a = ConfigKey.of("APP_A", "syncOrder");
        ConfigKey b = ConfigKey.of("APP_B", "syncOrder");
        assertNotEquals(a.asCacheKey(), b.asCacheKey());
    }

    @Test
    void cacheKeyHasNoConcatenationAmbiguity() {
        // 若用简单拼接，这两组会撞成同一个键
        ConfigKey k1 = ConfigKey.of("A_B", "C");
        ConfigKey k2 = ConfigKey.of("A", "B_C");
        assertNotEquals(k1.asCacheKey(), k2.asCacheKey());
    }

    @Test
    void blankClientFallsBackToDefault() {
        assertEquals(ConfigKey.DEFAULT_CLIENT, ConfigKey.normalizeClient(null));
        assertEquals(ConfigKey.DEFAULT_CLIENT, ConfigKey.normalizeClient(""));
        assertEquals(ConfigKey.DEFAULT_CLIENT, ConfigKey.normalizeClient("   "));
        assertTrue(ConfigKey.of(null, "syncOrder").isDefaultClient());
    }

    @Test
    void clientCodeIsCaseInsensitive() {
        assertEquals(ConfigKey.of("app_a", "m").asCacheKey(), ConfigKey.of("APP_A", "m").asCacheKey());
    }

    @Test
    void fallbackPointsToDefaultClient() {
        ConfigKey key = ConfigKey.of("APP_A", "syncOrder");
        assertEquals(ConfigKey.of("*", "syncOrder").asCacheKey(), key.fallback().asCacheKey());
        assertTrue(key.fallback().isDefaultClient());
    }

    @Test
    void methodNameIsTrimmedAndRequired() {
        assertEquals("syncOrder", ConfigKey.of("A", "  syncOrder  ").getMethodName());
        try {
            ConfigKey.of("A", "  ");
            throw new AssertionError("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // ok
        }
    }
}
