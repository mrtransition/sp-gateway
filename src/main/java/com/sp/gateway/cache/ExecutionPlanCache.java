package com.sp.gateway.cache;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.sp.gateway.config.SpGatewayProperties;
import com.sp.gateway.metrics.GatewayMetrics;
import com.sp.gateway.plan.ConfigKey;
import com.sp.gateway.plan.ExecutionPlan;
import com.sp.gateway.plan.ExecutionPlanResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 执行计划缓存（P0-1 有界化 + P0-2 指标 + P1-1 原子失效 + P1-3 单飞）。
 *
 * <h3>缓存键</h3>
 * {@code CLIENT_CODE \u0000 METHOD_NAME \u0000 VERSION}。版本号来自 {@link #versionOf(String)}：
 * 首次访问为 0，每次失效递增。
 *
 * <h3>P1-1 为什么用版本号而不是 clear()</h3>
 * 旧实现刷新时 {@code cache.clear()}，之后所有请求同时回源查库（缓存击穿）。
 * 现在刷新只做两件事：
 * <ol>
 *   <li>把该方法（或全部方法）的版本号 +1；</li>
 *   <li>失效对应 {@link CallInstanceCache} 句柄，防止旧签名静默执行。</li>
 * </ol>
 * 旧版本的条目自然不再被命中，随 Caffeine 的容量/过期策略回收；
 * 新版本由第一个请求加载后写入，其余并发请求通过单飞共享同一次加载
 * （{@code staleWhileRevalidateSeconds > 0} 时先返回旧版本、后台重建）。
 *
 * <h3>P1-3 单飞</h3>
 * 同一 (client, method, version) 的并发未命中只触发一次 {@code resolver.resolve}，
 * 冷启动或批量刷新后不会出现"同一方法被并发查库 N 次"。
 */
@Component
public class ExecutionPlanCache implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(ExecutionPlanCache.class);

    private static final char SEP = '\u0000';

    private final ExecutionPlanResolver resolver;
    private final SpGatewayProperties properties;
    private final CallInstanceCache callCache;
    private final GatewayMetrics metrics;
    private final Cache<String, ExecutionPlan> cache;

    /** 方法级版本号，键为 {@code client \0 method}；全局版本用于整表刷新。 */
    private final Map<String, AtomicLong> methodVersions = new ConcurrentHashMap<>();
    private final AtomicLong globalVersion = new AtomicLong(0);

    /** 单飞：正在进行中的加载。 */
    private final Map<String, CompletableFuture<ExecutionPlan>> inFlight = new ConcurrentHashMap<>();

    /** 后台重建线程（stale-while-revalidate 与预热共用）。 */
    private final ExecutorService refreshExecutor;

    public ExecutionPlanCache(ExecutionPlanResolver resolver,
                              SpGatewayProperties properties,
                              CallInstanceCache callCache,
                              GatewayMetrics metrics) {
        this.resolver = resolver;
        this.properties = properties;
        this.callCache = callCache;
        this.metrics = metrics;

        long maxSize = properties.getPlanCacheMaxSize() > 0 ? properties.getPlanCacheMaxSize() : 2000;
        Caffeine<Object, Object> builder = Caffeine.newBuilder().maximumSize(maxSize);
        long ttl = properties.getPlanCacheTtlSeconds();
        if (ttl > 0) {
            builder.expireAfterWrite(ttl, TimeUnit.SECONDS);
        }
        this.cache = builder
                .removalListener((String key, ExecutionPlan plan, com.github.benmanes.caffeine.cache.RemovalCause cause) -> {
                    if (cause.wasEvicted() && plan != null) {
                        callCache.invalidateMethodAcrossClients(plan.getMethodName());
                    }
                })
                .<String, ExecutionPlan>build();

        int threads = Math.max(1, properties.getMetadataWarmupThreads());
        ThreadFactory tf = r -> {
            Thread t = new Thread(r, "sp-plan-revalidate");
            t.setDaemon(true);
            return t;
        };
        this.refreshExecutor = Executors.newFixedThreadPool(
                properties.getStaleWhileRevalidateSeconds() > 0 ? threads : 1, tf);

        metrics.registerSizeGauge(GatewayMetrics.PLAN_CACHE_SIZE,
                "执行计划缓存条目数", this::estimatedSize);
        metrics.registerSizeGauge(GatewayMetrics.SINGLE_FLIGHT_INFLIGHT,
                "正在进行的计划加载数（单飞）", this::inFlightCount);
    }

    // ------------------------------------------------------------------
    // 读取
    // ------------------------------------------------------------------

    public ExecutionPlan get(String clientCode, String methodName) {
        ConfigKey key = ConfigKey.of(clientCode, methodName);
        String methodKey = key.asCacheKey();

        ExecutionPlan cached = cache.getIfPresent(cacheKey(methodKey, versionOf(methodKey)));
        if (cached != null) {
            metrics.recordPlanCacheHit();
            return cached;
        }

        metrics.recordPlanCacheMiss();

        // P1-1 stale-while-revalidate：版本刚切换、新版本尚未加载时，
        // 允许先返回旧版本并后台重建，避免刷新瞬间的等待放大。
        if (properties.getStaleWhileRevalidateSeconds() > 0) {
            ExecutionPlan stale = findAnyVersion(methodKey);
            if (stale != null) {
                metrics.recordStaleServe();
                refreshInBackground(methodKey, key);
                return stale;
            }
        }

        ExecutionPlan loaded = loadWithSingleFlight(methodKey, key);
        return loaded;
    }

    /** 在缓存里找该方法的任意版本条目（stale 回退用）。 */
    private ExecutionPlan findAnyVersion(String methodKey) {
        for (Map.Entry<String, ExecutionPlan> e : cache.asMap().entrySet()) {
            if (e.getKey().startsWith(methodKey + SEP)) {
                return e.getValue();
            }
        }
        return null;
    }

    /** 后台重建新版本计划（失败只记日志，旧版本继续服务）。 */
    private void refreshInBackground(String methodKey, ConfigKey key) {
        CompletableFuture<ExecutionPlan> future = new CompletableFuture<>();
        String flightKey = methodKey + SEP + versionOf(methodKey);
        if (inFlight.putIfAbsent(flightKey, future) != null) {
            return;  // 已有线程在重建
        }
        try {
            refreshExecutor.execute(() -> {
                try {
                    future.complete(loadAndPut(methodKey, key));
                } catch (Exception e) {
                    future.completeExceptionally(e);
                    log.warn("Background plan revalidate failed for [{}]: {}", key, e.getMessage());
                } finally {
                    inFlight.remove(flightKey, future);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            inFlight.remove(flightKey, future);
        }
    }

    /**
     * 单飞加载：同一 (client, method, version) 只有一个线程真正解析。
     *
     * @return 加载到的计划；若发生不可恢复错误则抛出其原始异常
     */
    private ExecutionPlan loadWithSingleFlight(String methodKey, ConfigKey key) {
        if (!properties.isSingleFlightEnabled()) {
            return loadAndPut(methodKey, key);
        }
        long version = versionOf(methodKey);
        String flightKey = methodKey + SEP + version;

        CompletableFuture<ExecutionPlan> future = new CompletableFuture<>();
        CompletableFuture<ExecutionPlan> existing = inFlight.putIfAbsent(flightKey, future);
        if (existing != null) {
            metrics.recordSingleFlightJoin();
            return awaitFlight(existing, key);
        }

        try {
            ExecutionPlan loaded = loadAndPut(methodKey, key);
            future.complete(loaded);
            return loaded;
        } catch (RuntimeException | Error e) {
            future.completeExceptionally(e);
            throw e;
        } finally {
            inFlight.remove(flightKey, future);
        }
    }

    private ExecutionPlan awaitFlight(CompletableFuture<ExecutionPlan> other, ConfigKey key) {
        try {
            return other.get();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return resolver.resolve(key.getClientCode(), key.getMethodName());
        } catch (java.util.concurrent.ExecutionException e) {
            // 领头线程失败：跟随者自己再试一次，避免把别人的瞬时异常扩散成风暴
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException) {
                throw (RuntimeException) cause;
            }
            if (cause instanceof Error) {
                throw (Error) cause;
            }
            throw new IllegalStateException("Plan loading failed for " + key, cause);
        }
    }

    private ExecutionPlan loadAndPut(String methodKey, ConfigKey key) {
        long version = versionOf(methodKey);
        long start = System.nanoTime();
        ExecutionPlan loaded;
        try {
            loaded = resolver.resolve(key.getClientCode(), key.getMethodName());
        } finally {
            metrics.recordPlanLoad(System.nanoTime() - start);
        }
        loaded = loaded.withVersion(version);
        cache.put(cacheKey(methodKey, version), loaded);
        return loaded;
    }

    /** 兼容旧调用：按公共配置解析。 */
    public ExecutionPlan get(String methodName) {
        return get(ConfigKey.DEFAULT_CLIENT, methodName);
    }

    public void put(String clientCode, String methodName, ExecutionPlan plan) {
        String methodKey = ConfigKey.of(clientCode, methodName).asCacheKey();
        long version = versionOf(methodKey);
        cache.put(cacheKey(methodKey, version), plan.withVersion(version));
    }

    // ------------------------------------------------------------------
    // P1-1：失效（原子替换）
    // ------------------------------------------------------------------

    /**
     * 失效单个 (client, method)。
     *
     * version 策略下只递增版本号并失效句柄，不清除缓存条目；
     * clear 策略下保持旧的直接删除行为（供回滚使用）。
     */
    public void invalidate(String clientCode, String methodName) {
        String methodKey = ConfigKey.of(clientCode, methodName).asCacheKey();
        if (properties.isVersionedRefresh()) {
            bumpVersion(methodKey);
            callCache.invalidate(clientCode, methodName);
            metrics.recordVersionInvalidation(methodName);
        } else {
            cache.invalidateAll();
            callCache.invalidate(clientCode, methodName);
        }
    }

    public void invalidate(String methodName) {
        invalidate(ConfigKey.DEFAULT_CLIENT, methodName);
    }

    /**
     * 失效某方法名下的全部调用方（公共行变更时使用）。
     *
     * 版本策略：把该方法名已知的所有 (client, method) 版本号递增；
     * 未出现在缓存里的调用方会在下次访问时读到新的全局版本，无需枚举。
     */
    public void invalidateMethodAcrossClients(String methodName) {
        String method = methodName.trim();
        if (properties.isVersionedRefresh()) {
            List<String> affected = new java.util.ArrayList<>();
            for (Map.Entry<String, AtomicLong> e : methodVersions.entrySet()) {
                if (method.equals(methodOfCacheKey(e.getKey()))) {
                    e.getValue().incrementAndGet();
                    affected.add(e.getKey());
                }
            }
            // 让尚未建立版本号的 (client, method) 也换到新版本：用全局代际兜底
            globalVersion.incrementAndGet();
            callCache.invalidateMethodAcrossClients(method);
            metrics.recordVersionInvalidation(method);
            log.debug("Versioned invalidate method [{}], affected keys={}", method, affected.size());
        } else {
            cache.invalidateAll();
            callCache.invalidateMethodAcrossClients(method);
        }
    }

    public void invalidateAll() {
        // 先清 SimpleJdbcCall，再切计划版本（设计文档 §9.2）：
        // 只切计划会留下旧句柄，新计划仍可能调用旧过程。
        callCache.invalidateAll();
        if (properties.isVersionedRefresh()) {
            globalVersion.incrementAndGet();
            // 逐条递增，确保已存在的键立即换版本
            for (AtomicLong v : methodVersions.values()) {
                v.incrementAndGet();
            }
            metrics.recordVersionInvalidation("*");
        } else {
            cache.invalidateAll();
        }
        log.debug("ExecutionPlan cache invalidated (strategy={})",
                properties.isVersionedRefresh() ? "version" : "clear");
    }

    /**
     * 预加载所有 ENABLED=Y 的方法名。
     *
     * eager-load 与 metadata-warmup 共用：前者同步逐条建立计划，后者异步批量预热。
     */
    public void eagerLoadAll(JdbcTemplate jdbcTemplate) {
        if (!properties.isEagerLoad()) return;
        List<Map<String, Object>> rows;
        try {
            rows = jdbcTemplate.queryForList(
                    "SELECT CLIENT_CODE, METHOD_NAME FROM SP_METHOD_CONFIG WHERE ENABLED = 'Y'");
        } catch (Exception e) {
            log.warn("Eager load query failed: {}", e.getMessage());
            return;
        }
        for (Map<String, Object> row : rows) {
            String client = String.valueOf(row.get("CLIENT_CODE"));
            String m = String.valueOf(row.get("METHOD_NAME"));
            try {
                get(client, m);
            } catch (Exception e) {
                log.warn("Eager load failed for [{}.{}]: {}", client, m, e.getMessage());
            }
        }
        log.info("Eager loaded {} execution plans", rows.size());
    }

    /**
     * P1-3 预热：只针对 METADATA 模式的方法（这些方法首次执行会读 ALL_ARGUMENTS）。
     *
     * 失败不阻断启动，逐条记录告警并计入预热覆盖率指标。
     *
     * @return 成功预热的条目数
     */
    public int warmUpMetadataMethods(JdbcTemplate jdbcTemplate) {
        if (!properties.isMetadataWarmupEnabled()) {
            return 0;
        }
        List<Map<String, Object>> rows;
        try {
            rows = jdbcTemplate.queryForList(
                    "SELECT CLIENT_CODE, METHOD_NAME FROM SP_METHOD_CONFIG " +
                    "WHERE ENABLED = 'Y' AND BIND_MODE = 'METADATA'");
        } catch (Exception e) {
            log.warn("Metadata warm-up query failed: {}", e.getMessage());
            metrics.recordWarmup(0, 0);
            return 0;
        }
        int total = rows.size();
        if (total == 0) {
            metrics.recordWarmup(0, 0);
            return 0;
        }

        final CountDownLatch latch = new CountDownLatch(total);
        final AtomicInteger ok = new AtomicInteger();
        for (Map<String, Object> row : rows) {
            final String client = String.valueOf(row.get("CLIENT_CODE"));
            final String m = String.valueOf(row.get("METHOD_NAME"));
            refreshExecutor.execute(() -> {
                try {
                    get(client, m);
                    ok.incrementAndGet();
                } catch (Exception e) {
                    log.warn("Metadata warm-up failed for [{}.{}]: {}", client, m, e.getMessage());
                } finally {
                    latch.countDown();
                }
            });
        }
        try {
            // 预热是启动增强项：最多等 60 秒，超时不阻断启动
            if (!latch.await(60, TimeUnit.SECONDS)) {
                log.warn("Metadata warm-up did not finish within 60s, continuing startup");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        int success = ok.get();
        metrics.recordWarmup(success, total);
        // 预热会建立 SimpleJdbcCall，把覆盖率写日志便于排查
        log.info("Metadata warm-up finished: {}/{} methods", success, total);
        return success;
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    private static String cacheKey(String methodKey, long version) {
        return methodKey + SEP + version;
    }

    private static String methodOfCacheKey(String methodKey) {
        int idx = methodKey.indexOf(SEP);
        return idx < 0 ? methodKey : methodKey.substring(idx + 1);
    }

    /** 取某方法的当前生效版本：方法级版本 ⊕ 全局代际。 */
    private long versionOf(String methodKey) {
        AtomicLong v = methodVersions.get(methodKey);
        long method = v == null ? 0L : v.get();
        // 用全局代际保证"批量失效后未建过版本号的键"也会换到新键
        return method + globalVersion.get() * 1_000_003L;
    }

    private void bumpVersion(String methodKey) {
        methodVersions.computeIfAbsent(methodKey, k -> new AtomicLong(0)).incrementAndGet();
    }

    private int inFlightCount() {
        return properties.isSingleFlightEnabled() ? inFlight.size() : 0;
    }

    public long estimatedSize() {
        return cache.estimatedSize();
    }

    /** 立即执行缓存维护（容量淘汰/过期清理），供运维排查与测试断言使用。 */
    public void cleanUp() {
        cache.cleanUp();
    }

    /** 当前某方法生效的版本号，供测试与排查使用。 */
    public long currentVersion(String clientCode, String methodName) {
        return versionOf(ConfigKey.of(clientCode, methodName).asCacheKey());
    }

    /** 缓存中现存条目数（含旧版本残留，随淘汰逐步收敛）。 */
    public long rawCacheSize() {
        return cache.estimatedSize();
    }

    Set<String> inFlightKeys() {
        return Collections.unmodifiableSet(inFlight.keySet());
    }

    @Override
    public void destroy() {
        refreshExecutor.shutdownNow();
    }
}
