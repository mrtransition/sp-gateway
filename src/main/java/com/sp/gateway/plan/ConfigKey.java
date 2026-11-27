package com.sp.gateway.plan;

/**
 * 配置键：调用方 + 方法名。
 *
 * METHOD_NAME 不再全局唯一：同一方法名可被多个调用方分别配置。
 * CLIENT_CODE = "*" 表示公共默认配置（DEFAULT_CLIENT）。
 */
public final class ConfigKey {

    /** 公共默认配置的调用方编码。 */
    public static final String DEFAULT_CLIENT = "*";

    private final String clientCode;
    private final String methodName;

    private ConfigKey(String clientCode, String methodName) {
        this.clientCode = clientCode;
        this.methodName = methodName;
    }

    public static ConfigKey of(String clientCode, String methodName) {
        if (methodName == null || methodName.trim().isEmpty()) {
            throw new IllegalArgumentException("methodName 不能为空");
        }
        return new ConfigKey(normalizeClient(clientCode), methodName.trim());
    }

    /** 未传调用方时归一为默认配置，保持与单调用方时代的兼容。 */
    public static String normalizeClient(String clientCode) {
        if (clientCode == null) {
            return DEFAULT_CLIENT;
        }
        String v = clientCode.trim();
        return v.isEmpty() ? DEFAULT_CLIENT : v.toUpperCase(java.util.Locale.ROOT);
    }

    public String getClientCode() { return clientCode; }
    public String getMethodName() { return methodName; }

    public boolean isDefaultClient() { return DEFAULT_CLIENT.equals(clientCode); }

    /** 回退键：同一方法名的公共配置。 */
    public ConfigKey fallback() {
        return new ConfigKey(DEFAULT_CLIENT, methodName);
    }

    /**
     * 缓存键。用 \u0000 分隔，避免 client 与 method 拼接产生歧义
     * （例如 client="A_B", method="C" 与 client="A", method="B_C"）。
     */
    public String asCacheKey() {
        return clientCode + '\u0000' + methodName;
    }

    @Override
    public String toString() {
        return clientCode + '.' + methodName;
    }
}
