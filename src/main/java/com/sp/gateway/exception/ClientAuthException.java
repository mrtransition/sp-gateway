package com.sp.gateway.exception;

/**
 * 调用方身份校验失败（P1-2）。
 *
 * 与配置无关：请求本身携带了未经授权或无法验证的 {@code X-Client-Code}，
 * 因此统一返回 401，且不透露目标方法是否存在（避免越权探测）。
 */
public class ClientAuthException extends RuntimeException {

    private final String clientCode;
    private final String methodName;
    private final String reason;

    public ClientAuthException(String clientCode, String methodName, String reason) {
        super("Client not authorized [client=" + clientCode + ", method=" + methodName
                + ", reason=" + reason + "]");
        this.clientCode = clientCode;
        this.methodName = methodName;
        this.reason = reason;
    }

    public String getClientCode() { return clientCode; }
    public String getMethodName() { return methodName; }
    public String getReason() { return reason; }
}
