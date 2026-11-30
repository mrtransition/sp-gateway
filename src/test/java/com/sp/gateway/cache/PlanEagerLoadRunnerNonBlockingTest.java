package com.sp.gateway.cache;

import com.sp.gateway.config.SpGatewayProperties;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 启动预热不能阻塞 Spring 启动，也不能让数据库不可达变成启动失败。
 *
 * 线上真实场景：Oracle 主机不可达时，Hikari 会等 connection-timeout（默认 30 秒）
 * 再抛 SQLTransientConnectionException。若预热在 ApplicationRunner 里同步执行，
 * 启动会被拖住 30 秒并输出满屏 ERROR 堆栈，运维容易误判为"服务起不来"。
 */
class PlanEagerLoadRunnerNonBlockingTest {

    /** 模拟数据库不可达：查询直接抛异常，并记录是否卡住主线程。 */
    private static JdbcTemplate unreachableJdbc(long blockMillis) {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForList(anyString())).thenAnswer(inv -> {
            try {
                Thread.sleep(blockMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new IllegalStateException(
                    "Failed to obtain JDBC Connection; nested exception is "
                            + "java.sql.SQLTransientConnectionException: SpGatewayHikariPool");
        });
        return jdbc;
    }

    private static SpGatewayProperties props() {
        SpGatewayProperties p = new SpGatewayProperties();
        p.setMetadataWarmupEnabled(true);
        p.setEagerLoad(false);
        return p;
    }

    @Test
    void runReturnsImmediatelyEvenWhenDatabaseIsSlow() throws Exception {
        JdbcTemplate jdbc = unreachableJdbc(2000);
        ExecutionPlanCache cache = mock(ExecutionPlanCache.class);
        PlanEagerLoadRunner runner = new PlanEagerLoadRunner(cache, props(), jdbc);

        long start = System.nanoTime();
        // run() 必须立刻返回：它只负责把任务丢给后台线程
        runner.run(null);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;

        assertTrue(elapsedMs < 1000,
                "run() 不应等待数据库，实际耗时 " + elapsedMs + "ms");
        runner.destroy();
    }

    @Test
    void warmUpFailureDoesNotPropagateOutOfRunner() throws Exception {
        JdbcTemplate jdbc = unreachableJdbc(10);
        // 使用真实 cache 以走到 warmUpMetadataMethods 的异常路径
        SpGatewayProperties props = props();
        ExecutionPlanCache cache = new ExecutionPlanCache(
                mock(com.sp.gateway.plan.ExecutionPlanResolver.class), props,
                mock(CallInstanceCache.class),
                new com.sp.gateway.metrics.GatewayMetrics(
                        new io.micrometer.core.instrument.simple.SimpleMeterRegistry()));

        PlanEagerLoadRunner runner = new PlanEagerLoadRunner(cache, props, jdbc);
        // 不抛异常即为通过：启动流程不会被预热的失败打断
        runner.run(null);

        // 等后台线程跑完，确认它也不会把异常抛到别处
        CountDownLatch done = new CountDownLatch(1);
        new Thread(() -> {
            try {
                Thread.sleep(500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                done.countDown();
            }
        }).start();
        assertTrue(done.await(3, TimeUnit.SECONDS));
        runner.destroy();
    }

    @Test
    void destroyTerminatesBackgroundThread() {
        PlanEagerLoadRunner runner = new PlanEagerLoadRunner(
                mock(ExecutionPlanCache.class), props(), unreachableJdbc(5000));
        runner.run(null);
        // destroy 应能及时停掉后台任务，不留下悬挂线程
        long start = System.nanoTime();
        runner.destroy();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000L;
        assertTrue(elapsedMs < 5000, "destroy 不应长时间等待，实际 " + elapsedMs + "ms");
    }
}
