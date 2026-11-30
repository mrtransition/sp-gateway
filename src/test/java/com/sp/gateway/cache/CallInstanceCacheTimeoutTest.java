package com.sp.gateway.cache;

import com.sp.gateway.config.SpGatewayProperties;
import com.sp.gateway.metrics.GatewayMetrics;
import com.sp.gateway.plan.BindMode;
import com.sp.gateway.plan.Direction;
import com.sp.gateway.plan.ExecutionPlan;
import com.sp.gateway.plan.ParamDefinition;
import com.sp.gateway.plan.ResultMode;
import com.sp.gateway.plan.TransactionMode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.SimpleJdbcCall;

import javax.sql.DataSource;
import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * P0-3：语句级超时必须真正落到 JdbcTemplate 上。
 *
 * SimpleJdbcCall 在执行前会通过 JdbcTemplate.applyStatementSettings 设置
 * CallableStatement.setQueryTimeout，因此这里校验：
 * 1. 超时值不同的两个调用拿到不同的实例与不同的 queryTimeout；
 * 2. 超时相同的重复调用复用同一实例；
 * 3. 超时为 0 时复用注入的默认模板（保持旧行为）。
 */
class CallInstanceCacheTimeoutTest {

    private static ExecutionPlan declaredPlan() {
        java.util.List<ParamDefinition> params = Collections.singletonList(
                new ParamDefinition("P_ID", Direction.IN, "NUMBER", 1, true));
        return new ExecutionPlan("*", "*", "syncOrder", "DSIP", "PKG_ORDER", "SYNC_ORDER",
                BindMode.DECLARED, ResultMode.NONE, TransactionMode.NONE, params, false);
    }

    /**
     * 构造一个只提供数据库元数据的 DataSource。
     *
     * SimpleJdbcCall.compile() 会通过 DataSource 读取一次数据库产品名/用户名以装配
     * 元数据提供者（DECLARED 模式下不会再去查 ALL_ARGUMENTS），因此这里返回
     * 一个声明为 Oracle 的轻量连接即可，无需真实数据库。
     */
    private static DataSource stubDataSource() throws Exception {
        java.sql.DatabaseMetaData meta = mock(java.sql.DatabaseMetaData.class);
        when(meta.getDatabaseProductName()).thenReturn("Oracle");
        when(meta.getUserName()).thenReturn("SPGW");
        java.sql.Connection connection = mock(java.sql.Connection.class);
        when(connection.getMetaData()).thenReturn(meta);
        DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(connection);
        when(ds.getConnection(anyString(), anyString())).thenReturn(connection);
        return ds;
    }

    private static CallInstanceCache cache(JdbcTemplate jdbcTemplate) throws Exception {
        SpGatewayProperties props = new SpGatewayProperties();
        props.setCallCacheMaxSize(10);
        GatewayMetrics metrics = new GatewayMetrics(new SimpleMeterRegistry());
        return new CallInstanceCache(jdbcTemplate, stubDataSource(), props, metrics);
    }

    @Test
    void timeoutIsAppliedToJdbcTemplateAndInstancesAreSeparated() throws Exception {
        JdbcTemplate base = new JdbcTemplate(stubDataSource());
        CallInstanceCache cache = cache(base);
        ExecutionPlan plan = declaredPlan();

        SimpleJdbcCall noTimeout = cache.getOrBuild("*", "syncOrder", plan, 0);
        SimpleJdbcCall timeout5 = cache.getOrBuild("*", "syncOrder", plan, 5);
        SimpleJdbcCall timeout5Again = cache.getOrBuild("*", "syncOrder", plan, 5);

        assertSame(base, noTimeout.getJdbcTemplate(), "超时 0 必须复用注入的默认模板");
        // JdbcTemplate 未显式设置超时时 getQueryTimeout() 返回 -1
        assertEquals(-1, noTimeout.getJdbcTemplate().getQueryTimeout());

        assertEquals(5, timeout5.getJdbcTemplate().getQueryTimeout(), "语句级超时必须设置到 JdbcTemplate");
        assertSame(timeout5, timeout5Again, "相同超时值必须复用同一实例");
        assertEquals(2L, cache.estimatedSize(), "不同超时应产生独立缓存条目");
    }

    @Test
    void invalidateRemovesAllTimeoutsOfThatMethod() throws Exception {
        CallInstanceCache cache = cache(new JdbcTemplate(stubDataSource()));
        ExecutionPlan plan = declaredPlan();

        cache.getOrBuild("*", "syncOrder", plan, 0);
        cache.getOrBuild("APP_A", "syncOrder", plan, 10);
        cache.getOrBuild("*", "otherMethod", plan, 0);
        assertEquals(3L, cache.estimatedSize());

        cache.invalidateMethodAcrossClients("syncOrder");

        assertEquals(1L, cache.estimatedSize(), "只应保留其他方法");
        cache.invalidateAll();
        assertEquals(0L, cache.estimatedSize());
    }

    @Test
    void invalidateSingleClientKeepsOtherClients() throws Exception {
        CallInstanceCache cache = cache(new JdbcTemplate(stubDataSource()));
        ExecutionPlan plan = declaredPlan();

        cache.getOrBuild("*", "syncOrder", plan, 3);
        cache.getOrBuild("APP_A", "syncOrder", plan, 3);
        cache.invalidate("APP_A", "syncOrder");

        assertEquals(1L, cache.estimatedSize());
        assertEquals(1, cache.snapshot().size());
    }
}
