package com.sp.gateway.executor;

import com.sp.gateway.cache.CallInstanceCache;
import com.sp.gateway.cache.ExecutionPlanCache;
import com.sp.gateway.config.SpGatewayProperties;
import com.sp.gateway.exception.SpProcedureReportedException;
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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 错误可见性：Oracle 过程用 O_ERR_CODE 回报错误时不抛 JDBC 异常，
 * 网关必须把这个失败暴露出来，不能表现为"成功 + 空结果"。
 *
 * 覆盖两个独立缺陷：
 * 1. CURSOR 模式丢弃非游标 OUT 参数 → 错误码根本不在响应里；
 * 2. 从不检查回填的错误码 → 失败被当成成功。
 */
class ProcedureExecutorReportedErrorTest {

    private static final String ERR_CODE_PARAM = "O_ERR_CODE";
    private static final String ERR_MSG_PARAM = "O_ERR_MSG";
    private static final String CURSOR_PARAM = "CUR_RESULT";

    private static ExecutionPlan cursorPlan(List<ParamDefinition> params) {
        return new ExecutionPlan("GONGZHONGHAO", "GONGZHONGHAO", "getById", "MEDREC",
                "PKG_PAT_MASTER_INDEX", "p_get_by_id",
                BindMode.METADATA, ResultMode.CURSOR, TransactionMode.NONE, params, false);
    }

    private static List<ParamDefinition> defaultParams() {
        List<ParamDefinition> params = new ArrayList<>();
        params.add(new ParamDefinition("P_PATIENT_ID", Direction.IN, "VARCHAR2", 1, true));
        params.add(new ParamDefinition(CURSOR_PARAM, Direction.OUT, "CURSOR", 2, false));
        params.add(new ParamDefinition(ERR_CODE_PARAM, Direction.OUT, "VARCHAR2", 3, false));
        params.add(new ParamDefinition(ERR_MSG_PARAM, Direction.OUT, "VARCHAR2", 4, false));
        return params;
    }

    private static Map<String, Object> raw(String errCode, String errMsg, List<Map<String, Object>> rows) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(CURSOR_PARAM, rows);
        if (errCode != null) {
            m.put(ERR_CODE_PARAM, errCode);
        }
        if (errMsg != null) {
            m.put(ERR_MSG_PARAM, errMsg);
        }
        return m;
    }

    private static ProcedureExecutor executor(ExecutionPlan plan, Map<String, Object> rawResult,
                                              SpGatewayProperties props) {
        ExecutionPlanCache planCache = mock(ExecutionPlanCache.class);
        when(planCache.get("GONGZHONGHAO", "getById")).thenReturn(plan);

        CallInstanceCache callCache = mock(CallInstanceCache.class);
        SimpleJdbcCall call = mock(SimpleJdbcCall.class);
        when(callCache.getOrBuild(eq("GONGZHONGHAO"), eq("getById"), any(ExecutionPlan.class), eq(0)))
                .thenReturn(call);
        when(call.execute(any(SqlParameterSource.class))).thenReturn(rawResult);

        return new ProcedureExecutor(planCache, callCache, mock(TransactionTemplate.class),
                props, new GatewayMetrics(new SimpleMeterRegistry()));
    }

    private static SpGatewayProperties props() {
        return new SpGatewayProperties();
    }

    @Test
    void cursorModeKeepsScalarOutParams() {
        // 缺陷 1：旧实现只返回游标，O_ERR_CODE / O_ERR_MSG 被丢弃
        ProcedureExecutor executor = executor(cursorPlan(defaultParams()),
                raw("0", "成功", Collections.<Map<String, Object>>emptyList()), props());

        Map<String, Object> result = executor.execute("GONGZHONGHAO", "getById",
                Collections.<String, Object>singletonMap("P_PATIENT_ID", "1"));

        assertTrue(result.containsKey("curResult"), result.toString());
        assertEquals("0", result.get("oErrCode"), "CURSOR 模式必须返回错误码 OUT 参数");
        assertEquals("成功", result.get("oErrMsg"), "CURSOR 模式必须返回错误信息 OUT 参数");
    }

    @Test
    void reportedErrorCodeFailsTheCall() {
        // 缺陷 2：过程回填 -1745 但 JDBC 未抛异常，旧实现返回 OK + 空游标
        ProcedureExecutor executor = executor(cursorPlan(defaultParams()),
                raw("-1745", "ORA-01745: 无效的主机/绑定变量名",
                        Collections.<Map<String, Object>>emptyList()), props());

        SpProcedureReportedException ex = assertThrows(SpProcedureReportedException.class,
                () -> executor.execute("GONGZHONGHAO", "getById",
                        Collections.<String, Object>singletonMap("P_PATIENT_ID", "1")));

        assertEquals("-1745", ex.getReportedCode());
        assertEquals("ORA-01745: 无效的主机/绑定变量名", ex.getReportedMessage());
        assertEquals(1745, ex.getOraCode(), "负数错误码应对齐 ORA 错误码的正数形式");
        assertEquals("getById", ex.getMethodName());
    }

    @Test
    void successCodesAreConfigurableAndEmptyMeansSuccess() {
        SpGatewayProperties props = props();
        props.setSuccessErrorCodes(Arrays.asList("0", "-1", "S"));

        // 过程用 'S' 表示成功
        ProcedureExecutor ok = executor(cursorPlan(defaultParams()), raw("S", "OK", Collections.emptyList()), props);
        Map<String, Object> r = ok.execute("GONGZHONGHAO", "getById",
                Collections.singletonMap("P_PATIENT_ID", "1"));
        assertEquals("S", r.get("oErrCode"));

        // 空串/null 一律视为成功
        ProcedureExecutor empty = executor(cursorPlan(defaultParams()), raw("", "", Collections.emptyList()), props);
        empty.execute("GONGZHONGHAO", "getById", Collections.singletonMap("P_PATIENT_ID", "1"));
    }

    @Test
    void detectionCanBeDisabledForBackwardCompatibility() {
        SpGatewayProperties props = props();
        props.setDetectReportedError(false);

        ProcedureExecutor executor = executor(cursorPlan(defaultParams()),
                raw("-1745", "ORA-01745: 无效的主机/绑定变量名", Collections.emptyList()), props);

        // 不抛异常：退化为旧行为，但错误码仍随结果返回，调用方依然可判断
        Map<String, Object> result = executor.execute("GONGZHONGHAO", "getById",
                Collections.singletonMap("P_PATIENT_ID", "1"));
        assertEquals("-1745", result.get("oErrCode"));
    }

    @Test
    void outParamsModeStillReturnsAllOutValues() {
        List<ParamDefinition> params = new ArrayList<>();
        params.add(new ParamDefinition(ERR_CODE_PARAM, Direction.OUT, "VARCHAR2", 1, false));
        params.add(new ParamDefinition(ERR_MSG_PARAM, Direction.OUT, "VARCHAR2", 2, false));
        ExecutionPlan plan = new ExecutionPlan("GONGZHONGHAO", "GONGZHONGHAO", "getById", "MEDREC",
                "PKG_PAT_MASTER_INDEX", "p_get_by_id",
                BindMode.DECLARED, ResultMode.OUT_PARAMS, TransactionMode.NONE, params, false);

        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put(ERR_CODE_PARAM, "0");
        raw.put(ERR_MSG_PARAM, "成功");
        ProcedureExecutor executor = executor(plan, raw, props());

        Map<String, Object> result = executor.execute("GONGZHONGHAO", "getById",
                Collections.<String, Object>singletonMap("P_PATIENT_ID", "1"));
        assertEquals("0", result.get("oErrCode"));
        assertEquals("成功", result.get("oErrMsg"));
    }

    @Test
    void originalKeyStyleKeepsParameterNamesWhenReported() {
        SpGatewayProperties props = props();
        props.setResultKeyStyle("original");
        ProcedureExecutor executor = executor(cursorPlan(defaultParams()),
                raw("0", "成功", Collections.emptyList()), props);

        Map<String, Object> result = executor.execute("GONGZHONGHAO", "getById",
                Collections.singletonMap("P_PATIENT_ID", "1"));
        assertEquals("0", result.get("O_ERR_CODE"), result.toString());
        assertEquals("成功", result.get("O_ERR_MSG"));
    }
}
