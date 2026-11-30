package com.sp.gateway.metadata;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;

/**
 * Oracle 元数据服务：基于 ALL_ARGUMENTS 提供过程签名查询与配置校验草稿。
 * （设计文档 §6）
 */
@Service
public class OracleMetadataService {

    private static final Logger log = LoggerFactory.getLogger(OracleMetadataService.class);

    private final JdbcTemplate jdbcTemplate;
    /** 单飞：同一 (owner, package, procedure) 并发查询只打一次库（P1-3）。 */
    private final Map<String, CompletableFuture<List<Map<String, Object>>>> inFlight =
            new ConcurrentHashMap<>();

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
     *
     * P1-3：并发查询同一签名时只真正查库一次（单飞），
     * 避免冷启动或多人同时打开配置界面时对 ALL_ARGUMENTS 形成查询风暴。
     */
    public List<Map<String, Object>> queryArgs(String owner, String packageName, String procedureName) {
        final boolean noPackage = packageName == null || packageName.trim().isEmpty();
        final String flightKey = (owner == null ? "" : owner.trim().toUpperCase(Locale.ROOT))
                + '\u0000' + (noPackage ? "" : packageName.trim().toUpperCase(Locale.ROOT))
                + '\u0000' + (procedureName == null ? "" : procedureName.trim().toUpperCase(Locale.ROOT));

        CompletableFuture<List<Map<String, Object>>> future = new CompletableFuture<>();
        CompletableFuture<List<Map<String, Object>>> existing = inFlight.putIfAbsent(flightKey, future);
        if (existing != null) {
            try {
                return existing.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return doQueryArgs(owner, packageName, procedureName, noPackage);
            } catch (ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException) {
                    throw (RuntimeException) cause;
                }
                throw new IllegalStateException("Metadata query failed: " + flightKey, cause);
            }
        }

        try {
            List<Map<String, Object>> rows = doQueryArgs(owner, packageName, procedureName, noPackage);
            future.complete(rows);
            return rows;
        } catch (RuntimeException e) {
            future.completeExceptionally(e);
            throw e;
        } finally {
            inFlight.remove(flightKey, future);
        }
    }

    private List<Map<String, Object>> doQueryArgs(String owner, String packageName,
                                                  String procedureName, boolean noPackage) {
        if (noPackage) {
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
