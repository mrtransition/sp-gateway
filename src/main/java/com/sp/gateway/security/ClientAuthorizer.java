package com.sp.gateway.security;

import com.sp.gateway.config.SpGatewayProperties;
import com.sp.gateway.metrics.GatewayMetrics;
import com.sp.gateway.plan.ConfigKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 调用方身份兜底校验（P1-2）。
 *
 * {@code X-Client-Code} 决定使用哪套配置，是隐式授权点。若网关被直接暴露，
 * 攻击者可伪造该头访问其他调用方专属的存储过程。
 *
 * <p>三种模式（{@code sp-gateway.client-auth-mode}）：
 * <ul>
 *   <li>{@code off}（默认）：不校验，适用于部署在上游鉴权网关之后、由网关强制注入请求头。</li>
 *   <li>{@code whitelist}：只接受白名单中的调用方编码 + 配置表里真实存在的调用方编码。</li>
 *   <li>{@code secret}：在 whitelist 基础上，要求请求头携带与调用方匹配的共享密钥。</li>
 * </ul>
 *
 * <p>所有拒绝都会写入独立的审计 logger（{@code AUDIT}），便于接入日志平台做告警。
 *
 * <p>由 {@code ClientAuthConfig} 显式注册为 Bean（需要注入配置表来源）。
 */
public class ClientAuthorizer {

    private static final Logger log = LoggerFactory.getLogger(ClientAuthorizer.class);
    /** 独立审计通道：成功/失败都留痕，便于对接 SIEM。 */
    private static final Logger audit = LoggerFactory.getLogger("SP_GATEWAY_AUDIT");

    private final SpGatewayProperties properties;
    private final GatewayMetrics metrics;
    /** 从配置表读到的已知调用方编码（懒加载，缺失时回退为"不限制"）。 */
    private final Supplier<List<String>> knownClients;

    public ClientAuthorizer(SpGatewayProperties properties, GatewayMetrics metrics) {
        this(properties, metrics, null);
    }

    public ClientAuthorizer(SpGatewayProperties properties, GatewayMetrics metrics,
                            Supplier<List<String>> knownClients) {
        this.properties = properties;
        this.metrics = metrics;
        this.knownClients = knownClients;
    }

    /** 校验结果。 */
    public static final class Result {
        private final boolean allowed;
        private final String reason;

        private Result(boolean allowed, String reason) {
            this.allowed = allowed;
            this.reason = reason;
        }

        static Result allow() {
            return new Result(true, null);
        }

        static Result deny(String reason) {
            return new Result(false, reason);
        }

        public boolean isAllowed() { return allowed; }
        public String getReason() { return reason; }
    }

    /**
     * 校验调用方。
     *
     * @param clientCode 请求头提供的调用方编码（已归一化为大写，可能为 '*')
     * @param secret     请求头提供的共享密钥，可为 null
     * @param methodName 目标方法名（仅用于审计）
     */
    public Result authorize(String clientCode, String secret, String methodName) {
        String mode = properties.resolveClientAuthMode();
        if ("off".equals(mode)) {
            return Result.allow();
        }

        String client = ConfigKey.normalizeClient(clientCode);

        // 公共配置（'*'）不指向任何调用方专属过程，不属于越权面：
        // 但 secret 模式下仍要求带密钥，避免匿名调用绕过统一入口。
        if (!isKnownClient(client)) {
            return reject(client, methodName, "unknown_client");
        }

        if ("secret".equals(mode)) {
            String expected = properties.resolveClientSecret(client);
            if (expected == null) {
                // 白名单里出现但没配密钥：视为配置缺失，拒绝而不是放行
                return reject(client, methodName, "secret_not_configured");
            }
            if (secret == null || secret.isEmpty()) {
                return reject(client, methodName, "secret_missing");
            }
            if (!constantTimeEquals(expected, secret)) {
                return reject(client, methodName, "secret_mismatch");
            }
        }

        audit.info("client-auth ALLOW mode={} client={} method={}", mode, client, methodName);
        return Result.allow();
    }

    private Result reject(String client, String methodName, String reason) {
        metrics.recordClientAuthReject(client, reason);
        // 不记录密钥内容，避免凭据泄漏到日志
        audit.warn("client-auth DENY mode={} client={} method={} reason={}",
                properties.resolveClientAuthMode(), client, methodName, reason);
        return Result.deny(reason);
    }

    /** 调用方是否属于已知集合：显式白名单 ∪ 配置表中出现的 CLIENT_CODE。 */
    private boolean isKnownClient(String client) {
        if (ConfigKey.DEFAULT_CLIENT.equals(client)) {
            return true;
        }
        Set<String> allowed = new LinkedHashSet<>(properties.resolveClientWhitelist());
        if (properties.isClientWhitelistFromConfig() && knownClients != null) {
            try {
                List<String> fromConfig = knownClients.get();
                if (fromConfig != null) {
                    for (String c : fromConfig) {
                        if (c != null && !c.trim().isEmpty()) {
                            allowed.add(ConfigKey.normalizeClient(c));
                        }
                    }
                }
            } catch (RuntimeException e) {
                // 配置表不可用时不能静默放行全部请求，也不能拒绝全部请求：
                // 退化为"只认显式白名单"，并记录告警。
                log.warn("Failed to load known clients for authorization: {}", e.getMessage());
            }
        }
        if (allowed.isEmpty()) {
            // 白名单来源全空：说明没有配置任何约束，按审核意见放行显式声明的调用方
            return Collections.unmodifiableSet(properties.resolveClientWhitelist()).contains(client);
        }
        return allowed.contains(client);
    }

    /** 常量时间比较，避免通过响应时间推断密钥。 */
    private static boolean constantTimeEquals(String expected, String actual) {
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8));
    }
}
