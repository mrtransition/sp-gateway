package com.sp.gateway.metadata;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Oracle 元数据服务：基于 ALL_ARGUMENTS 提供过程签名查询与配置校验草稿。
 * （设计文档 §6）
 */
@Service
public class OracleMetadataService {

    private static final Logger log = LoggerFactory.getLogger(OracleMetadataService.class);

    private final JdbcTemplate jdbcTemplate;

    public OracleMetadataService(@Qualifier("configJdbcTemplate") JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    private static final String QUERY_ARGS =
            "SELECT a.OBJECT_NAME AS PROCEDURE_NAME, a.OVERLOAD, a.ARGUMENT_NAME, a.POSITION, " +
            "       a.IN_OUT, a.DATA_TYPE, a.TYPE_OWNER, a.TYPE_NAME " +
            "FROM ALL_ARGUMENTS a " +
            "WHERE a.OWNER = ? AND a.PACKAGE_NAME = ? AND a.OBJECT_NAME = ? " +
            "ORDER BY a.OVERLOAD, a.SEQUENCE";

    public List<Map<String, Object>> queryPackageProcedureArgs(String owner,
                                                               String packageName,
                                                               String procedureName) {
        return jdbcTemplate.queryForList(QUERY_ARGS, owner, packageName, procedureName);
    }

    private static final String QUERY_ARGS_NO_PACKAGE =
            "SELECT a.OBJECT_NAME AS PROCEDURE_NAME, a.OVERLOAD, a.ARGUMENT_NAME, a.POSITION, " +
            "       a.IN_OUT, a.DATA_TYPE, a.TYPE_OWNER, a.TYPE_NAME " +
            "FROM ALL_ARGUMENTS a " +
            "WHERE a.OWNER = ? AND a.PACKAGE_NAME IS NULL AND a.OBJECT_NAME = ? " +
            "ORDER BY a.OVERLOAD, a.SEQUENCE";

    /**
     * 统一入口：包名为空时按独立过程查询（ALL_ARGUMENTS.PACKAGE_NAME IS NULL）。
     * 管理界面在「独立过程」场景下走这里，避免要求用户填一个并不存在的包名。
     */
    public List<Map<String, Object>> queryArgs(String owner, String packageName, String procedureName) {
        if (packageName == null || packageName.trim().isEmpty()) {
            return jdbcTemplate.queryForList(QUERY_ARGS_NO_PACKAGE, owner, procedureName);
        }
        return jdbcTemplate.queryForList(QUERY_ARGS, owner, packageName, procedureName);
    }

    /** 当前连接可见的 schema 列表（用于配置界面的 owner 下拉）。 */
    public List<String> listOwners() {
        return jdbcTemplate.queryForList(
                "SELECT username FROM ALL_USERS ORDER BY username", String.class);
    }

    /** 按 owner 列出包（PACKAGE 与 PACKAGE BODY 合并且去重）。 */
    public List<String> listPackages(String owner) {
        return jdbcTemplate.queryForList(
                "SELECT DISTINCT OBJECT_NAME FROM ALL_OBJECTS " +
                "WHERE OWNER = ? AND OBJECT_TYPE = 'PACKAGE' ORDER BY OBJECT_NAME",
                String.class, owner);
    }

    /** 按 owner + 包列出过程；包名为空时列出该 owner 下的独立过程。 */
    public List<String> listProcedures(String owner, String packageName) {
        if (packageName == null || packageName.trim().isEmpty()) {
            return jdbcTemplate.queryForList(
                    "SELECT DISTINCT OBJECT_NAME FROM ALL_PROCEDURES " +
                    "WHERE OWNER = ? AND PROCEDURE_NAME IS NULL " +
                    "  AND OBJECT_TYPE = 'PROCEDURE' AND OBJECT_NAME NOT LIKE 'BIN$%' " +
                    "ORDER BY OBJECT_NAME",
                    String.class, owner);
        }
        return jdbcTemplate.queryForList(
                "SELECT DISTINCT PROCEDURE_NAME FROM ALL_PROCEDURES " +
                "WHERE OWNER = ? AND OBJECT_NAME = ? AND PROCEDURE_NAME IS NOT NULL " +
                "ORDER BY PROCEDURE_NAME",
                String.class, owner, packageName);
    }

    /** 将 ALL_ARGUMENTS 转换为 SP_PARAM_DEF 草稿。 */
    public List<Map<String, Object>> generateParamDraft(String owner,
                                                        String packageName,
                                                        String procedureName) {
        List<Map<String, Object>> rows = queryArgs(owner, packageName, procedureName);
        List<Map<String, Object>> draft = new java.util.ArrayList<>();
        boolean hasOverload = hasOverload(rows);

        for (Map<String, Object> r : rows) {
            String argName = asString(r.get("ARGUMENT_NAME"));
            if (argName == null) continue;  // 函数返回值 POSITION=0，跳过

            Map<String, Object> d = new LinkedHashMap<>();
            d.put("paramName", argName);
            d.put("paramDirection", mapDirection(asString(r.get("IN_OUT"))));
            d.put("sqlType", mapSqlType(asString(r.get("DATA_TYPE")), asString(r.get("TYPE_NAME"))));
            d.put("position", r.get("POSITION"));
            d.put("required", "IN".equalsIgnoreCase(asString(r.get("IN_OUT"))) ? "Y" : "N");
            d.put("overload", r.get("OVERLOAD"));
            if (hasOverload) {
                d.put("warning", "OVERLOAD detected — BIND_MODE must be DECLARED");
            }
            draft.add(d);
        }
        return draft;
    }

    private boolean hasOverload(List<Map<String, Object>> rows) {
        for (Map<String, Object> r : rows) {
            Object ov = r.get("OVERLOAD");
            if (ov != null && !"0".equals(ov.toString()) && !ov.toString().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private String mapDirection(String inOut) {
        if (inOut == null) return "IN";
        switch (inOut.toUpperCase()) {
            case "IN": return "IN";
            case "OUT": return "OUT";
            case "IN/OUT": return "INOUT";
            default: return "IN";
        }
    }

    private String mapSqlType(String dataType, String typeName) {
        // Oracle 字典里 REF CURSOR 有多种写法：SYS_REFCURSOR / REF CURSOR / REF_CURSOR，
        // 统一映射为配置表使用的 CURSOR，否则 RESULT_MODE=CURSOR 的校验会误判为缺少游标参数。
        if (isRefCursor(dataType) || isRefCursor(typeName)) {
            return "CURSOR";
        }
        return dataType != null ? dataType.toUpperCase() : "VARCHAR";
    }

    private boolean isRefCursor(String t) {
        if (t == null) return false;
        String v = t.toUpperCase().replace('_', ' ').trim();
        return v.contains("REF CURSOR") || v.equals("SYSREFCURSOR");
    }

    private String asString(Object o) {
        if (o == null) return null;
        String s = o.toString().trim();
        return s.isEmpty() ? null : s;
    }
}
