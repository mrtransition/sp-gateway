package com.sp.gateway.executor;

import com.sp.gateway.cache.CallInstanceCache;
import com.sp.gateway.cache.ExecutionPlanCache;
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
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.namedparam.SqlParameterSource;
import org.springframework.jdbc.core.simple.SimpleJdbcCall;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 参数映射：API 参数名 ⇄ 存储过程参数名（参数隔离 + 出入参统一）。
 *
 * 关键约束：
 * 1. 入参按 API 名接收，但绑定给 JDBC 的键必须是过程名；
 * 2. 出参取值用过程名（驱动返回过程名），响应键用 API 名；
 * 3. 未配置 API 名时行为与改造前完全一致（回归保护）。
 */
class ParamApiMappingTest {

    private static ParamDefinition in(String proc, String api, String sqlType, String apiType, boolean required) {
        return new ParamDefinition(proc, api, Direction.IN, sqlType, apiType, null, required);
    }

    private static ParamDefinition out(String proc, String api, String sqlType) {
        return new ParamDefinition(proc, api, Direction.OUT, sqlType, null, null, false);
    }

    private static ExecutionPlan plan(ResultMode mode, List<ParamDefinition> params) {
        return new ExecutionPlan("APP_A", "APP_A", "queryOrder", "DSIP", "PKG_ORDER", "P_QUERY",
                BindMode.DECLARED, mode, TransactionMode.NONE, params, false);
    }

    /** 执行并返回实际传给 JDBC 的绑定参数。 */
    private static Map<String, Object> runAndCapture(ExecutionPlan plan, Map<String, Object> input,
                                                     Map<String, Object> rawResult) {
        ExecutionPlanCache planCache = mock(ExecutionPlanCache.class);
        when(planCache.get(eq("APP_A"), eq("queryOrder"))).thenReturn(plan);

        CallInstanceCache callCache = mock(CallInstanceCache.class);
        SimpleJdbcCall call = mock(SimpleJdbcCall.class);
        when(callCache.getOrBuild(anyString(), anyString(), any(ExecutionPlan.class), anyInt()))
                .thenReturn(call);
        when(call.execute(any(SqlParameterSource.class))).thenReturn(rawResult);

        ProcedureExecutor executor = new ProcedureExecutor(planCache, callCache,
                mock(TransactionTemplate.class), new SpGatewayProperties(),
                new GatewayMetrics(new SimpleMeterRegistry()));
        executor.execute("APP_A", "queryOrder", input);

        ArgumentCaptor<SqlParameterSource> captor = ArgumentCaptor.forClass(SqlParameterSource.class);
        org.mockito.Mockito.verify(call).execute(captor.capture());
        SqlParameterSource source = captor.getValue();
        Map<String, Object> bound = new LinkedHashMap<>();
        for (String name : source.getParameterNames()) {
            bound.put(name, source.getValue(name));
        }
        return bound;
    }

    @Test
    void apiNameIsTranslatedToProcedureNameForBinding() {
        ExecutionPlan plan = plan(ResultMode.OUT_PARAMS, Collections.singletonList(
                in("P_ORDER_ID", "orderId", "NUMBER", null, true)));

        Map<String, Object> bound = runAndCapture(plan,
                Collections.<String, Object>singletonMap("orderId", "3023"),
                Collections.<String, Object>singletonMap("P_ORDER_ID", "ok"));

        assertTrue(bound.containsKey("P_ORDER_ID"), "必须按过程名绑定，实际=" + bound.keySet());
        assertFalse(bound.containsKey("orderId"), "不能把 API 名直接绑给 JDBC");
        // NUMBER 类型应完成转换（"3023" → 数值）
        assertTrue(bound.get("P_ORDER_ID") instanceof Number,
                "应按类型转换，实际=" + bound.get("P_ORDER_ID").getClass());
    }

    @Test
    void requestUsingProcedureNameStillWorks() {
        // 存量调用方直接传过程名：未配置 API 名时 apiName == procName
        ExecutionPlan plan = plan(ResultMode.OUT_PARAMS, Collections.singletonList(
                in("P_ORDER_ID", null, "NUMBER", null, true)));

        Map<String, Object> bound = runAndCapture(plan,
                Collections.<String, Object>singletonMap("P_ORDER_ID", 1),
                Collections.<String, Object>singletonMap("P_ORDER_ID", "ok"));

        assertTrue(bound.containsKey("P_ORDER_ID"));
    }

    @Test
    void apiTypeOverridesProcedureTypeForConversion() {
        // 过程侧是 VARCHAR2，对外声明 NUMBER：请求里的数字串应按对外类型转换
        ExecutionPlan plan = plan(ResultMode.OUT_PARAMS, Collections.singletonList(
                new ParamDefinition("P_CODE", "code", Direction.IN, "VARCHAR2", "NUMBER", null, true)));

        Map<String, Object> bound = runAndCapture(plan,
                Collections.<String, Object>singletonMap("code", "123"),
                Collections.<String, Object>singletonMap("P_CODE", "ok"));

        assertTrue(bound.get("P_CODE") instanceof Number,
                "应按 API_TYPE=NUMBER 转换，实际=" + bound.get("P_CODE").getClass());
    }

    @Test
    void outParamsUseApiNameInResponseButProcedureNameForLookup() {
        List<ParamDefinition> params = new ArrayList<>();
        params.add(new ParamDefinition("CUR_RESULT", "result", Direction.OUT, "CURSOR", null, null, false));
        params.add(new ParamDefinition("O_TOTAL", "totalCount", Direction.OUT, "NUMBER", null, null, false));
        ExecutionPlan plan = plan(ResultMode.CURSOR, params);

        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("CUR_RESULT", Collections.emptyList());
        raw.put("O_TOTAL", 42L);

        ExecutionPlanCache planCache = mock(ExecutionPlanCache.class);
        when(planCache.get(eq("APP_A"), eq("queryOrder"))).thenReturn(plan);
        CallInstanceCache callCache = mock(CallInstanceCache.class);
        SimpleJdbcCall call = mock(SimpleJdbcCall.class);
        when(callCache.getOrBuild(anyString(), anyString(), any(ExecutionPlan.class), anyInt()))
                .thenReturn(call);
        when(call.execute(any(SqlParameterSource.class))).thenReturn(raw);

        ProcedureExecutor executor = new ProcedureExecutor(planCache, callCache,
                mock(TransactionTemplate.class), new SpGatewayProperties(),
                new GatewayMetrics(new SimpleMeterRegistry()));
        Map<String, Object> result = executor.execute("APP_A", "queryOrder",
                Collections.<String, Object>emptyMap());

        // 响应键用 API 名，且原样保留（不再被 camel 规则二次改写）
        assertTrue(result.containsKey("result"), "CURSOR 应输出为 result，实际=" + result.keySet());
        assertTrue(result.containsKey("totalCount"), "应输出为 totalCount，实际=" + result.keySet());
        assertEquals(42L, result.get("totalCount"));
        assertFalse(result.containsKey("CUR_RESULT"), "不应泄漏过程参数名");
        assertFalse(result.containsKey("O_TOTAL"), "不应泄漏过程参数名");
    }

    @Test
    void distinctApiNameIsNotRewrittenByCamelStyle() {
        // 配置了 API 名就是契约：即使 result-key-style=camel 也不应二次改写
        SpGatewayProperties props = new SpGatewayProperties();
        props.setResultKeyStyle("camel");
        ExecutionPlan plan = plan(ResultMode.OUT_PARAMS, Collections.singletonList(
                new ParamDefinition("O_TOTAL", "TOTAL", Direction.OUT, "NUMBER", null, null, false)));

        ExecutionPlanCache planCache = mock(ExecutionPlanCache.class);
        when(planCache.get(eq("APP_A"), eq("queryOrder"))).thenReturn(plan);
        CallInstanceCache callCache = mock(CallInstanceCache.class);
        SimpleJdbcCall call = mock(SimpleJdbcCall.class);
        when(callCache.getOrBuild(anyString(), anyString(), any(ExecutionPlan.class), anyInt()))
                .thenReturn(call);
        when(call.execute(any(SqlParameterSource.class)))
                .thenReturn(Collections.<String, Object>singletonMap("O_TOTAL", 7));

        ProcedureExecutor executor = new ProcedureExecutor(planCache, callCache,
                mock(TransactionTemplate.class), props,
                new GatewayMetrics(new SimpleMeterRegistry()));
        Map<String, Object> result = executor.execute("APP_A", "queryOrder",
                Collections.<String, Object>emptyMap());

        assertTrue(result.containsKey("TOTAL"), "API 名应原样输出，实际=" + result.keySet());
    }

    @Test
    void missingRequiredParameterReportsApiName() {
        ExecutionPlan plan = plan(ResultMode.OUT_PARAMS, Collections.singletonList(
                in("P_ORDER_ID", "orderId", "NUMBER", null, true)));

        ExecutionPlanCache planCache = mock(ExecutionPlanCache.class);
        when(planCache.get(eq("APP_A"), eq("queryOrder"))).thenReturn(plan);
        ProcedureExecutor executor = new ProcedureExecutor(planCache, mock(CallInstanceCache.class),
                mock(TransactionTemplate.class), new SpGatewayProperties(),
                new GatewayMetrics(new SimpleMeterRegistry()));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> executor.execute("APP_A", "queryOrder", Collections.<String, Object>emptyMap()));

        assertTrue(ex.getMessage().contains("orderId"),
                "报错应提示对外参数名，实际=" + ex.getMessage());
    }

    @Test
    void outOnlyParameterIsNotBoundFromRequest() {
        // 纯 OUT 参数即使被调用方传入，也不应参与绑定
        List<ParamDefinition> params = new ArrayList<>();
        params.add(new ParamDefinition("O_TOTAL", "total", Direction.OUT, "NUMBER", null, null, false));
        ExecutionPlan plan = plan(ResultMode.OUT_PARAMS, params);

        Map<String, Object> bound = runAndCapture(plan,
                Collections.<String, Object>singletonMap("total", 999),
                Collections.<String, Object>singletonMap("O_TOTAL", 1));

        assertNull(bound.get("O_TOTAL"), "OUT 参数不应由请求绑定，实际=" + bound);
    }

    @Test
    void unmappedRequestKeysPassThroughForMetadataMode() {
        // METADATA 模式下允许直接按过程名传参：未声明的键原样保留
        ExecutionPlan plan = plan(ResultMode.CURSOR, Collections.singletonList(
                out("CUR_RESULT", "result", "CURSOR")));

        Map<String, Object> bound = runAndCapture(plan,
                Collections.<String, Object>singletonMap("P_ANY", "v"),
                Collections.<String, Object>singletonMap("CUR_RESULT", Collections.emptyList()));

        assertEquals("v", bound.get("P_ANY"), "未声明的键应原样透传");
    }
}
