package com.sp.gateway.plan;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 执行计划解析：精确命中、回退公共配置、停用判定与配置自检。
 *
 * 用内存 Fake JdbcTemplate 代替真实 Oracle，只验证“配置 → 计划”的映射规则。
 */
class ExecutionPlanResolverTest {

    @Test
    void exactClientConfigWins() {
        FakeJdbc db = new FakeJdbc();
        db.method("APP_A", "syncOrder", row("APP_A", "SYNC_ORDER_V2", "DECLARED", "CURSOR", "NONE", "Y"));
        db.params("APP_A", "syncOrder", params(
                param("P_ID", Direction.IN, "NUMBER", true),
                param("P_RESULT", Direction.OUT, "CURSOR", false)));
        db.method("*", "syncOrder", row("*", "SYNC_ORDER", "DECLARED", "CURSOR", "NONE", "Y"));
        db.params("*", "syncOrder", params(param("P_ID", Direction.IN, "NUMBER", true)));

        ExecutionPlan plan = new ExecutionPlanResolver(db).resolve("APP_A", "syncOrder");

        assertEquals("APP_A", plan.getResolvedClientCode());
        assertFalse(plan.isFallbackToDefault());
        assertEquals("SYNC_ORDER_V2", plan.getProcedureName());
    }

    @Test
    void missingClientConfigFallsBackToDefault() {
        FakeJdbc db = new FakeJdbc();
        db.method("*", "syncOrder", row("*", "SYNC_ORDER", "DECLARED", "CURSOR", "NONE", "Y"));
        db.params("*", "syncOrder", params(param("P_RESULT", Direction.OUT, "CURSOR", false)));

        ExecutionPlan plan = new ExecutionPlanResolver(db).resolve("APP_A", "syncOrder");

        assertEquals("*", plan.getResolvedClientCode());
        assertTrue(plan.isFallbackToDefault());
    }

    @Test
    void defaultConfigDisabledIsRejected() {
        FakeJdbc db = new FakeJdbc();
        db.method("*", "syncOrder", row("*", "SYNC_ORDER", "DECLARED", "CURSOR", "NONE", "N"));
        db.params("*", "syncOrder", params(param("P_RESULT", Direction.OUT, "CURSOR", false)));

        ConfigResolutionException ex = assertThrows(ConfigResolutionException.class,
                () -> new ExecutionPlanResolver(db).resolve("APP_A", "syncOrder"));
        assertTrue(ex.getMessage().startsWith("Method not enabled"));
    }

    @Test
    void missingConfigIsRejected() {
        FakeJdbc db = new FakeJdbc();
        assertThrows(ConfigResolutionException.class,
                () -> new ExecutionPlanResolver(db).resolve("APP_A", "syncOrder"));
    }

    @Test
    void invalidEnumFailsWithColumnName() {
        FakeJdbc db = new FakeJdbc();
        db.method("*", "syncOrder", row("*", "SYNC_ORDER", "BOGUS", "CURSOR", "NONE", "Y"));
        db.params("*", "syncOrder", params(param("P_RESULT", Direction.OUT, "CURSOR", false)));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> new ExecutionPlanResolver(db).resolve("syncOrder"));
        assertTrue(ex.getMessage().contains("BIND_MODE"));
        assertTrue(ex.getMessage().contains("BOGUS"));
    }

    @Test
    void emptyEnumFallsBackToDefault() {
        FakeJdbc db = new FakeJdbc();
        db.method("*", "syncOrder", row("*", "SYNC_ORDER", null, null, null, "Y"));
        db.params("*", "syncOrder", params(param("P_RESULT", Direction.OUT, "CURSOR", false)));

        ExecutionPlan plan = new ExecutionPlanResolver(db).resolve("syncOrder");
        assertEquals(BindMode.METADATA, plan.getBindMode());
        assertEquals(ResultMode.CURSOR, plan.getResultMode());
        assertEquals(TransactionMode.NONE, plan.getTransactionMode());
    }

    @Test
    void declaredWithoutParamsIsRejected() {
        FakeJdbc db = new FakeJdbc();
        db.method("*", "syncOrder", row("*", "SYNC_ORDER", "DECLARED", "NONE", "NONE", "Y"));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> new ExecutionPlanResolver(db).resolve("syncOrder"));
        assertTrue(ex.getMessage().contains("DECLARED"));
    }

    @Test
    void cursorResultModeWithoutOutCursorIsRejected() {
        FakeJdbc db = new FakeJdbc();
        db.method("*", "syncOrder", row("*", "SYNC_ORDER", "DECLARED", "CURSOR", "NONE", "Y"));
        db.params("*", "syncOrder", params(param("P_ID", Direction.IN, "NUMBER", true)));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> new ExecutionPlanResolver(db).resolve("syncOrder"));
        assertTrue(ex.getMessage().contains("OUT CURSOR"));
    }

    @Test
    void sysRefCursorAliasCountsAsCursor() {
        FakeJdbc db = new FakeJdbc();
        db.method("*", "syncOrder", row("*", "SYNC_ORDER", "DECLARED", "CURSOR", "NONE", "Y"));
        db.params("*", "syncOrder", params(param("P_RESULT", Direction.OUT, "SYS_REFCURSOR", false)));

        ExecutionPlan plan = new ExecutionPlanResolver(db).resolve("syncOrder");
        assertEquals(1, plan.getParams().size());
    }

    @Test
    void emptyProcedureNameIsRejected() {
        FakeJdbc db = new FakeJdbc();
        db.method("*", "syncOrder", row("*", null, "DECLARED", "NONE", "NONE", "Y"));

        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> new ExecutionPlanResolver(db).resolve("syncOrder"));
        assertTrue(ex.getMessage().contains("PROCEDURE_NAME"));
    }

    // ------------------------------------------------------------------

    private static Map<String, Object> row(String client, String procedure,
                                           String bindMode, String resultMode,
                                           String txMode, String enabled) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("CLIENT_CODE", client);
        r.put("METHOD_NAME", "syncOrder");
        r.put("SCHEMA_NAME", "DSIP");
        r.put("PACKAGE_NAME", "PKG_ORDER");
        r.put("PROCEDURE_NAME", procedure);
        r.put("BIND_MODE", bindMode);
        r.put("RESULT_MODE", resultMode);
        r.put("TRANSACTION_MODE", txMode);
        r.put("ENABLED", enabled);
        return r;
    }

    private static List<ParamDefinition> params(ParamDefinition... defs) {
        List<ParamDefinition> list = new ArrayList<>();
        Collections.addAll(list, defs);
        return list;
    }

    private static ParamDefinition param(String name, Direction direction,
                                         String sqlType, boolean required) {
        return new ParamDefinition(name, direction, sqlType, null, required);
    }

    /** 只实现解析器用到的两个查询方法，避免单元测试依赖真实数据库。 */
    private static final class FakeJdbc extends JdbcTemplate {

        private final Map<String, Map<String, Object>> methods = new HashMap<>();
        private final Map<String, List<ParamDefinition>> params = new HashMap<>();

        void method(String client, String methodName, Map<String, Object> row) {
            methods.put(client + '|' + methodName, row);
        }

        void params(String client, String methodName, List<ParamDefinition> defs) {
            params.put(client + '|' + methodName, defs);
        }

        @Override
        public List<Map<String, Object>> queryForList(String sql, Object... args) {
            if (sql.contains("FROM SP_METHOD_CONFIG")) {
                Map<String, Object> row = methods.get(args[0] + "|" + args[1]);
                return row == null ? Collections.emptyList() : Collections.singletonList(row);
            }
            throw new UnsupportedOperationException("unexpected query: " + sql);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
            if (sql.contains("FROM SP_PARAM_DEF")) {
                List<ParamDefinition> list = params.get(args[0] + "|" + args[1]);
                return (List<T>) (list == null ? Collections.emptyList() : list);
            }
            throw new UnsupportedOperationException("unexpected query: " + sql);
        }
    }
}