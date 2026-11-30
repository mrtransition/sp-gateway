package com.sp.gateway.admin.service;

import com.sp.gateway.admin.dto.MethodConfigRequest;
import com.sp.gateway.admin.dto.ParamDefRequest;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 参数映射的配置校验（API 名 / 对外类型）。
 *
 * 校验目标是"保存时就拒绝会在运行时产生歧义或必然失败的配置"，
 * 而不是等到线上调用才暴露。
 */
class ParamApiMappingValidationTest {

    private static MethodConfigRequest req(ParamDefRequest... params) {
        MethodConfigRequest r = new MethodConfigRequest();
        r.setClientCode("*");
        r.setMethodName("queryOrder");
        r.setProcedureName("P_QUERY");
        r.setBindMode("DECLARED");
        r.setResultMode("OUT_PARAMS");
        r.setParams(new ArrayList<>(Arrays.asList(params)));
        return r;
    }

    private static ParamDefRequest p(String proc, String api, String dir, String sqlType, String apiType) {
        ParamDefRequest x = new ParamDefRequest();
        x.setParamName(proc);
        x.setApiName(api);
        x.setParamDirection(dir);
        x.setSqlType(sqlType);
        x.setApiType(apiType);
        return x;
    }

    @Test
    void apiNameAndApiTypeAreOptional() {
        MethodConfigRequest r = req(p("P_ID", null, "IN", "NUMBER", null),
                p("O_TOTAL", null, "OUT", "NUMBER", null));
        assertDoesNotThrow(() -> MethodConfigService.normalizeAndValidate(r));
        assertNull(r.getParams().get(0).getApiName(), "留空应保持 null（等价于同名）");
        assertNull(r.getParams().get(0).getApiType(), "留空应保持 null（等价于同类型）");
    }

    @Test
    void blankApiNameIsNormalizedToNull() {
        MethodConfigRequest r = req(p("P_ID", "   ", "IN", "NUMBER", " "),
                p("O_TOTAL", null, "OUT", "NUMBER", null));
        assertDoesNotThrow(() -> MethodConfigService.normalizeAndValidate(r));
        assertNull(r.getParams().get(0).getApiName(), "空白对外名应归一为 null");
        assertNull(r.getParams().get(0).getApiType(), "空白对外类型应归一为 null");
    }

    @Test
    void duplicateApiNamesAreRejected() {
        MethodConfigRequest r = req(p("P_A", "id", "IN", "NUMBER", null),
                p("P_B", "ID", "IN", "NUMBER", null),
                p("O_TOTAL", null, "OUT", "NUMBER", null));
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> MethodConfigService.normalizeAndValidate(r));
        assertTrue(ex.getMessage().contains("对外参数名重复"), ex.getMessage());
    }

    @Test
    void apiNameCollidingWithAnotherProcedureNameIsRejected() {
        // A 的对外名等于 B 的过程名 → 入参翻译歧义（到底绑给 A 还是 B）
        MethodConfigRequest r = req(p("P_A", "P_B", "IN", "NUMBER", null),
                p("P_B", null, "IN", "NUMBER", null),
                p("O_TOTAL", null, "OUT", "NUMBER", null));
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> MethodConfigService.normalizeAndValidate(r));
        assertTrue(ex.getMessage().contains("冲突"), ex.getMessage());
    }

    @Test
    void apiNameEqualToOwnProcedureNameIsAllowed() {
        // 显式写与过程名相同的对外名不算冲突
        MethodConfigRequest r = req(p("P_A", "p_a", "IN", "NUMBER", null),
                p("O_TOTAL", null, "OUT", "NUMBER", null));
        assertDoesNotThrow(() -> MethodConfigService.normalizeAndValidate(r));
    }

    @Test
    void cursorIsRejectedAsApiType() {
        // 游标无法序列化为 JSON，不能作为对外类型
        MethodConfigRequest r = req(p("P_A", "rows", "IN", "CURSOR", "CURSOR"));
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> MethodConfigService.normalizeAndValidate(r));
        assertTrue(ex.getMessage().contains("对外类型不能为 CURSOR"), ex.getMessage());
    }

    @Test
    void overlongApiNameIsRejected() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 101; i++) {
            sb.append('a');
        }
        MethodConfigRequest r = req(p("P_A", sb.toString(), "IN", "NUMBER", null),
                p("O_TOTAL", null, "OUT", "NUMBER", null));
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> MethodConfigService.normalizeAndValidate(r));
        assertTrue(ex.getMessage().contains("对外参数名长度"), ex.getMessage());
    }

    @Test
    void apiNameIsTrimmed() {
        MethodConfigRequest r = req(p("P_A", "  orderId  ", "IN", "NUMBER", null),
                p("O_TOTAL", null, "OUT", "NUMBER", null));
        assertDoesNotThrow(() -> MethodConfigService.normalizeAndValidate(r));
        org.junit.jupiter.api.Assertions.assertEquals("orderId", r.getParams().get(0).getApiName());
    }
}
