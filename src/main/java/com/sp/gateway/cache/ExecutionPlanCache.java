package com.sp.gateway.cache;

import com.sp.gateway.config.SpGatewayProperties;
import com.sp.gateway.plan.ConfigKey;
import com.sp.gateway.plan.ExecutionPlan;
import com.sp.gateway.plan.ExecutionPlanResolver;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.SimpleJdbcCall;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 执行计划缓存。
 * 配置表的只读快照，支持 TTL 自动过期或手动刷新。
 */
@Component
public class ExecutionPlanCache {

    private static final Logger log = LoggerFactory.getLogger(ExecutionPlanCache.class);

    private final ExecutionPlanResolver resolver;
    private final SpGatewayProperties properties;
    private final CallInstanceCache callCache;
    private final AtomicReference<Map<String, ExecutionPlan>> cacheRef =
            new AtomicReference<>(new ConcurrentHashMap<>());
    private final ScheduledExecutorService scheduler;

    public ExecutionPlanCache(ExecutionPlanResolver resolver,
                              SpGatewayProperties properties,
                              CallInstanceCache callCache) {
        this.resolver = resolver;
        this.properties = properties;
        this.callCache = callCache;
        long ttl = properties.getPlanCacheTtlSeconds();
        if (ttl > 0) {
            this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "sp-plan-cache-evict");
                t.setDaemon(true);
                return t;
            });
            this.scheduler.scheduleAtFixedRate(this::evictAllInternal,
                    ttl, ttl, TimeUnit.SECONDS);
        } else {
            this.scheduler = null;
        }
    }

    /**
     * 取执行计划。缓存键为 (CLIENT_CODE, METHOD_NAME) 复合键，
     * 避免不同调用方的方法名相同时互相串用配置。
     * clientCode 为空时按公共配置处理。
     */
    public ExecutionPlan get(String clientCode, String methodName) {
        ConfigKey key = ConfigKey.of(clientCode, methodName);
        Map<String, ExecutionPlan> cache = cacheRef.get();
        ExecutionPlan plan = cache.get(key.asCacheKey());
        if (plan != null) {
            return plan;
        }
        // 加载并放入
        ExecutionPlan loaded = resolver.resolve(key.getClientCode(), key.getMethodName());
        cache.put(key.asCacheKey(), loaded);
        return loaded;
    }

    /** 兼容旧调用：按公共配置解析。 */
    public ExecutionPlan get(String methodName) {
        return get(ConfigKey.DEFAULT_CLIENT, methodName);
    }

    public void put(String clientCode, String methodName, ExecutionPlan plan) {
        cacheRef.get().put(ConfigKey.of(clientCode, methodName).asCacheKey(), plan);
    }

    /**
     * 失效单个方法的缓存。
     * 同时清掉该方法的公共配置与所有调用方的专属配置：
     * 配置变更后无法预知哪些调用方会回退到公共行，全清最安全（代价是一次重新解析）。
     */
    public void invalidate(String clientCode, String methodName) {
        Map<String, ExecutionPlan> cache = cacheRef.get();
        cache.remove(ConfigKey.of(clientCode, methodName).asCacheKey());
    }

    public void invalidate(String methodName) {
        invalidate(ConfigKey.DEFAULT_CLIENT, methodName);
    }

    /** 失效某个方法名下的全部调用方配置（公共行变更时使用）。 */
    public void invalidateMethodAcrossClients(String methodName) {
        String suffix = '\u0000' + methodName.trim();
        Map<String, ExecutionPlan> cache = cacheRef.get();
        cache.keySet().removeIf(k -> k.endsWith(suffix));
    }

    public void invalidateAll() {
        evictAllInternal();
    }

    private void evictAllInternal() {
        // 先清 SimpleJdbcCall，再清 ExecutionPlan（设计文档 §9.2）：
        // 只清计划会留下旧句柄，TTL 过期后重新解析到新配置时仍可能调用旧过程。
        callCache.invalidateAll();
        cacheRef.set(new ConcurrentHashMap<>());
        log.debug("ExecutionPlan cache evicted");
    }

    /** 预加载所有 ENABLED=Y 的方法名。 */
    public void eagerLoadAll(JdbcTemplate jdbcTemplate) {
        if (!properties.isEagerLoad()) return;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT CLIENT_CODE, METHOD_NAME FROM SP_METHOD_CONFIG WHERE ENABLED = 'Y'");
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
        } catch (Exception e) {
            log.warn("Eager load query failed: {}", e.getMessage());
        }
    }
}
