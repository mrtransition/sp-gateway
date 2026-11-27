package com.sp.gateway.cache;

import com.sp.gateway.config.SpGatewayProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 启动预加载：sp-gateway.eager-load=true 时为所有 ENABLED='Y' 的方法建立执行计划。
 *
 * 之前 eagerLoadAll 只是一段无人调用的方法，配置项写了也不生效。
 * 现在由 ApplicationRunner 在上下文就绪后触发；单条配置异常只记告警，
 * 不阻断服务启动，避免一条坏配置导致整个网关不可用。
 */
@Component
public class PlanEagerLoadRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(PlanEagerLoadRunner.class);

    private final ExecutionPlanCache planCache;
    private final SpGatewayProperties properties;
    private final JdbcTemplate configJdbcTemplate;

    public PlanEagerLoadRunner(ExecutionPlanCache planCache,
                               SpGatewayProperties properties,
                               @Qualifier("configJdbcTemplate") JdbcTemplate configJdbcTemplate) {
        this.planCache = planCache;
        this.properties = properties;
        this.configJdbcTemplate = configJdbcTemplate;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (!properties.isEagerLoad()) {
            return;
        }
        log.info("Eager loading execution plans (sp-gateway.eager-load=true)");
        planCache.eagerLoadAll(configJdbcTemplate);
    }
}