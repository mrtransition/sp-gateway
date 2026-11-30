package com.sp.gateway.admin.service;

import com.sp.gateway.admin.dto.MethodConfigView;
import com.sp.gateway.admin.dto.ParamDefView;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 导出脚本必须能同时落在两类库结构上：
 * <ul>
 *   <li>12c+ 存量库：ID 是 IDENTITY 列（自动生成）；</li>
 *   <li>10g 兼容库：ID 由触发器从 SEQ_SP_PARAM_DEF 取值。</li>
 * </ul>
 * 因此脚本既不能写死 NEXTVAL（IDENTITY 库没有该序列，会 ORA-02289），
 * 也不能依赖 IDENTITY 语法。正确做法是：不列 ID 列，交给库侧生成。
 */
class ConfigSqlExporterOracle10gTest {

    private static final String NL = "\n";

    private static MethodConfigView method() {
        MethodConfigView m = new MethodConfigView();
        m.setClientCode("*");
        m.setMethodName("syncOrder");
        m.setSchemaName("DSIP");
        m.setPackageName("PKG_ORDER");
        m.setProcedureName("SYNC_ORDER");
        m.setBindMode("DECLARED");
        m.setResultMode("CURSOR");
        m.setTransactionMode("NONE");
        m.setEnabled(true);

        ParamDefView in = new ParamDefView();
        in.setParamName("P_ORDER_ID");
        in.setApiName("orderId");
        in.setParamDirection("IN");
        in.setSqlType("NUMBER");
        in.setPosition(1);
        in.setRequired(true);

        ParamDefView out = new ParamDefView();
        out.setParamName("P_RESULT");
        out.setApiName("rows");
        out.setParamDirection("OUT");
        out.setSqlType("CURSOR");
        out.setPosition(2);
        out.setRequired(false);

        m.setParams(Arrays.asList(in, out));
        m.setParamCount(2);
        return m;
    }

    private static List<String> insertLines(String sql) {
        return Arrays.stream(sql.split(NL))
                .filter(l -> l.contains("INSERT INTO SP_PARAM_DEF"))
                .collect(java.util.stream.Collectors.toList());
    }

    @Test
    void exportedParamInsertOmitsIdColumn() {
        String sql = new ConfigSqlExporter().export(Collections.singletonList(method()));

        assertTrue(sql.contains("(CLIENT_CODE, METHOD_NAME, PARAM_NAME, API_NAME"),
                "参数插入应包含 API 列：" + sql);
        assertFalse(sql.contains("SEQ_SP_PARAM_DEF.NEXTVAL"),
                "不得写死 NEXTVAL：IDENTITY 库没有该序列，会 ORA-02289");

        // 只检查真正的 INSERT 语句：头部注释会说明 ID 生成方式，不能误判
        for (String line : insertLines(sql)) {
            assertFalse(line.contains("SEQ_SP_PARAM_DEF"),
                    "INSERT 语句里不应出现序列：" + line);
            assertFalse(line.toUpperCase().contains("IDENTITY"),
                    "INSERT 语句不应依赖 IDENTITY 语法：" + line);
        }
    }

    @Test
    void exportedParamInsertCarriesApiNameAndApiType() {
        String sql = new ConfigSqlExporter().export(Collections.singletonList(method()));

        assertTrue(sql.contains("API_NAME"), sql);
        assertTrue(sql.contains("API_TYPE"), sql);
        assertTrue(sql.contains("'orderId'"), "对外参数名应写入脚本：" + sql);
        assertTrue(sql.contains("'rows'"), "对外参数名应写入脚本：" + sql);
    }

    @Test
    void headerExplainsIdGeneration() {
        String sql = new ConfigSqlExporter().export(Collections.singletonList(method()));
        assertTrue(sql.contains("TRG_SP_PARAM_DEF_ID"),
                "脚本头部应说明 ID 生成方式，避免在无触发器的 10g 库上误用");
    }

    @Test
    void eachParamProducesOneInsert() {
        String sql = new ConfigSqlExporter().export(Collections.singletonList(method()));
        int inserts = insertLines(sql).size();
        assertTrue(inserts == 2, "两个参数应产生两条 INSERT，实际 " + inserts);
    }

    @Test
    void singleMethodExportIsConsistent() {
        String sql = new ConfigSqlExporter().export(method());
        assertTrue(sql.contains("API_NAME"), sql);
        assertFalse(sql.contains("SEQ_SP_PARAM_DEF.NEXTVAL"), sql);
    }
}
