package com.sp.gateway.config;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * P0-3：语句级超时的解析规则。
 *
 * 查找顺序：请求调用方 → 实际命中配置行（含回退到 *） → 全局默认。
 */
class SpGatewayPropertiesTimeoutTest {

    private static Map<String, String> timeouts(String... kv) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            m.put(kv[i], kv[i + 1]);
        }
        return m;
    }

    @Test
    void globalDefaultAppliesWhenNoMethodOverride() {
        SpGatewayProperties p = new SpGatewayProperties();
        p.setQueryTimeoutSeconds(45);
        assertEquals(45, p.resolveQueryTimeoutSeconds("APP_A", "APP_A", "syncOrder"));
    }

    @Test
    void requestedClientOverrideWins() {
        SpGatewayProperties p = new SpGatewayProperties();
        p.setQueryTimeoutSeconds(45);
        p.setMethodQueryTimeouts(timeouts(
                "APP_A.syncOrder", "5",
                "*.syncOrder", "30"));
        assertEquals(5, p.resolveQueryTimeoutSeconds("APP_A", "APP_A", "syncOrder"));
        assertEquals(30, p.resolveQueryTimeoutSeconds("APP_B", "*", "syncOrder"));
    }

    @Test
    void clientCodeIsCaseInsensitiveAndTrimmed() {
        SpGatewayProperties p = new SpGatewayProperties();
        p.setMethodQueryTimeouts(timeouts("app_a.syncOrder", "7"));
        assertEquals(7, p.resolveQueryTimeoutSeconds(" APP_A ", "APP_A", "syncOrder"));
    }

    @Test
    void invalidOverrideFallsBackToGlobalDefault() {
        SpGatewayProperties p = new SpGatewayProperties();
        p.setQueryTimeoutSeconds(20);
        p.setMethodQueryTimeouts(timeouts("APP_A.syncOrder", "not-a-number",
                "APP_B.syncOrder", "0"));
        assertEquals(20, p.resolveQueryTimeoutSeconds("APP_A", "APP_A", "syncOrder"));
        assertEquals(20, p.resolveQueryTimeoutSeconds("APP_B", "APP_B", "syncOrder"));
    }

    @Test
    void zeroMeansNoTimeout() {
        SpGatewayProperties p = new SpGatewayProperties();
        assertEquals(0, p.resolveQueryTimeoutSeconds("APP_A", "APP_A", "syncOrder"));
    }

    @Test
    void callCacheDefaultsAreBounded() {
        SpGatewayProperties p = new SpGatewayProperties();
        assertEquals(2000, p.getPlanCacheMaxSize());
        assertEquals(512, p.getCallCacheMaxSize());
    }
}
