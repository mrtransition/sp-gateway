package com.sp.gateway.config;

import com.sp.gateway.metrics.GatewayMetrics;
import com.sp.gateway.security.ClientAuthorizer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.Collections;
import java.util.List;

/**
 * 调用方校验装配（P1-2）。
 *
 * 把"配置表里出现过的调用方编码"作为已知调用方来源注入 {@link ClientAuthorizer}：
 * 这样只需在 {@code SP_METHOD_CONFIG} 里建过配置的调用方可以被访问，
 * 未在库中出现过的编码一律拒绝，防止随意伪造。
 *
 * 查询带短时缓存，避免每个请求都查一次配置表。
 */
@Configuration
public class ClientAuthConfig {

    private static final Logger log = LoggerFactory.getLogger(ClientAuthConfig.class);
    private static final long CACHE_TTL_MS = 30_000L;

    @Bean
    public ClientAuthorizer clientAuthorizer(SpGatewayProperties properties,
                                             GatewayMetrics metrics,
                                             @Qualifier("configJdbcTemplate") JdbcTemplate configJdbcTemplate) {
        final CachedClients cached = new CachedClients(configJdbcTemplate);
        ClientAuthorizer authorizer = new ClientAuthorizer(properties, metrics, cached::get);
        log.info("Client authorization mode = {}", properties.resolveClientAuthMode());
        return authorizer;
    }

    /** 已知调用方编码的短时缓存（30 秒），并为每次访问做异常隔离。 */
    static final class CachedClients {
        private final JdbcTemplate jdbcTemplate;
        private volatile List<String> cache = Collections.emptyList();
        private volatile long loadedAt = 0L;

        CachedClients(JdbcTemplate jdbcTemplate) {
            this.jdbcTemplate = jdbcTemplate;
        }

        List<String> get() {
            long now = System.currentTimeMillis();
            if (now - loadedAt < CACHE_TTL_MS) {
                return cache;
            }
            synchronized (this) {
                if (now - loadedAt < CACHE_TTL_MS) {
                    return cache;
                }
                try {
                    cache = jdbcTemplate.queryForList(
                            "SELECT DISTINCT CLIENT_CODE FROM SP_METHOD_CONFIG", String.class);
                } catch (RuntimeException e) {
                    // 保留上一次成功的快照，避免库抖动导致鉴权行为突变
                    log.warn("Failed to refresh known client list: {}", e.getMessage());
                }
                loadedAt = System.currentTimeMillis();
                return cache;
            }
        }
    }
}
