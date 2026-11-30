package com.sp.gateway.security;

import com.sp.gateway.config.SpGatewayProperties;
import com.sp.gateway.metrics.GatewayMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P1-2 调用方身份兜底校验。
 *
 * 验收：伪造 X-Client-Code 的请求在未授权时被拒绝，并记录审计（由 COUNTER 指标断言）。
 */
class ClientAuthorizerTest {

    private static SpGatewayProperties props(String mode) {
        SpGatewayProperties p = new SpGatewayProperties();
        p.setClientAuthMode(mode);
        return p;
    }

    private static SimpleMeterRegistry registry() {
        return new SimpleMeterRegistry();
    }

    private static double rejects(SimpleMeterRegistry r, String client, String reason) {
        return r.counter(GatewayMetrics.CLIENT_AUTH_REJECTS, "client", client, "reason", reason).count();
    }

    @Test
    void offModeAllowsEverythingForBackwardCompatibility() {
        SimpleMeterRegistry r = registry();
        ClientAuthorizer authorizer = new ClientAuthorizer(props("off"), new GatewayMetrics(r));

        assertTrue(authorizer.authorize("ANYTHING", null, "syncOrder").isAllowed());
        assertEquals(0.0, r.counter(GatewayMetrics.CLIENT_AUTH_REJECTS).count());
    }

    @Test
    void whitelistRejectsUnknownClientAndRecordsAudit() {
        SimpleMeterRegistry r = registry();
        SpGatewayProperties p = props("whitelist");
        p.setClientWhitelist(Collections.singletonList("APP_A"));
        ClientAuthorizer authorizer = new ClientAuthorizer(p, new GatewayMetrics(r));

        assertTrue(authorizer.authorize("APP_A", null, "syncOrder").isAllowed());

        ClientAuthorizer.Result denied = authorizer.authorize("FAKE_CLIENT", null, "syncOrder");
        assertFalse(denied.isAllowed());
        assertEquals("unknown_client", denied.getReason());
        assertEquals(1.0, rejects(r, "FAKE_CLIENT", "unknown_client"));
    }

    @Test
    void whitelistAcceptsClientsKnownFromConfigTable() {
        SimpleMeterRegistry r = registry();
        SpGatewayProperties p = props("whitelist");
        p.setClientWhitelist(Collections.<String>emptyList());
        List<String> known = Arrays.asList("*", "APP_B", "app_c");
        ClientAuthorizer authorizer = new ClientAuthorizer(p, new GatewayMetrics(r), () -> known);

        assertTrue(authorizer.authorize("APP_B", null, "m").isAllowed());
        // 大小写归一：配置里是小写 app_c，请求头大写也应放行
        assertTrue(authorizer.authorize("APP_C", null, "m").isAllowed());
        // 公共配置不属于越权面
        assertTrue(authorizer.authorize("*", null, "m").isAllowed());
        assertFalse(authorizer.authorize("APP_X", null, "m").isAllowed());
    }

    @Test
    void configTableFailureFallsBackToExplicitWhitelistOnly() {
        SimpleMeterRegistry r = registry();
        SpGatewayProperties p = props("whitelist");
        p.setClientWhitelist(Collections.singletonList("APP_A"));
        ClientAuthorizer authorizer = new ClientAuthorizer(p, new GatewayMetrics(r), () -> {
            throw new IllegalStateException("db down");
        });

        // 不能因为库抖动就放行任意调用方
        assertFalse(authorizer.authorize("APP_RANDOM", null, "m").isAllowed());
        assertTrue(authorizer.authorize("APP_A", null, "m").isAllowed());
    }

    @Test
    void secretModeRequiresMatchingSecret() {
        SimpleMeterRegistry r = registry();
        SpGatewayProperties p = props("secret");
        p.setClientWhitelist(Arrays.asList("APP_A", "APP_B"));
        Map<String, String> secrets = new LinkedHashMap<>();
        secrets.put("APP_A", "s3cr3t");
        secrets.put("APP_B", "other");
        p.setClientSecrets(secrets);
        ClientAuthorizer authorizer = new ClientAuthorizer(p, new GatewayMetrics(r));

        assertTrue(authorizer.authorize("APP_A", "s3cr3t", "m").isAllowed());

        assertEquals("secret_missing",
                authorizer.authorize("APP_A", null, "m").getReason());
        assertEquals("secret_mismatch",
                authorizer.authorize("APP_A", "wrong", "m").getReason());
        assertEquals(1.0, rejects(r, "APP_A", "secret_missing"));
        assertEquals(1.0, rejects(r, "APP_A", "secret_mismatch"));
    }

    @Test
    void secretModeRejectsWhitelistedClientWithoutConfiguredSecret() {
        SimpleMeterRegistry r = registry();
        SpGatewayProperties p = props("secret");
        p.setClientWhitelist(Arrays.asList("APP_A", "APP_NO_SECRET"));
        p.setClientSecrets(Collections.singletonMap("APP_A", "s3cr3t"));
        ClientAuthorizer authorizer = new ClientAuthorizer(p, new GatewayMetrics(r));

        // 白名单里有但没配密钥：不能靠空密钥蒙混过关
        assertEquals("secret_not_configured",
                authorizer.authorize("APP_NO_SECRET", "", "m").getReason());
    }

    @Test
    void unknownModeFallsBackToOffInsteadOfRejectingAll() {
        SimpleMeterRegistry r = registry();
        ClientAuthorizer authorizer = new ClientAuthorizer(props("typo-mode"), new GatewayMetrics(r));
        assertTrue(authorizer.authorize("ANY", null, "m").isAllowed(),
                "配置笔误不应导致全部请求被拒绝");
    }

    @Test
    void clientCodeComparisonIsCaseInsensitive() {
        SimpleMeterRegistry r = registry();
        SpGatewayProperties p = props("secret");
        p.setClientWhitelist(Collections.singletonList("app_a"));
        p.setClientSecrets(Collections.singletonMap("app_a", "k"));
        ClientAuthorizer authorizer = new ClientAuthorizer(p, new GatewayMetrics(r));

        assertTrue(authorizer.authorize("APP_A", "k", "m").isAllowed());
    }
}
