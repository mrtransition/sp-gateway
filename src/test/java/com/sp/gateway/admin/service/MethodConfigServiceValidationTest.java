package com.sp.gateway.admin.service;

import com.sp.gateway.admin.dto.MethodConfigRequest;
import com.sp.gateway.admin.dto.ParamDefRequest;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 配置保存在服务端的校验规则。
 *
 * 与配置台前端校验保持一致，避免绕过页面直接调 API 时写入运行时必然失败的配置。
 */
class MethodConfigServiceValidationTest {

    @Test
    void validDeclaredCursorConfigPasses() {
        MethodConfigRequest req = base("syncOrder", "DECLARED", "CURSOR");
        req.setParams(Arrays.asList(
                param("P_ORDER_ID", "IN", "NUMBER", 1, true),
                param("P_RESULT", "OUT", "CURSOR", 2, false)));

        assertDoesNotThrow(() -> MethodConfigService.normalizeAndValidate(req));
        assertEquals("DECLARED", req.getBindMode());
        assertEquals("CURSOR", req.getResultMode());
    }

    @Test
    void defaultsAreFilledIn() {
        MethodConfigRequest req = new MethodConfigRequest();
        req.setMethodName("syncOrder");
        req.setProcedureName("SYNC_ORDER");
        // 默认 RESULT_MODE=CURSOR，因此需要补一个 OUT CURSOR 参数才能通过校验
        req.setParams(new ArrayList<>(Arrays.asList(
                param("P_RESULT", "OUT", "CURSOR", 1, false))));

        MethodConfigService.normalizeAndValidate(req);

        assertEquals("*", req.getClientCode());
        assertEquals("METADATA", req.getBindMode());
        assertEquals("CURSOR", req.getResultMode());
        assertEquals("NONE", req.getTransactionMode());
        assertEquals(Boolean.TRUE, req.getEnabled());
        assertEquals(1, req.getParams().size());
    }

    @Test
    void clientCodeIsNormalizedAndLimited() {
        MethodConfigRequest req = base("m", "METADATA", "NONE");
        req.setClientCode("  app_a ");
        MethodConfigService.normalizeAndValidate(req);
        assertEquals("APP_A", req.getClientCode());

        MethodConfigRequest tooLong = base("m", "METADATA", "NONE");
        tooLong.setClientCode(repeat('A', 51));
        assertThrows(IllegalArgumentException.class,
                () -> MethodConfigService.normalizeAndValidate(tooLong));
    }

    @Test
    void duplicateParamNamesAreRejectedIgnoringCase() {
        MethodConfigRequest req = base("m", "DECLARED", "NONE");
        req.setParams(Arrays.asList(
                param("P_ID", "IN", "NUMBER", 1, true),
                param("p_id", "IN", "VARCHAR2", 2, true)));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> MethodConfigService.normalizeAndValidate(req));
        assertTrue(ex.getMessage().contains("参数名重复"));
    }

    @Test
    void cursorParamMustBeOut() {
        MethodConfigRequest req = base("m", "DECLARED", "NONE");
        req.setParams(Arrays.asList(param("P_RESULT", "IN", "CURSOR", 1, true)));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> MethodConfigService.normalizeAndValidate(req));
        assertTrue(ex.getMessage().contains("CURSOR 参数方向必须为 OUT"));
    }

    @Test
    void cursorResultModeRequiresOutCursor() {
        MethodConfigRequest req = base("m", "DECLARED", "CURSOR");
        req.setParams(Arrays.asList(param("P_ID", "IN", "NUMBER", 1, true)));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> MethodConfigService.normalizeAndValidate(req));
        assertTrue(ex.getMessage().contains("必须至少配置一个 OUT CURSOR"));
    }

    @Test
    void sysRefCursorAliasCountsAsCursor() {
        MethodConfigRequest req = base("m", "DECLARED", "CURSOR");
        req.setParams(Arrays.asList(param("P_RESULT", "OUT", "SYS_REFCURSOR", 1, false)));

        assertDoesNotThrow(() -> MethodConfigService.normalizeAndValidate(req));
    }

    @Test
    void declaredModeRequiresParams() {
        MethodConfigRequest req = base("m", "DECLARED", "NONE");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> MethodConfigService.normalizeAndValidate(req));
        assertTrue(ex.getMessage().contains("BIND_MODE=DECLARED"));
    }

    @Test
    void methodNameRulesAreEnforced() {
        assertThrows(IllegalArgumentException.class,
                () -> MethodConfigService.normalizeAndValidate(base("", "METADATA", "NONE")));
        assertThrows(IllegalArgumentException.class,
                () -> MethodConfigService.normalizeAndValidate(base("*", "METADATA", "NONE")));
        assertThrows(IllegalArgumentException.class,
                () -> MethodConfigService.normalizeAndValidate(base("bad name", "METADATA", "NONE")));

        // 点号、连字符、下划线都是允许的（前端 ref 解析也必须支持）
        assertDoesNotThrow(() -> MethodConfigService.normalizeAndValidate(
                base("order.sync-v1_test", "METADATA", "NONE")));
    }

    @Test
    void procedureAndLengthLimitsAreEnforced() {
        MethodConfigRequest blankProcedure = base("m", "METADATA", "NONE");
        blankProcedure.setProcedureName("   ");
        assertThrows(IllegalArgumentException.class,
                () -> MethodConfigService.normalizeAndValidate(blankProcedure));

        MethodConfigRequest longSchema = base("m", "METADATA", "NONE");
        longSchema.setSchemaName(repeat('S', 31));
        assertThrows(IllegalArgumentException.class,
                () -> MethodConfigService.normalizeAndValidate(longSchema));
    }

    @Test
    void paramPositionMustBePositive() {
        MethodConfigRequest req = base("m", "DECLARED", "NONE");
        req.setParams(Arrays.asList(param("P_ID", "IN", "NUMBER", 0, true)));

        assertThrows(IllegalArgumentException.class,
                () -> MethodConfigService.normalizeAndValidate(req));
    }

    @Test
    void requiredDefaultsFollowDirection() {
        MethodConfigRequest req = base("m", "DECLARED", "NONE");
        req.setParams(new ArrayList<>(Arrays.asList(
                param("P_IN", "IN", "NUMBER", 1, null),
                param("P_OUT", "OUT", "NUMBER", 2, null))));

        MethodConfigService.normalizeAndValidate(req);
        assertTrue(req.getParams().get(0).getRequired());
        assertFalse(req.getParams().get(1).getRequired());
    }

    // ------------------------------------------------------------------

    private static MethodConfigRequest base(String methodName, String bindMode, String resultMode) {
        MethodConfigRequest req = new MethodConfigRequest();
        req.setMethodName(methodName);
        req.setProcedureName("PROC");
        req.setBindMode(bindMode);
        req.setResultMode(resultMode);
        req.setParams(new ArrayList<>());
        return req;
    }

    private static ParamDefRequest param(String name, String direction, String sqlType,
                                         Integer position, Boolean required) {
        ParamDefRequest p = new ParamDefRequest();
        p.setParamName(name);
        p.setParamDirection(direction);
        p.setSqlType(sqlType);
        p.setPosition(position);
        p.setRequired(required);
        return p;
    }

    private static String repeat(char c, int times) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < times; i++) sb.append(c);
        return sb.toString();
    }
}