package com.sp.gateway.refresh;

import com.sp.gateway.config.SpGatewayProperties;
import com.sp.gateway.executor.ProcedureExecutor;
import org.springframework.boot.actuate.endpoint.annotation.Endpoint;
import org.springframework.boot.actuate.endpoint.annotation.Selector;
import org.springframework.boot.actuate.endpoint.annotation.WriteOperation;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Actuator 自定义刷新端点：/actuator/sp-refresh
 * 配置变更后调用 POST /actuator/sp-refresh（全部）
 * 或 POST /actuator/sp-refresh/{methodName}（单个）。
 *
 * 注意 Spring Boot 2.7 的 {@code @Selector} 没有 required 属性：
 * 单个 selector 会被当成必填路径段，因此这里用 ALL_REMAINING，
 * 既支持 POST /actuator/sp-refresh（刷新全部），也支持 /actuator/sp-refresh/{methodName}。
 */
@Component
@Endpoint(id = "sp-refresh")
public class SpRefreshEndpoint {

    private final ProcedureExecutor executor;
    private final SpGatewayProperties properties;

    public SpRefreshEndpoint(ProcedureExecutor executor, SpGatewayProperties properties) {
        this.executor = executor;
        this.properties = properties;
    }

    @WriteOperation
    public Map<String, Object> refresh(
            @Selector(match = Selector.Match.ALL_REMAINING) String[] methodName) {
        Map<String, Object> resp = new LinkedHashMap<>();
        if (!properties.isRefreshEndpointEnabled()) {
            resp.put("error", "refresh endpoint disabled");
            return resp;
        }
        // Spring Boot 2.7 的 @Selector 没有 required 属性：单个 selector 必须是必填路径段，
        // 用 ALL_REMAINING 才能同时支持 /sp-refresh 与 /sp-refresh/{methodName}。
        String name = methodName == null ? null : String.join("/", methodName).trim();
        if (name == null || name.isEmpty() || "*".equals(name)) {
            executor.invalidateAll();
            resp.put("refreshed", "ALL");
        } else {
            executor.invalidate(name);
            resp.put("refreshed", name);
        }
        return resp;
    }
}
