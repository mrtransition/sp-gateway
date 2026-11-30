package com.sp.gateway.cache;

import com.sp.gateway.config.SpGatewayProperties;
import com.sp.gateway.metrics.GatewayMetrics;
import com.sp.gateway.plan.BindMode;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * P1-1 缓存失效原子化 + P1-3 单飞。
 *
 * 验收要点：
 * 1. 刷新后旧条目不再被命中（不返回旧签名），但也不会整体清除造成击穿；
 * 2. 计划版本参与键，新版本拿到新实例（配合 CallInstanceCache 的版本键）；
 * 3. 同一 key 的并发未命中只触发一次解析（单飞），不发生查询风暴。
 */
class ExecutionPlanVersionAndSingleFlightTest {

    private static ExecutionPlan plan(String methodName, long version) {
        return new ExecutionPlan("*", "*", methodName, "DSIP", "PKG_ORDER", "SYNC_ORDER",
                BindMode.METADATA, ResultMode.CURSOR, TransactionMode.NONE,
                Collections.emptyList(), false, version);
    }

    private static SpGatewayProperties props() {
        SpGatewayProperties p = new SpGatewayProperties();
        p.setPlanCacheMaxSize(100);
        return p;
    }

    private static CallInstanceCache callCache(SpGatewayProperties props, GatewayMetrics metrics) {
        return new CallInstanceCache(new JdbcTemplate(), mock(DataSource.class), props, metrics);
    }

    private static class CountingResolver extends ExecutionPlanResolver {
        final AtomicInteger calls = new AtomicInteger();
        volatile long sleepMs = 0;

        CountingResolver() {
            super(new JdbcTemplate());
        }

        @Override
        public ExecutionPlan resolve(String clientCode, String methodName) {
            calls.incrementAndGet();
            if (sleepMs > 0) {
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return plan(methodName, 0);
        }
    }

    @Test
    void refreshBumpsVersionInsteadOfClearingCache() {
        CountingResolver resolver = new CountingResolver();
        SpGatewayProperties props = props();
        MeterRegistry registry = new SimpleMeterRegistry();
        GatewayMetrics metrics = new GatewayMetrics(registry);
        ExecutionPlanCache cache = new ExecutionPlanCache(resolver, props, callCache(props, metrics), metrics);

        ExecutionPlan v0 = cache.get("APP_A", "syncOrder");
        assertEquals(1, resolver.calls.get());
        long v0Version = cache.currentVersion("APP_A", "syncOrder");

        cache.invalidate("APP_A", "syncOrder");
        long v1Version = cache.currentVersion("APP_A", "syncOrder");
        assertTrue(v1Version != v0Version, "失效必须切换到新版本");

        // 旧条目仍在缓存（不被粗暴清除），但不再被命中
        assertTrue(cache.rawCacheSize() >= 1, "旧条目应保留到自然淘汰，避免击穿");

        ExecutionPlan v1 = cache.get("APP_A", "syncOrder");
        assertEquals(2, resolver.calls.get(), "刷新后必须重新解析一次");
        assertNotSame(v0, v1, "新版本必须是新的计划对象");
        assertEquals(v1Version, v1.getVersion(), "计划应携带当前版本号");

        // 版本切换计数可观测
        assertEquals(1.0, registry.counter(GatewayMetrics.VERSION_INVALIDATIONS, "method", "syncOrder").count());
    }

    @Test
    void clearStrategyStillAvailableAsRollback() {
        SpGatewayProperties props = props();
        props.setRefreshStrategy("clear");
        CountingResolver resolver = new CountingResolver();
        MeterRegistry registry = new SimpleMeterRegistry();
        GatewayMetrics metrics = new GatewayMetrics(registry);
        ExecutionPlanCache cache = new ExecutionPlanCache(resolver, props, callCache(props, metrics), metrics);

        cache.get("APP_A", "syncOrder");
        assertEquals(1L, cache.rawCacheSize());

        cache.invalidate("APP_A", "syncOrder");
        assertEquals(0L, cache.rawCacheSize(), "clear 策略保持旧的直接清除行为");
    }

    @Test
    void concurrentMissesLoadOnlyOnce() throws Exception {
        CountingResolver resolver = new CountingResolver();
        resolver.sleepMs = 200;   // 放大并发窗口，确保有线程能加入已有加载
        SpGatewayProperties props = props();
        MeterRegistry registry = new SimpleMeterRegistry();
        GatewayMetrics metrics = new GatewayMetrics(registry);
        ExecutionPlanCache cache = new ExecutionPlanCache(resolver, props, callCache(props, metrics), metrics);

        int threads = 16;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger errors = new AtomicInteger();
        try {
            for (int i = 0; i < threads; i++) {
                pool.execute(() -> {
                    try {
                        start.await();
                        cache.get("APP_A", "syncOrder");
                    } catch (Exception e) {
                        errors.incrementAndGet();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(10, TimeUnit.SECONDS), "并发加载未在预期时间内完成");
        } finally {
            pool.shutdownNow();
        }

        assertEquals(0, errors.get(), "并发加载不应抛异常");
        assertEquals(1, resolver.calls.get(),
                "单飞生效：16 个并发未命中只应查库 1 次，实际=" + resolver.calls.get());
        double joins = registry.counter(GatewayMetrics.SINGLE_FLIGHT_JOINS).count();
        assertTrue(joins >= 1, "应有请求加入已有加载，实际 joins=" + joins);
    }

    @Test
    void singleFlightCanBeDisabled() throws Exception {
        CountingResolver resolver = new CountingResolver();
        resolver.sleepMs = 150;
        SpGatewayProperties props = props();
        props.setSingleFlightEnabled(false);
        MeterRegistry registry = new SimpleMeterRegistry();
        GatewayMetrics metrics = new GatewayMetrics(registry);
        ExecutionPlanCache cache = new ExecutionPlanCache(resolver, props, callCache(props, metrics), metrics);

        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        try {
            for (int i = 0; i < threads; i++) {
                pool.execute(() -> {
                    try {
                        start.await();
                        cache.get("APP_A", "syncOrder");
                    } catch (Exception ignored) {
                        // 只关注调用次数
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            done.await(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertTrue(resolver.calls.get() > 1,
                "关闭单飞后并发未命中会各自解析，实际=" + resolver.calls.get());
    }

    @Test
    void staleWhileRevalidateServesOldPlanWhileRebuilding() throws Exception {
        CountingResolver resolver = new CountingResolver();
        SpGatewayProperties props = props();
        props.setStaleWhileRevalidateSeconds(30);
        MeterRegistry registry = new SimpleMeterRegistry();
        GatewayMetrics metrics = new GatewayMetrics(registry);
        ExecutionPlanCache cache = new ExecutionPlanCache(resolver, props, callCache(props, metrics), metrics);

        ExecutionPlan v0 = cache.get("APP_A", "syncOrder");
        cache.invalidate("APP_A", "syncOrder");

        // 版本切换后立刻请求：应返回旧版本而不是阻塞等待
        ExecutionPlan served = cache.get("APP_A", "syncOrder");
        assertEquals(v0.getVersion(), served.getVersion(), "窗口内应先用旧版本服务");
        assertEquals(1.0, registry.counter(GatewayMetrics.STALE_SERVED).count());

        // 后台重建后，下一次请求拿到新版本
        ExecutionPlan fresh = null;
        for (int i = 0; i < 100; i++) {
            Thread.sleep(20);
            ExecutionPlan cur = cache.get("APP_A", "syncOrder");
            if (cur.getVersion() != v0.getVersion()) {
                fresh = cur;
                break;
            }
        }
        assertTrue(fresh != null, "后台重建后应切换到新版本");
        assertEquals(2, resolver.calls.get(), "旧版本 + 新版本各加载一次");
    }
}
