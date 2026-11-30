package com.sp.gateway.cache;

import com.sp.gateway.config.SpGatewayProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * 启动预加载与元数据预热（P1-3）。
 *
 * <p>两项都是**可选的启动增强**，因此全部在独立后台线程执行，不占用 Spring 启动主线程：
 * 数据库暂时不可达时，日志只出现一条告警，服务照常完成启动并对外提供
 * {@code /actuator/health}，等数据库恢复后下一次调用按需加载。
 *
 * <p>旧实现在 {@code ApplicationRunner} 里同步等待，数据库不可达时会把启动
 * 拖住 30 秒（Hikari 连接超时）并打印 ERROR 堆栈，容易被误判为服务启动失败。
 */
@Component
@Order(100)
public class PlanEagerLoadRunner implements ApplicationRunner, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(PlanEagerLoadRunner.class);

    private final ExecutionPlanCache planCache;
    private final SpGatewayProperties properties;
    private final JdbcTemplate configJdbcTemplate;
    /** 单线程 daemon：预热只做一遍，不需要并发。 */
    private final ExecutorService bootstrapExecutor;

    public PlanEagerLoadRunner(ExecutionPlanCache planCache,
                               SpGatewayProperties properties,
                               @Qualifier("configJdbcTemplate") JdbcTemplate configJdbcTemplate) {
        this.planCache = planCache;
        this.properties = properties;
        this.configJdbcTemplate = configJdbcTemplate;
        this.bootstrapExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "sp-bootstrap-warmup");
            t.setDaemon(true);
            return t;
        });
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!properties.isEagerLoad() && !properties.isMetadataWarmupEnabled()) {
            return;
        }
        try {
            bootstrapExecutor.execute(this::doBootstrap);
        } catch (RejectedExecutionException e) {
            log.debug("Bootstrap warm-up skipped: executor already shut down");
        }
    }

    /** 后台执行，异常只记告警，绝不影响启动结果。 */
    private void doBootstrap() {
        try {
            if (properties.isEagerLoad()) {
                log.info("Eager loading execution plans (sp-gateway.eager-load=true)");
                planCache.eagerLoadAll(configJdbcTemplate);
            }
            if (properties.isMetadataWarmupEnabled()) {
                log.info("Warming up METADATA-mode methods (sp-gateway.metadata-warmup-enabled=true)");
                int ok = planCache.warmUpMetadataMethods(configJdbcTemplate);
                log.info("Metadata warm-up completed, {} methods ready", ok);
            }
        } catch (Throwable t) {
            // 预热是增强项：任何失败都只降级为告警，不能冒泡成启动失败
            log.warn("Startup warm-up skipped ({}). Service is available; "
                    + "execution plans will load on first call.", describe(t));
        }
    }

    private static String describe(Throwable t) {
        String msg = t.getMessage();
        if (msg == null) {
            return t.getClass().getSimpleName();
        }
        // 堆栈很长（Hikari/Oracle 多层嵌套），日志只保留首行便于定位
        int nl = msg.indexOf('\n');
        return nl > 0 ? msg.substring(0, nl) : msg;
    }

    @Override
    public void destroy() {
        bootstrapExecutor.shutdownNow();
        try {
            bootstrapExecutor.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
