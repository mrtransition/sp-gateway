package com.sp.gateway.config;

import com.sp.gateway.plan.ResultKeyStyle;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 网关配置属性。
 */
@ConfigurationProperties(prefix = "sp-gateway")
public class SpGatewayProperties {

    /** 执行计划缓存条目 TTL（秒），<=0 表示不自动过期，仅手动刷新。 */
    private long planCacheTtlSeconds = 0;

    /** 是否在启动时预加载全部启用的执行计划。 */
    private boolean eagerLoad = false;

    /** Actuator 刷新端点是否启用。 */
    private boolean refreshEndpointEnabled = true;

    /**
     * 返回结果中 OUT 参数键的命名风格。
     * camel：P_RESULT → pResult（默认，与游标列名风格统一）；
     * original：保留配置里的原始参数名，兼容按大写键名取值的既有调用方。
     */
    private String resultKeyStyle = "camel";

    public long getPlanCacheTtlSeconds() { return planCacheTtlSeconds; }
    public void setPlanCacheTtlSeconds(long planCacheTtlSeconds) { this.planCacheTtlSeconds = planCacheTtlSeconds; }
    public boolean isEagerLoad() { return eagerLoad; }
    public void setEagerLoad(boolean eagerLoad) { this.eagerLoad = eagerLoad; }
    public boolean isRefreshEndpointEnabled() { return refreshEndpointEnabled; }
    public void setRefreshEndpointEnabled(boolean refreshEndpointEnabled) { this.refreshEndpointEnabled = refreshEndpointEnabled; }
    public String getResultKeyStyle() { return resultKeyStyle; }
    public void setResultKeyStyle(String resultKeyStyle) { this.resultKeyStyle = resultKeyStyle; }

    /** 解析命名风格：非 original 一律按 camel 处理，避免配置写错导致启动失败。 */
    public ResultKeyStyle resolveResultKeyStyle() {
        if (resultKeyStyle != null && "original".equalsIgnoreCase(resultKeyStyle.trim())) {
            return ResultKeyStyle.ORIGINAL;
        }
        return ResultKeyStyle.CAMEL;
    }
}
