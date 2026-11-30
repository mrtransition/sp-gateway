package com.sp.gateway.cache;

import com.sp.gateway.config.SpGatewayProperties;
import com.sp.gateway.metrics.GatewayMetrics;
import com.sp.gateway.plan.BindMode;
import com.sp.gateway.plan.ConfigKey;
import com.sp.gateway.plan.ExecutionPlan;
import com.sp.gateway.plan.ExecutionPlanResolver;
import com.sp.gateway.plan.ResultMode;
import com.sp.gateway.plan.TransactionMode;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * P0-1 / P0-2：执行计划缓存有界化与命中指标。
 *
 * 用可计数的 FakeResolver 替换真实解析器，验证：
 * 1. 命中缓存时不重复解析；
 * 2. 命中/未命中/加载耗时/条目数指标可观测；
 * 3. maximumSize 生效，条目数不超过配置上限。
 */
class ExecutionPlanCacheTest {

    private static ExecutionPlan plan(String clientCode, String methodName) {
        String client = ConfigKey.normalizeClient(clientCode);
        return new ExecutionPlan(client, client, methodName, null, null, "SYNC_ORDER",
                BindMode.METADATA, ResultMode.CURSOR, TransactionMode.NONE,
                Collections.emptyList(), false);
    }

    private static SpGatewayProperties props(long maxSize) {
        SpGatewayProperties p = new SpGatewayProperties();
        p.setPlanCacheMaxSize(maxSize);
        return p;
    }

    private static class CountingResolver extends ExecutionPlanResolver {
        final AtomicInteger calls = new AtomicInteger();

        CountingResolver() {
            super(new JdbcTemplate());
        }

        @Override
        public ExecutionPlan resolve(String clientCode, String methodName) {
            calls.incrementAndGet();
            return plan(clientCode, methodName);
        }
    }

    private static CallInstanceCache callCache(SpGatewayProperties props, GatewayMetrics metrics) {
        return new CallInstanceCache(new JdbcTemplate(), mock(DataSource.class), props, metrics);
    }

    @Test
    void hitDoesNotResolveTwiceAndRecordsMetrics() {
        CountingResolver resolver = new CountingResolver();
        SpGatewayProperties props = props(10);
        MeterRegistry registry = new SimpleMeterRegistry();
        GatewayMetrics metrics = new GatewayMetrics(registry);
        ExecutionPlanCache cache = new ExecutionPlanCache(resolver, props, callCache(props, metrics), metrics);

        ExecutionPlan first = cache.get("APP_A", "syncOrder");
        ExecutionPlan second = cache.get("APP_A", "syncOrder");

        assertSame(first, second);
        assertEquals(1, resolver.calls.get(), "命中缓存后不应重复解析");
        assertEquals(1.0, registry.counter(GatewayMetrics.PLAN_CACHE_HITS).count());
        assertEquals(1.0, registry.counter(GatewayMetrics.PLAN_CACHE_MISSES).count());
        assertEquals(1.0, registry.get(GatewayMetrics.PLAN_LOAD).timer().count());
        assertEquals(1L, cache.estimatedSize());
    }

    @Test
    void maxSizeBoundsCacheEntries() {
        CountingResolver resolver = new CountingResolver();
        SpGatewayProperties props = props(3);
        MeterRegistry registry = new SimpleMeterRegistry();
        GatewayMetrics metrics = new GatewayMetrics(registry);
        ExecutionPlanCache cache = new ExecutionPlanCache(resolver, props, callCache(props, metrics), metrics);

        for (int i = 0; i < 50; i++) {
            cache.get("APP_" + i, "syncOrder");
        }

        // Caffeine 的 maximumSize 依靠维护任务分批收敛：反复触发清理直到稳定或超时
        for (int i = 0; i < 100 && cache.estimatedSize() > 3; i++) {
            cache.cleanUp();
            try {
                Thread.sleep(5);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        assertTrue(cache.estimatedSize() <= 3,
                "缓存条目数必须受 maximumSize 约束，实际=" + cache.estimatedSize());
    }

    @Test
    void planCacheKeySeparatesClientsButInvalidateMethodCleansAllClients() {
        CountingResolver resolver = new CountingResolver();
        SpGatewayProperties props = props(10);
        GatewayMetrics metrics = new GatewayMetrics(new SimpleMeterRegistry());
        ExecutionPlanCache cache = new ExecutionPlanCache(resolver, props, callCache(props, metrics), metrics);

        ExecutionPlan a = cache.get("APP_A", "syncOrder");
        resolver.calls.set(0);
        ExecutionPlan b = cache.get("APP_B", "syncOrder");

        assertEquals(1, resolver.calls.get(), "不同调用方必须各自解析");
        assertEquals(2L, cache.estimatedSize());

        cache.invalidateMethodAcrossClients("syncOrder");

        // P1-1 版本策略：旧条目不会被立刻删掉（避免击穿），但绝不能再被命中。
        // 因此断言"下一次访问必须重新解析"，而不是"缓存条目归零"。
        resolver.calls.set(0);
        cache.get("APP_A", "syncOrder");
        assertEquals(1, resolver.calls.get(),
                "版本切换后旧条目不应再被命中，必须重新解析");
        assertEquals("APP_A", a.getClientCode());
        assertEquals("APP_B", b.getClientCode());
    }
}
