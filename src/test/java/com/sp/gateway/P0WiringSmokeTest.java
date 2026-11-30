package com.sp.gateway;

import com.sp.gateway.cache.CallInstanceCache;
import com.sp.gateway.cache.ExecutionPlanCache;
import com.sp.gateway.config.SpGatewayProperties;
import com.sp.gateway.executor.ProcedureExecutor;
import com.sp.gateway.metrics.GatewayMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.test.context.TestPropertySource;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * P0 装配冒烟测试：确认 P0-1（Caffeine）/ P0-2（Micrometer + Prometheus）/ P0-3（超时模板）
 * 依赖都能在真实 Spring 上下文中完成注入，且不因缺少 Oracle 连接而启动失败。
 *
 * 同时校验 Prometheus 抓取文本中确实出现 P0-2 要求的指标名，
 * 保证"指标已暴露"是可验证事实，而不是只注册了 Meter。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "sp-gateway.plan-cache-max-size=50",
        "sp-gateway.call-cache-max-size=20",
        "sp-gateway.call-cache-expire-seconds=60",
        "sp-gateway.query-timeout-seconds=30",
        "sp-gateway.method-query-timeouts[*.syncOrder]=10"
})
class P0WiringSmokeTest {

    @TestConfiguration
    static class StubDataSourceConfig {
        /** 不连数据库的占位 DataSource：上下文装配阶段不需要真实连接。 */
        @Bean
        @Primary
        DataSource dataSource() {
            return new AbstractDataSource() {
                @Override
                public Connection getConnection() throws SQLException {
                    throw new SQLException("stub datasource: no real connection in smoke test");
                }

                @Override
                public Connection getConnection(String username, String password) throws SQLException {
                    throw new SQLException("stub datasource: no real connection in smoke test");
                }
            };
        }
    }

    @Autowired
    private ExecutionPlanCache planCache;
    @Autowired
    private CallInstanceCache callCache;
    @Autowired
    private ProcedureExecutor executor;
    @Autowired
    private SpGatewayProperties properties;
    @Autowired
    private MeterRegistry meterRegistry;
    @Autowired
    private PrometheusMeterRegistry prometheusMeterRegistry;

    @Test
    void p0BeansAreWired() {
        assertNotNull(planCache);
        assertNotNull(callCache);
        assertNotNull(executor);
        assertNotNull(meterRegistry);
        assertNotNull(prometheusMeterRegistry, "P0-2 需要 micrometer-registry-prometheus 自动装配");

        assertNotNull(meterRegistry.find(GatewayMetrics.PLAN_CACHE_SIZE).gauge());
        assertNotNull(meterRegistry.find(GatewayMetrics.CALL_CACHE_SIZE).gauge());

        assertEquals(10, properties.resolveQueryTimeoutSeconds("APP_A", "*", "syncOrder"));
        assertEquals(30, properties.resolveQueryTimeoutSeconds("APP_A", "APP_A", "otherMethod"));
    }

    @Test
    void prometheusScrapeExposesP0MetricNames() {
        // 直接驱动指标组件，避免依赖真实数据库
        GatewayMetrics metrics = new GatewayMetrics(meterRegistry);
        metrics.recordPlanCacheHit();
        metrics.recordPlanCacheMiss();
        metrics.recordPlanLoad(1_000_000L);
        metrics.recordExecutionTimeout("syncOrder");

        String scrape = prometheusMeterRegistry.scrape();
        assertTrue(scrape.contains("sp_gateway_plan_cache_hits_total"), scrape);
        assertTrue(scrape.contains("sp_gateway_plan_cache_misses_total"), scrape);
        assertTrue(scrape.contains("sp_gateway_plan_load_seconds"), scrape);
        assertTrue(scrape.contains("sp_gateway_call_cache_size"), scrape);
        assertTrue(scrape.contains("sp_gateway_plan_cache_size"), scrape);
        assertTrue(scrape.contains("sp_gateway_execution_timeouts_total"), scrape);
        // 超时指标带方法维度标签
        assertTrue(scrape.contains("method=\"syncOrder\""), scrape);
    }
}
