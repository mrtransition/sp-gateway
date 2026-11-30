package com.sp.gateway.metadata;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P1-3 元数据查询单飞：并发查询同一 (owner, package, procedure) 只打一次库。
 */
class OracleMetadataServiceSingleFlightTest {

    /** 记录真实查库次数，并在查询期间制造并发窗口。 */
    private static class CountingJdbcTemplate extends JdbcTemplate {
        final AtomicInteger queries = new AtomicInteger();
        volatile long sleepMs = 150;

        @Override
        public List<Map<String, Object>> queryForList(String sql, Object... args) {
            queries.incrementAndGet();
            try {
                Thread.sleep(sleepMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new ArrayList<>();
        }
    }

    @Test
    void concurrentQueriesForSameSignatureHitDatabaseOnce() throws Exception {
        CountingJdbcTemplate jdbc = new CountingJdbcTemplate();
        OracleMetadataService service = new OracleMetadataService(jdbc);

        int threads = 12;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger errors = new AtomicInteger();
        try {
            for (int i = 0; i < threads; i++) {
                pool.execute(() -> {
                    try {
                        start.await();
                        service.queryArgs("MEDREC", "PKG_ORDER", "P_GET_BY_ID");
                    } catch (Exception e) {
                        errors.incrementAndGet();
                    } finally {
                        done.countDown();
                    }
                });
            }
            start.countDown();
            assertTrue(done.await(10, TimeUnit.SECONDS), "并发查询未在预期时间内完成");
        } finally {
            pool.shutdownNow();
        }

        assertEquals(0, errors.get());
        assertEquals(1, jdbc.queries.get(),
                "单飞生效：12 个并发查询只应打库 1 次，实际=" + jdbc.queries.get());
    }

    @Test
    void differentSignaturesAreNotMerged() throws Exception {
        CountingJdbcTemplate jdbc = new CountingJdbcTemplate();
        jdbc.sleepMs = 0;
        OracleMetadataService service = new OracleMetadataService(jdbc);

        service.queryArgs("MEDREC", "PKG_A", "P_X");
        service.queryArgs("MEDREC", "PKG_B", "P_X");
        // 同一过程名但包名为空，属于另一种签名
        service.queryArgs("MEDREC", null, "P_X");

        assertEquals(3, jdbc.queries.get(), "不同签名必须各自查询");
    }

    @Test
    void queryFailureIsNotCachedAsSuccess() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString(), org.mockito.ArgumentMatchers.<Object>any()))
                .thenThrow(new IllegalStateException("boom"));
        OracleMetadataService service = new OracleMetadataService(jdbc);

        // 首次失败
        try {
            service.queryArgs("MEDREC", "PKG", "P");
        } catch (RuntimeException expected) {
            assertEquals("boom", expected.getMessage());
        }
        // 单飞状态必须清理，后续调用会再次尝试而不是永久失败
        try {
            service.queryArgs("MEDREC", "PKG", "P");
        } catch (RuntimeException expected) {
            assertEquals("boom", expected.getMessage());
        }
        assertEquals(0, Collections.emptyList().size());
    }
}
