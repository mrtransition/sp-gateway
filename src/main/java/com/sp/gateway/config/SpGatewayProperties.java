package com.sp.gateway.config;

import com.sp.gateway.plan.ConfigKey;
import com.sp.gateway.plan.ResultKeyStyle;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 网关配置属性。
 */
@ConfigurationProperties(prefix = "sp-gateway")
public class SpGatewayProperties {

    /** 执行计划缓存条目 TTL（秒），<=0 表示不自动过期，仅手动刷新。 */
    private long planCacheTtlSeconds = 0;

    /** 执行计划缓存条目数上限（有界化，防止调用方 × 方法组合长期增长）。 */
    private long planCacheMaxSize = 2000;

    /** SimpleJdbcCall 实例缓存条目数上限。 */
    private long callCacheMaxSize = 512;

    /** SimpleJdbcCall 实例缓存空闲过期（秒），<=0 表示不按访问时间过期（仍有数量上限）。 */
    private long callCacheExpireSeconds = 0;

    /**
     * 存储过程语句级超时（秒），0 表示不设置（沿用 JDBC/JdbcTemplate 默认）。
     * 按方法维度的覆盖值见 {@link #methodQueryTimeouts}。
     */
    private int queryTimeoutSeconds = 0;

    /**
     * 按方法的语句级超时覆盖，键为 {@code 调用方编码.方法名}，例如：
     * <pre>
     * sp-gateway.method-query-timeouts[*.syncOrder]=30
     * sp-gateway.method-query-timeouts[APP_A.reportBig]=120
     * </pre>
     * 值必须为正整数秒；非法值按默认值处理并记录告警。
     */
    private Map<String, String> methodQueryTimeouts = new LinkedHashMap<>();

    /** 归一化查找表的缓存（配置绑定完成后只读，按源 Map 引用失效）。 */
    private transient Map<String, String> normalizedCache;
    private transient Map<String, String> normalizedCacheSource;

    /**
     * 是否把存储过程回填的错误码识别为失败（默认开启）。
     *
     * Oracle 过程常用 {@code O_ERR_CODE := SQLCODE} 的方式回报错误，此时 JDBC 层
     * 不会抛异常。关闭后网关退化为“只看 JDBC 是否抛异常”的旧行为，
     * 过程内部失败会表现为空结果集。
     */
    private boolean detectReportedError = true;

    /**
     * 视为“成功”的错误码集合（默认 0 与 -1）。
     *
     * 不同过程对“无错误”的约定不一致：有的回填 0，有的回填 -1 或空值。
     * 只要错误码命中该集合就不判定为失败；空值与 null 也一律视为成功。
     */
    private java.util.List<String> successErrorCodes = new java.util.ArrayList<>(
            java.util.Arrays.asList("0", "-1"));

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

    // ------------------------------------------------------------------
    // P1-1：缓存失效原子化
    // ------------------------------------------------------------------

    /**
     * 刷新策略。
     * <ul>
     *   <li>{@code version}（默认）：递增计划版本号，旧条目自然不再被命中，新请求各自加载新版本，
     *       不做整体清除，命中率不会断崖式下跌。</li>
     *   <li>{@code clear}：兼容旧行为，直接清除全部缓存（会造成瞬时回源）。</li>
     * </ul>
     */
    private String refreshStrategy = "version";

    /**
     * stale-while-revalidate 的容忍窗口（秒），0 表示关闭。
     *
     * 大于 0 时，版本切换后的短期内若新版本尚未加载成功，允许继续用旧版本的计划，
     * 同时后台异步重建，避免版本切换瞬间的等待放大。
     */
    private long staleWhileRevalidateSeconds = 0;

    // ------------------------------------------------------------------
    // P1-2：调用方身份兜底校验
    // ------------------------------------------------------------------

    /**
     * 调用方校验模式：
     * <ul>
     *   <li>{@code off}（默认）：不校验，依赖上游鉴权网关强制注入 {@code X-Client-Code}。</li>
     *   <li>{@code whitelist}：只允许 {@link #clientWhitelist} 中的调用方编码，
     *       或配置表中确实存在专属/公共配置的调用方编码。</li>
     *   <li>{@code secret}：在 whitelist 基础上，要求请求头携带与调用方匹配的共享密钥。</li>
     * </ul>
     */
    private String clientAuthMode = "off";

    /** 允许的调用方编码列表（{@code clientAuthMode=whitelist/secret} 时生效，大小写不敏感）。 */
    private java.util.List<String> clientWhitelist = new java.util.ArrayList<>();

    /** 允许访问的调用方专属配置（{@code clientAuthMode=whitelist/secret} 时的补充来源）。 */
    private boolean clientWhitelistFromConfig = true;

    /**
     * 调用方共享密钥，键为调用方编码，值为密钥。
     * <pre>
     * sp-gateway.client-secrets[APP_A]=s3cr3t
     * </pre>
     */
    private Map<String, String> clientSecrets = new LinkedHashMap<>();

    /** 承载共享密钥的请求头名称。 */
    private String clientSecretHeader = "X-Client-Secret";

    // ------------------------------------------------------------------
    // P1-3：元数据查询单飞与预热
    // ------------------------------------------------------------------

    /** 是否对元数据/计划加载做单飞（同一 key 并发只查一次）。 */
    private boolean singleFlightEnabled = true;

    /** 元数据异步预热：是否在启动后对 METADATA 模式方法批量预热。 */
    private boolean metadataWarmupEnabled = true;

    /** 元数据预热并发度。 */
    private int metadataWarmupThreads = 2;

    public long getPlanCacheTtlSeconds() { return planCacheTtlSeconds; }
    public void setPlanCacheTtlSeconds(long planCacheTtlSeconds) { this.planCacheTtlSeconds = planCacheTtlSeconds; }
    public long getPlanCacheMaxSize() { return planCacheMaxSize; }
    public void setPlanCacheMaxSize(long planCacheMaxSize) { this.planCacheMaxSize = planCacheMaxSize; }
    public long getCallCacheMaxSize() { return callCacheMaxSize; }
    public void setCallCacheMaxSize(long callCacheMaxSize) { this.callCacheMaxSize = callCacheMaxSize; }
    public long getCallCacheExpireSeconds() { return callCacheExpireSeconds; }
    public void setCallCacheExpireSeconds(long callCacheExpireSeconds) { this.callCacheExpireSeconds = callCacheExpireSeconds; }
    public int getQueryTimeoutSeconds() { return queryTimeoutSeconds; }
    public void setQueryTimeoutSeconds(int queryTimeoutSeconds) { this.queryTimeoutSeconds = queryTimeoutSeconds; }
    public Map<String, String> getMethodQueryTimeouts() { return methodQueryTimeouts; }
    public void setMethodQueryTimeouts(Map<String, String> methodQueryTimeouts) {
        this.methodQueryTimeouts = methodQueryTimeouts == null ? new LinkedHashMap<>() : methodQueryTimeouts;
        this.normalizedCache = null;
        this.normalizedCacheSource = null;
    }
    public boolean isEagerLoad() { return eagerLoad; }
    public void setEagerLoad(boolean eagerLoad) { this.eagerLoad = eagerLoad; }
    public boolean isDetectReportedError() { return detectReportedError; }
    public void setDetectReportedError(boolean detectReportedError) { this.detectReportedError = detectReportedError; }
    public java.util.List<String> getSuccessErrorCodes() { return successErrorCodes; }
    public void setSuccessErrorCodes(java.util.List<String> successErrorCodes) {
        this.successErrorCodes = successErrorCodes == null ? new java.util.ArrayList<String>() : successErrorCodes;
    }
    public boolean isRefreshEndpointEnabled() { return refreshEndpointEnabled; }
    public void setRefreshEndpointEnabled(boolean refreshEndpointEnabled) { this.refreshEndpointEnabled = refreshEndpointEnabled; }
    public String getResultKeyStyle() { return resultKeyStyle; }
    public void setResultKeyStyle(String resultKeyStyle) { this.resultKeyStyle = resultKeyStyle; }

    public String getRefreshStrategy() { return refreshStrategy; }
    public void setRefreshStrategy(String refreshStrategy) { this.refreshStrategy = refreshStrategy; }
    public long getStaleWhileRevalidateSeconds() { return staleWhileRevalidateSeconds; }
    public void setStaleWhileRevalidateSeconds(long staleWhileRevalidateSeconds) {
        this.staleWhileRevalidateSeconds = staleWhileRevalidateSeconds;
    }
    public String getClientAuthMode() { return clientAuthMode; }
    public void setClientAuthMode(String clientAuthMode) { this.clientAuthMode = clientAuthMode; }
    public java.util.List<String> getClientWhitelist() { return clientWhitelist; }
    public void setClientWhitelist(java.util.List<String> clientWhitelist) {
        this.clientWhitelist = clientWhitelist == null ? new java.util.ArrayList<String>() : clientWhitelist;
    }
    public boolean isClientWhitelistFromConfig() { return clientWhitelistFromConfig; }
    public void setClientWhitelistFromConfig(boolean clientWhitelistFromConfig) {
        this.clientWhitelistFromConfig = clientWhitelistFromConfig;
    }
    public Map<String, String> getClientSecrets() { return clientSecrets; }
    public void setClientSecrets(Map<String, String> clientSecrets) {
        this.clientSecrets = clientSecrets == null ? new LinkedHashMap<String, String>() : clientSecrets;
    }
    public String getClientSecretHeader() { return clientSecretHeader; }
    public void setClientSecretHeader(String clientSecretHeader) { this.clientSecretHeader = clientSecretHeader; }
    public boolean isSingleFlightEnabled() { return singleFlightEnabled; }
    public void setSingleFlightEnabled(boolean singleFlightEnabled) { this.singleFlightEnabled = singleFlightEnabled; }
    public boolean isMetadataWarmupEnabled() { return metadataWarmupEnabled; }
    public void setMetadataWarmupEnabled(boolean metadataWarmupEnabled) { this.metadataWarmupEnabled = metadataWarmupEnabled; }
    public int getMetadataWarmupThreads() { return metadataWarmupThreads; }
    public void setMetadataWarmupThreads(int metadataWarmupThreads) { this.metadataWarmupThreads = metadataWarmupThreads; }

    /**
     * 归一化的刷新策略：非 clear 一律按 version 处理，避免写错导致启动失败。
     */
    public boolean isVersionedRefresh() {
        return refreshStrategy == null || !"clear".equalsIgnoreCase(refreshStrategy.trim());
    }

    /** 归一化的调用方校验模式：未知值按 off 处理（不因为配置笔误而拒绝全部请求）。 */
    public String resolveClientAuthMode() {
        if (clientAuthMode == null) {
            return "off";
        }
        String v = clientAuthMode.trim().toLowerCase(java.util.Locale.ROOT);
        if ("whitelist".equals(v) || "secret".equals(v)) {
            return v;
        }
        return "off";
    }

    /** 调用方编码白名单（已归一化大写，去空）。 */
    public java.util.Set<String> resolveClientWhitelist() {
        java.util.Set<String> set = new java.util.LinkedHashSet<>();
        if (clientWhitelist != null) {
            for (String c : clientWhitelist) {
                if (c != null && !c.trim().isEmpty()) {
                    set.add(ConfigKey.normalizeClient(c));
                }
            }
        }
        return set;
    }

    /** 取某调用方的共享密钥；未配置返回 null。 */
    public String resolveClientSecret(String clientCode) {
        if (clientSecrets == null || clientSecrets.isEmpty() || clientCode == null) {
            return null;
        }
        String want = ConfigKey.normalizeClient(clientCode);
        for (Map.Entry<String, String> e : clientSecrets.entrySet()) {
            if (e.getKey() != null && want.equals(ConfigKey.normalizeClient(e.getKey()))) {
                return e.getValue();
            }
        }
        return null;
    }

    /** 解析命名风格：非 original 一律按 camel 处理，避免配置写错导致启动失败。 */
    public ResultKeyStyle resolveResultKeyStyle() {
        if (resultKeyStyle != null && "original".equalsIgnoreCase(resultKeyStyle.trim())) {
            return ResultKeyStyle.ORIGINAL;
        }
        return ResultKeyStyle.CAMEL;
    }

    /**
     * 判断过程回填的错误码是否代表“成功”。
     *
     * null、空白、以及 {@link #successErrorCodes} 中的任一值都视为成功。
     * 典型约定：0 表示成功；部分过程用 -1 或空值表示成功，可通过配置扩展。
     */
    public boolean isReportedSuccess(String reportedCode) {
        if (reportedCode == null) {
            return true;
        }
        String code = reportedCode.trim();
        if (code.isEmpty()) {
            return true;
        }
        if (successErrorCodes == null || successErrorCodes.isEmpty()) {
            return "0".equals(code) || "-1".equals(code);
        }
        for (String ok : successErrorCodes) {
            if (ok != null && ok.trim().equalsIgnoreCase(code)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 解析某次调用应使用的语句级超时（秒）。
     *
     * 查找顺序：请求调用方专属键 → 实际命中配置行（含回退到 '*')键 → 全局默认。
     * 键名为 {@code CLIENT.METHOD}，调用方编码按 {@link ConfigKey#normalizeClient} 归一
     * （配置里写成 app_a 也能匹配 APP_A）。方法名大小写敏感，仅做 trim。
     *
     * @return 超时秒数；0 表示不设置
     */
    public int resolveQueryTimeoutSeconds(String requestedClientCode, String resolvedClientCode, String methodName) {
        Map<String, String> normalized = normalizedTimeouts();
        if (!normalized.isEmpty() && methodName != null) {
            String method = methodName.trim();
            Integer hit = lookupTimeout(normalized, ConfigKey.normalizeClient(requestedClientCode) + '.' + method);
            if (hit == null && resolvedClientCode != null) {
                hit = lookupTimeout(normalized, ConfigKey.normalizeClient(resolvedClientCode) + '.' + method);
            }
            if (hit != null) {
                return hit;
            }
        }
        return queryTimeoutSeconds > 0 ? queryTimeoutSeconds : 0;
    }

    /** 归一化后的查找表：调用方编码统一大写，避免配置里的大小写差异导致漏配。 */
    private Map<String, String> normalizedTimeouts() {
        Map<String, String> raw = methodQueryTimeouts;
        if (raw == normalizedCacheSource && normalizedCache != null) {
            return normalizedCache;
        }
        Map<String, String> normalized = new LinkedHashMap<>();
        if (raw != null) {
            for (Map.Entry<String, String> e : raw.entrySet()) {
                String k = e.getKey();
                if (k == null) {
                    continue;
                }
                int dot = k.indexOf('.');
                if (dot <= 0 || dot == k.length() - 1) {
                    // 格式不合法（缺少 调用方.方法名）：忽略并保留原始值以便日志排查
                    normalized.put(k, e.getValue());
                    continue;
                }
                String client = ConfigKey.normalizeClient(k.substring(0, dot));
                String method = k.substring(dot + 1).trim();
                normalized.put(client + '.' + method, e.getValue());
            }
        }
        normalizedCache = normalized;
        normalizedCacheSource = raw;
        return normalized;
    }

    private Integer lookupTimeout(Map<String, String> timeouts, String key) {
        String raw = timeouts.get(key);
        if (raw == null) {
            return null;
        }
        try {
            int v = Integer.parseInt(raw.trim());
            return v > 0 ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
