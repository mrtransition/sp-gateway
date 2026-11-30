package com.sp.gateway.admin.service;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Oracle 10g 兼容分页：确认生成的是 ROWNUM 两层包裹，而不是 12c 的 OFFSET/FETCH。
 *
 * 重点防 ROWNUM 分页的经典错误写法：
 * {@code WHERE ROWNUM > ? AND ROWNUM <= ?} —— 第一层过滤后 ROWNUM 从 1 重新计数，
 * 结果永远是空集合。这里用参数值断言把正确的"先截上界、再滤下界"固定下来。
 */
class MethodConfigServicePagingTest {

    private static JdbcTemplate jdbc() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), any(Class.class), any(Object[].class)))
                .thenReturn(100L);
        when(jdbc.query(anyString(), any(Object[].class), any(RowMapper.class)))
                .thenReturn(Collections.emptyList());
        return jdbc;
    }

    @SuppressWarnings("unchecked")
    private static String capturedPageSql(JdbcTemplate jdbc) {
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).query(sql.capture(), args.capture(), any(RowMapper.class));
        // 取最后一次分页查询（最后一次 query 调用）
        return sql.getValue();
    }

    @SuppressWarnings("unchecked")
    private static Object[] capturedPageArgs(JdbcTemplate jdbc) {
        ArgumentCaptor<String> sql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<Object[]> args = ArgumentCaptor.forClass(Object[].class);
        verify(jdbc).query(sql.capture(), args.capture(), any(RowMapper.class));
        return args.getValue();
    }

    @Test
    void listUsesRownumPagingNotOffsetFetch() {
        JdbcTemplate jdbc = jdbc();
        MethodConfigService service = new MethodConfigService(jdbc, null, null);

        service.list(null, null, null, 2, 20);

        String sql = capturedPageSql(jdbc).toUpperCase();
        assertTrue(sql.contains("ROWNUM"), "10g 兼容分页必须用 ROWNUM：" + sql);
        assertFalse(sql.contains("OFFSET"), "不得使用 12c 的 OFFSET：" + sql);
        assertFalse(sql.contains("FETCH NEXT"), "不得使用 12c 的 FETCH NEXT：" + sql);

        // 结构必须是两层包裹：内层截上界，外层滤下界
        assertTrue(sql.contains("WHERE ROWNUM <= ?"), "内层应先按上界截断：" + sql);
        assertTrue(sql.contains("WHERE SP_RN > ?"), "外层再按偏移过滤：" + sql);

        // 参数顺序必须是 [上界, 偏移]，而不是 [偏移, 条数]
        Object[] pageArgs = capturedPageArgs(jdbc);
        assertEquals(2, pageArgs.length, "分页参数应有 2 个");
        assertEquals(40L, ((Number) pageArgs[0]).longValue(), "第 2 页 20 条：上界应为 40");
        assertEquals(20L, ((Number) pageArgs[1]).longValue(), "第 2 页 20 条：偏移应为 20");
    }

    @Test
    void firstPageHasZeroOffset() {
        JdbcTemplate jdbc = jdbc();
        MethodConfigService service = new MethodConfigService(jdbc, null, null);

        service.list(null, null, null, 1, 10);

        Object[] pageArgs = capturedPageArgs(jdbc);
        assertEquals(10L, ((Number) pageArgs[0]).longValue(), "首页上界 = 条数");
        assertEquals(0L, ((Number) pageArgs[1]).longValue(), "首页偏移 = 0");
    }

    @Test
    void filterArgsComeBeforePagingArgs() {
        JdbcTemplate jdbc = jdbc();
        MethodConfigService service = new MethodConfigService(jdbc, null, null);

        // 带调用方筛选 + 关键字，确认筛选参数在前、分页参数在后
        service.list("APP_A", "order", true, 1, 5);

        Object[] pageArgs = capturedPageArgs(jdbc);
        // 1 个 client + 3 个 LIKE + 1 个 ENABLED + 2 个分页
        assertEquals(7, pageArgs.length, "筛选参数必须排在分页参数之前");
        assertEquals(5L, ((Number) pageArgs[5]).longValue());
        assertEquals(0L, ((Number) pageArgs[6]).longValue());
    }

    @Test
    void effectiveListAlsoUsesRownumPaging() {
        JdbcTemplate jdbc = jdbc();
        MethodConfigService service = new MethodConfigService(jdbc, null, null);

        service.listEffective("APP_A", null, null, 3, 10);

        String sql = capturedPageSql(jdbc).toUpperCase();
        assertTrue(sql.contains("ROWNUM"), sql);
        assertFalse(sql.contains("OFFSET"), sql);

        Object[] pageArgs = capturedPageArgs(jdbc);
        int n = pageArgs.length;
        assertEquals(30L, ((Number) pageArgs[n - 2]).longValue(), "第 3 页 10 条：上界应为 30");
        assertEquals(20L, ((Number) pageArgs[n - 1]).longValue(), "第 3 页 10 条：偏移应为 20");
    }
}
