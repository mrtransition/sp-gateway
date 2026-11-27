package com.sp.gateway.exception;

/**
 * 统一存储过程执行异常，携带过程标识与 ORA 错误码。
 */
public class SpExecutionException extends RuntimeException {

    /** 调用方编码；为空表示使用了公共配置。 */
    private final String clientCode;
    private final String methodName;
    private final String schemaName;
    private final String packageName;
    private final String procedureName;
    private final Integer oraCode;
    private final String oraMessage;

    public SpExecutionException(String clientCode, String methodName, String schemaName,
                                String packageName, String procedureName, String message, Throwable cause) {
        super(buildMessage(clientCode, methodName, schemaName, packageName, procedureName, null, message), cause);
        this.clientCode = clientCode;
        this.methodName = methodName;
        this.schemaName = schemaName;
        this.packageName = packageName;
        this.procedureName = procedureName;
        this.oraCode = extractOraCode(cause);
        this.oraMessage = message;
    }

    public SpExecutionException(String methodName, String schemaName, String packageName,
                                String procedureName, Integer oraCode, String oraMessage) {
        super(buildMessage(null, methodName, schemaName, packageName, procedureName, oraCode, oraMessage));
        this.clientCode = null;
        this.methodName = methodName;
        this.schemaName = schemaName;
        this.packageName = packageName;
        this.procedureName = procedureName;
        this.oraCode = oraCode;
        this.oraMessage = oraMessage;
    }

    public SpExecutionException(String methodName, String schemaName, String packageName,
                                String procedureName, String message, Throwable cause) {
        super(buildMessage(null, methodName, schemaName, packageName, procedureName, null, message), cause);
        this.clientCode = null;
        this.methodName = methodName;
        this.schemaName = schemaName;
        this.packageName = packageName;
        this.procedureName = procedureName;
        this.oraCode = extractOraCode(cause);
        this.oraMessage = message;
    }

    private static String buildMessage(String clientCode, String methodName, String schemaName,
                                       String packageName, String procedureName,
                                       Integer oraCode, String oraMessage) {
        StringBuilder sb = new StringBuilder("SP execution failed [");
        if (clientCode != null) {
            sb.append("client=").append(clientCode).append(", ");
        }
        sb.append("method=").append(methodName);
        if (schemaName != null) {
            sb.append(", schema=").append(schemaName);
        }
        if (packageName != null) {
            sb.append(", procedure=").append(packageName).append(".").append(procedureName);
        } else {
            sb.append(", procedure=").append(procedureName);
        }
        if (oraCode != null) {
            sb.append(", ORA-").append(oraCode);
        }
        if (oraMessage != null) {
            sb.append(", message=").append(oraMessage);
        }
        sb.append("]");
        return sb.toString();
    }

    private static Integer extractOraCode(Throwable cause) {
        Throwable t = cause;
        while (t != null) {
            if (t instanceof java.sql.SQLException) {
                return ((java.sql.SQLException) t).getErrorCode();
            }
            t = t.getCause();
        }
        return null;
    }

    public String getClientCode() { return clientCode; }
    public String getMethodName() { return methodName; }
    public String getSchemaName() { return schemaName; }
    public String getPackageName() { return packageName; }
    public String getProcedureName() { return procedureName; }
    public Integer getOraCode() { return oraCode; }
    public String getOraMessage() { return oraMessage; }
}
