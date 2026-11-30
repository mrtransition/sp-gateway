package com.sp.gateway.exception;

/**
 * 存储过程“正常返回但回填了错误码”的异常（业务侧失败）。
 *
 * Oracle 存储过程常见写法是吞掉异常并通过 OUT 参数回报：
 * <pre>
 * EXCEPTION WHEN OTHERS THEN
 *   O_ERR_CODE := SQLCODE;      -- 例如 -1745
 *   O_ERR_MSG  := SQLERRM;      -- 例如 ORA-01745: 无效的主机/绑定变量名
 * END;
 * </pre>
 * 这种过程不会抛 JDBC 异常，JDBC 层看起来是“调用成功”。
 * 若网关只返回游标，调用方看到的是 {@code {"code":"OK","data":{"curResult":[]}}}，
 * 真实错误被完全吞掉。此异常用于把这类失败显式暴露给调用方。
 */
public class SpProcedureReportedException extends RuntimeException {

    private final String clientCode;
    private final String methodName;
    private final String schemaName;
    private final String packageName;
    private final String procedureName;
    /** 过程回填的原始错误码（未做数值转换）。 */
    private final String reportedCode;
    /** 过程回填的原始错误信息。 */
    private final String reportedMessage;

    public SpProcedureReportedException(String clientCode, String methodName,
                                        String schemaName, String packageName, String procedureName,
                                        String reportedCode, String reportedMessage) {
        super(buildMessage(clientCode, methodName, packageName, procedureName, reportedCode, reportedMessage));
        this.clientCode = clientCode;
        this.methodName = methodName;
        this.schemaName = schemaName;
        this.packageName = packageName;
        this.procedureName = procedureName;
        this.reportedCode = reportedCode;
        this.reportedMessage = reportedMessage;
    }

    private static String buildMessage(String clientCode, String methodName,
                                       String packageName, String procedureName,
                                       String reportedCode, String reportedMessage) {
        StringBuilder sb = new StringBuilder("SP reported failure [");
        if (clientCode != null) {
            sb.append("client=").append(clientCode).append(", ");
        }
        sb.append("method=").append(methodName).append(", procedure=");
        if (packageName != null) {
            sb.append(packageName).append('.').append(procedureName);
        } else {
            sb.append(procedureName);
        }
        sb.append(", code=").append(reportedCode);
        if (reportedMessage != null) {
            sb.append(", message=").append(reportedMessage);
        }
        sb.append(']');
        return sb.toString();
    }

    /** 过程回填码若可解析为整数，按 Oracle 习惯转成绝对值（-1745 → 1745）。 */
    public Integer getOraCode() {
        if (reportedCode == null) {
            return null;
        }
        try {
            int v = Integer.parseInt(reportedCode.trim());
            return Math.abs(v);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public String getClientCode() { return clientCode; }
    public String getMethodName() { return methodName; }
    public String getSchemaName() { return schemaName; }
    public String getPackageName() { return packageName; }
    public String getProcedureName() { return procedureName; }
    public String getReportedCode() { return reportedCode; }
    public String getReportedMessage() { return reportedMessage; }
}
