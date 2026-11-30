package com.sp.gateway.metrics;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 网关核心指标（P0-2）。
 *
 * 指标命名遵循 Micrometer 约定，经 Prometheus 暴露后的实际名称：
 * <ul>
 *   <li>{@code sp_gateway_plan_cache_hits_total}：执行计划缓存命中次数</li>
 *   <li>{@code sp_gateway_plan_cache_misses_total}：执行计划缓存未命中次数</li>
 *   <li>{@code sp_gateway_plan_load_seconds}：计划加载（配置查询 + 校验）耗时直方图</li>
 *   <li>{@code sp_gateway_call_cache_size}：SimpleJdbcCall 实例缓存条目数</li>
 *   <li>{@code sp_gateway_plan_cache_size}：执行计划缓存条目数</li>
 *   <li>{@code sp_gateway_execution_timeouts_total}：语句级超时次数（P0-3）</li>
 * </ul>
 *
 * 所有指标都只做本地低开销计数，未命中路径才会记录每秒级耗时，
 * 不会给热路径引入额外锁或远程调用。
 */
@Component
public class GatewayMetrics {

    /** 计划缓存命中计数。 */
    public static final String PLAN_CACHE_HITS = "sp.gateway.plan.cache.hits";
    /** 计划缓存未命中计数。 */
    public static final String PLAN_CACHE_MISSES = "sp.gateway.plan.cache.misses";
    /** 计划加载耗时（Timer，基单位秒）。 */
    public static final String PLAN_LOAD = "sp.gateway.plan.load";
    /** SimpleJdbcCall 缓存条目数。 */
    public static final String CALL_CACHE_SIZE = "sp.gateway.call.cache.size";
    /** 执行计划缓存条目数。 */
    public static final String PLAN_CACHE_SIZE = "sp.gateway.plan.cache.size";
    /** 存储过程调用超时计数。 */
    public static final String EXECUTION_TIMEOUTS = "sp.gateway.execution.timeouts";
    /** P1-3：单飞等待次数（并发未命中时加入已有加载）。 */
    public static final String SINGLE_FLIGHT_JOINS = "sp.gateway.plan.singleflight.joins";
    /** P1-3：正在进行的计划加载数。 */
    public static final String SINGLE_FLIGHT_INFLIGHT = "sp.gateway.plan.singleflight.inflight";
    /** P1-3：元数据预热成功的条目数。 */
    public static final String WARMUP_SUCCESS = "sp.gateway.metadata.warmup.success";
    /** P1-3：元数据预热尝试的条目数。 */
    public static final String WARMUP_TOTAL = "sp.gateway.metadata.warmup.total";
    /** P1-1：stale 兜底返回次数。 */
    public static final String STALE_SERVED = "sp.gateway.plan.stale.served";
    /** P1-1：计划版本切换次数。 */
    public static final String VERSION_INVALIDATIONS = "sp.gateway.plan.version.invalidations";
    /** P1-2：调用方鉴权拒绝次数。 */
    public static final String CLIENT_AUTH_REJECTS = "sp.gateway.client.auth.rejects";

    private final MeterRegistry registry;

    public GatewayMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    public void recordPlanCacheHit() {
        Counter.builder(PLAN_CACHE_HITS)
                .description("执行计划缓存命中次数")
                .register(registry)
                .increment();
    }

    public void recordPlanCacheMiss() {
        Counter.builder(PLAN_CACHE_MISSES)
                .description("执行计划缓存未命中次数")
                .register(registry)
                .increment();
    }

    /** 记录一次计划加载耗时。 */
    public void recordPlanLoad(long nanos) {
        Timer.builder(PLAN_LOAD)
                .description("执行计划加载耗时")
                .publishPercentileHistogram()
                .register(registry)
                .record(nanos, TimeUnit.NANOSECONDS);
    }

    /** 记录一次存储过程调用因超时被中断。 */
    public void recordExecutionTimeout(String methodName) {
        Counter.builder(EXECUTION_TIMEOUTS)
                .description("存储过程语句级超时次数")
                .tag("method", methodName == null ? "unknown" : methodName)
                .register(registry)
                .increment();
    }

    /** P1-3：并发未命中时加入了已有加载（避免重复查库）。 */
    public void recordSingleFlightJoin() {
        Counter.builder(SINGLE_FLIGHT_JOINS)
                .description("计划加载单飞等待次数")
                .register(registry)
                .increment();
    }

    /** P1-1：返回了旧版本计划（stale-while-revalidate）。 */
    public void recordStaleServe() {
        Counter.builder(STALE_SERVED)
                .description("返回旧版本计划的次数（stale-while-revalidate）")
                .register(registry)
                .increment();
    }

    /** P1-1：计划版本切换次数。 */
    public void recordVersionInvalidation(String methodName) {
        Counter.builder(VERSION_INVALIDATIONS)
                .description("计划版本切换次数")
                .tag("method", methodName == null ? "*" : methodName)
                .register(registry)
                .increment();
    }

    /** P1-3：记录一次预热结果（成功数 / 总数）。 */
    public void recordWarmup(int success, int total) {
        Counter.builder(WARMUP_SUCCESS)
                .description("元数据预热成功的条目数")
                .register(registry)
                .increment(Math.max(success, 0));
        Counter.builder(WARMUP_TOTAL)
                .description("元数据尝试预热的条目数")
                .register(registry)
                .increment(Math.max(total, 0));
    }

    /** P1-2：调用方鉴权被拒绝。 */
    public void recordClientAuthReject(String clientCode, String reason) {
        Counter.builder(CLIENT_AUTH_REJECTS)
                .description("调用方鉴权拒绝次数")
                .tag("client", clientCode == null ? "unknown" : clientCode)
                .tag("reason", reason == null ? "unknown" : reason)
                .register(registry)
                .increment();
    }

    /**
     * 注册条目数 Gauge。Gauge 默认弱引用目标对象，这里强制强引用，
     * 避免目标被回收后指标静默变成 NaN。
     */
    public void registerSizeGauge(String name, String description, Supplier<Number> supplier) {
        Gauge.builder(name, supplier, s -> {
            Number n = s.get();
            return n == null ? 0D : n.doubleValue();
        }).description(description).strongReference(true).register(registry);
    }
}
