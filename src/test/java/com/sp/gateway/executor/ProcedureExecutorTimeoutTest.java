package com.sp.gateway.executor;

import com.sp.gateway.cache.CallInstanceCache;
import com.sp.gateway.cache.ExecutionPlanCache;
import com.sp.gateway.config.SpGatewayProperties;
import com.sp.gateway.exception.SpExecutionException;
import com.sp.gateway.metrics.GatewayMetrics;
import com.sp.gateway.plan.BindMode;
import com.sp.gateway.plan.Direction;
import com.sp.gateway.plan.ExecutionPlan;
import com.sp.gateway.plan.ParamDefinition;
import com.sp.gateway.plan.ResultMode;
import com.sp.gateway.plan.TransactionMode;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.jdbc.core.simple.SimpleJdbcCall;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.SQLException;
import java.util.Collections;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P0-3：语句级超时的时间参数传递与超时归因。
 *
 * 用 Mock 的 SimpleJdbcCall 抛出 Oracle 的超时错误 ORA-01013，
 * 验证：1) 解析出的超时秒数确实传给了 CallInstanceCache；
 * 2) 超时被计入 sp_gateway_execution_timeouts 指标；
 * 3) 异常仍按统一格式包装成 SpExecutionException。
 */
class ProcedureExecutorTimeoutTest {

    private static ExecutionPlan plan() {
        java.util.List<ParamDefinition> params = Collections.singletonList(
                new ParamDefinition("P_ID", Direction.IN, "NUMBER", 1, false));
        return new ExecutionPlan("APP_A", "APP_A", "slowMethod", "DSIP", "PKG_ORDER", "SLOW_PROC",
                BindMode.DECLARED, ResultMode.NONE, TransactionMode.NONE, params, false);
    }

    private static SpGatewayProperties props() {
        SpGatewayProperties p = new SpGatewayProperties();
        p.setMethodQueryTimeouts(Collections.singletonMap("APP_A.slowMethod", "3"));
        return p;
    }

    @Test
    void oraTimeoutIsRecordedAsTimeoutMetric() {
        ExecutionPlanCache planCache = mock(ExecutionPlanCache.class);
        when(planCache.get("APP_A", "slowMethod")).thenReturn(plan());

        CallInstanceCache callCache = mock(CallInstanceCache.class);
        SimpleJdbcCall call = mock(SimpleJdbcCall.class);
        when(callCache.getOrBuild(eq("APP_A"), eq("slowMethod"), any(ExecutionPlan.class), eq(3)))
                .thenReturn(call);
        when(call.execute(any(SqlParameterSource.class)))
                .thenThrow(new org.springframework.jdbc.UncategorizedSQLException(
                        "call", "ORA-01013: user requested cancel of current operation",
                        new SQLException("ORA-01013", "72000", 1013)));

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GatewayMetrics metrics = new GatewayMetrics(registry);

        ProcedureExecutor executor = new ProcedureExecutor(planCache, callCache, mock(TransactionTemplate.class),
                props(), metrics);

        SpExecutionException ex = assertThrows(SpExecutionException.class,
                () -> executor.execute("APP_A", "slowMethod", Collections.<String, Object>emptyMap()));

        assertEquals(1013, ex.getOraCode());
        assertEquals(1.0, registry.counter(GatewayMetrics.EXECUTION_TIMEOUTS, "method", "slowMethod").count());
    }

    @Test
    void nonTimeoutErrorDoesNotCountAsTimeout() {
        ExecutionPlanCache planCache = mock(ExecutionPlanCache.class);
        when(planCache.get("APP_A", "slowMethod")).thenReturn(plan());

        CallInstanceCache callCache = mock(CallInstanceCache.class);
        SimpleJdbcCall call = mock(SimpleJdbcCall.class);
        when(callCache.getOrBuild(eq("APP_A"), eq("slowMethod"), any(ExecutionPlan.class), anyInt()))
                .thenReturn(call);
        when(call.execute(any(SqlParameterSource.class)))
                .thenThrow(new org.springframework.jdbc.UncategorizedSQLException(
                        "call", "ORA-00942: table or view does not exist",
                        new SQLException("ORA-00942", "42000", 942)));

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        GatewayMetrics metrics = new GatewayMetrics(registry);

        ProcedureExecutor executor = new ProcedureExecutor(planCache, callCache, mock(TransactionTemplate.class),
                props(), metrics);

        assertThrows(SpExecutionException.class,
                () -> executor.execute("APP_A", "slowMethod", Collections.<String, Object>emptyMap()));

        assertEquals(0.0, registry.counter(GatewayMetrics.EXECUTION_TIMEOUTS, "method", "slowMethod").count(),
                "普通业务错误不能被计为超时");
    }

    @Test
    void successPathIsUnaffected() {
        ExecutionPlanCache planCache = mock(ExecutionPlanCache.class);
        when(planCache.get("APP_A", "slowMethod")).thenReturn(plan());

        CallInstanceCache callCache = mock(CallInstanceCache.class);
        SimpleJdbcCall call = mock(SimpleJdbcCall.class);
        when(callCache.getOrBuild(anyString(), anyString(), any(ExecutionPlan.class), eq(3)))
                .thenReturn(call);
        Map<String, Object> raw = Collections.<String, Object>singletonMap("P_X", "v");
        when(call.execute(any(SqlParameterSource.class))).thenReturn(raw);

        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ProcedureExecutor executor = new ProcedureExecutor(planCache, callCache, mock(TransactionTemplate.class),
                props(), new GatewayMetrics(registry));

        Map<String, Object> result = executor.execute("APP_A", "slowMethod",
                Collections.<String, Object>singletonMap("P_ID", 1));

        // RESULT_MODE=NONE → 空结果，但不应抛异常
        assertEquals(0, result.size());
        assertEquals(0.0, registry.counter(GatewayMetrics.EXECUTION_TIMEOUTS, "method", "slowMethod").count());
    }
}
