package com.sp.gateway.admin.service;

import com.sp.gateway.admin.dto.ParamDefRequest;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 参数插入必须同时兼容两类库结构：
 * <ul>
 *   <li>12c+ 存量库：SP_PARAM_DEF.ID 是 IDENTITY 列，没有 SEQ_SP_PARAM_DEF；</li>
 *   <li>10g 兼容库：ID 非自增，靠 SEQ_SP_PARAM_DEF 取值。</li>
 * </ul>
 * 硬编码任一种都会让另一类库无法保存配置——这是本轮修复的真实线上回归。
 */
class MethodConfigServiceInsertParamsTest {

    /** 记录 update 的 SQL 与绑定参数，并可配置"库里有没有序列"。 */
    private static class RecordingJdbcTemplate extends JdbcTemplate {
        final List<String> sqls = new ArrayList<>();
        final List<Object[]> args = new ArrayList<>();
        final boolean sequenceExists;

        RecordingJdbcTemplate(boolean sequenceExists) {
            this.sequenceExists = sequenceExists;
        }

        @Override
        public int update(String sql, Object... args) {
            sqls.add(sql);
            this.args.add(args);
            return 1;
        }

        @Override
        public int update(String sql) {
            sqls.add(sql);
            this.args.add(new Object[0]);
            return 1;
        }

        @Override
        public <T> T queryForObject(String sql, Class<T> requiredType, Object... args) {
            // 序列探测查询
            long count = (sequenceExists && sql.contains("USER_SEQUENCES")) ? 1L : 0L;
            return requiredType.cast(Long.valueOf(count));
        }

        @Override
        public <T> T queryForObject(String sql, Class<T> requiredType) {
            long count = (sequenceExists && sql.contains("USER_SEQUENCES")) ? 1L : 0L;
            return requiredType.cast(Long.valueOf(count));
        }

        @Override
        public <T> List<T> query(String sql, Object[] args, RowMapper<T> rowMapper) {
            return Collections.emptyList();
        }
    }

    private static ParamDefRequest param(String name, String apiName, String dir, String type,
                                         Integer pos, boolean required) {
        ParamDefRequest p = new ParamDefRequest();
        p.setParamName(name);
        p.setApiName(apiName);
        p.setParamDirection(dir);
        p.setSqlType(type);
        p.setPosition(pos);
        p.setRequired(required);
        return p;
    }

    private static MethodConfigService service(RecordingJdbcTemplate jdbc) {
        return new MethodConfigService(jdbc, null, null);
    }

    private static void invokeInsertParams(MethodConfigService service, List<ParamDefRequest> params) {
        try {
            Method m = MethodConfigService.class
                    .getDeclaredMethod("insertParams", String.class, String.class, List.class);
            m.setAccessible(true);
            m.invoke(service, "*", "syncOrder", params);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 只统计真正的 INSERT（忽略序列探测之外的 update）。 */
    private static List<String> inserts(RecordingJdbcTemplate jdbc) {
        List<String> out = new ArrayList<>();
        for (String s : jdbc.sqls) {
            if (s != null && s.contains("INSERT INTO SP_PARAM_DEF")) {
                out.add(s);
            }
        }
        return out;
    }

    private static List<Object[]> insertArgs(RecordingJdbcTemplate jdbc) {
        List<Object[]> out = new ArrayList<>();
        for (int i = 0; i < jdbc.sqls.size(); i++) {
            String s = jdbc.sqls.get(i);
            if (s != null && s.contains("INSERT INTO SP_PARAM_DEF")) {
                out.add(jdbc.args.get(i));
            }
        }
        return out;
    }

    @Test
    void identityTableDoesNotReferenceSequence() {
        // 存量 12c 库：没有序列 → 不能写 NEXTVAL（否则 ORA-02289）
        RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate(false);
        invokeInsertParams(service(jdbc), Collections.singletonList(
                param("P_A", null, "IN", "NUMBER", 1, true)));

        List<String> insertSql = inserts(jdbc);
        assertEquals(1, insertSql.size());
        String sql = insertSql.get(0);
        assertFalse(sql.contains("SEQ_SP_PARAM_DEF"),
                "IDENTITY 库不得引用序列（会 ORA-02289）：" + sql);
        assertFalse(sql.contains("(ID,"), "IDENTITY 库不应显式写 ID：" + sql);
        assertEquals(9, insertArgs(jdbc).get(0).length, "IDENTITY 分支占位符应为 9 个（CLIENT..REQUIRED）");
        assertEquals(9, placeholderCount(sql),
                "SQL 占位符个数必须与绑定参数个数一致：#" + sql);
    }

    @Test
    void sequenceTableUsesNextvalForId() {
        // 10g 兼容库：有序列 → 显式取 NEXTVAL（ID 非自增）
        RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate(true);
        invokeInsertParams(service(jdbc), Collections.singletonList(
                param("P_A", null, "IN", "NUMBER", 1, true)));

        List<String> insertSql = inserts(jdbc);
        assertEquals(1, insertSql.size());
        String sql = insertSql.get(0);
        assertTrue(sql.contains("SEQ_SP_PARAM_DEF.NEXTVAL"),
                "10g 库必须显式取序列：" + sql);
        assertTrue(sql.contains("(ID,"), "应显式写 ID 列：" + sql);
        assertEquals(9, insertArgs(jdbc).get(0).length, "序列分支占位符应为 9 个（NEXTVAL 不占位）");
    }

    @Test
    void apiNameAndApiTypeArePersisted() {
        RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate(false);
        invokeInsertParams(service(jdbc), Collections.singletonList(
                param("P_ID", "orderId", "IN", "VARCHAR2", 1, true)));

        String sql = inserts(jdbc).get(0);
        assertTrue(sql.contains("API_NAME"), sql);
        assertTrue(sql.contains("API_TYPE"), sql);

        Object[] args = insertArgs(jdbc).get(0);
        // 列序：CLIENT, METHOD, PARAM_NAME, API_NAME, DIRECTION, SQL_TYPE, API_TYPE, POSITION, REQUIRED
        assertEquals("P_ID", args[2]);
        assertEquals("orderId", args[3], "对外参数名必须落库");
    }

    @Test
    void blankApiNameIsStoredAsNull() {
        RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate(false);
        invokeInsertParams(service(jdbc), Collections.singletonList(
                param("P_ID", "   ", "IN", "VARCHAR2", 1, true)));

        Object[] args = insertArgs(jdbc).get(0);
        org.junit.jupiter.api.Assertions.assertNull(args[3],
                "留空应存 NULL（等价于与过程名相同），避免两列同值冗余");
    }

    @Test
    void positionDefaultsToSequenceOrder() {
        RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate(false);
        invokeInsertParams(service(jdbc), Arrays.asList(
                param("A", null, "IN", "VARCHAR2", null, false),
                param("B", null, "IN", "VARCHAR2", null, false)));

        List<Object[]> a = insertArgs(jdbc);
        assertEquals(1, ((Number) a.get(0)[7]).intValue(), "POSITION 未填时应补 1");
        assertEquals(2, ((Number) a.get(1)[7]).intValue(), "POSITION 未填时应补 2");
    }

    @Test
    void requiredFlagIsMappedToYN() {
        RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate(false);
        invokeInsertParams(service(jdbc), Arrays.asList(
                param("A", null, "IN", "VARCHAR2", 1, true),
                param("B", null, "OUT", "VARCHAR2", 2, false)));

        List<Object[]> a = insertArgs(jdbc);
        assertEquals("Y", a.get(0)[8]);
        assertEquals("N", a.get(1)[8]);
    }

    @Test
    void sequenceProbeIsCachedAcrossCalls() {
        RecordingJdbcTemplate jdbc = new RecordingJdbcTemplate(true);
        MethodConfigService svc = service(jdbc);
        invokeInsertParams(svc, Collections.singletonList(param("A", null, "IN", "VARCHAR2", 1, false)));
        int probeCallsBefore = countProbes(jdbc);
        invokeInsertParams(svc, Collections.singletonList(param("B", null, "IN", "VARCHAR2", 1, false)));
        int probeCallsAfter = countProbes(jdbc);

        assertEquals(probeCallsBefore, probeCallsAfter,
                "序列探测结果必须缓存，不能每次插入都查 USER_SEQUENCES");
    }

    /** 统计 SQL 里的 ? 个数，用于校验占位符与绑定参数一致。 */
    private static int placeholderCount(String sql) {
        int n = 0;
        for (int i = 0; i < sql.length(); i++) {
            if (sql.charAt(i) == '?') {
                n++;
            }
        }
        return n;
    }

    private static int countProbes(RecordingJdbcTemplate jdbc) {
        int n = 0;
        for (String s : jdbc.sqls) {
            if (s != null && s.contains("USER_SEQUENCES")) {
                n++;
            }
        }
        return n;
    }
}
