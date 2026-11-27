package com.sp.gateway.admin.dto;

/**
 * 方法列表摘要。
 */
public class MethodSummary {

    private String clientCode;
    /** true 表示该行是回退自公共配置（仅按调用方查看时出现）。 */
    private boolean inherited;
    private String methodName;
    private String schemaName;
    private String packageName;
    private String procedureName;
    private String bindMode;
    private String resultMode;
    private String transactionMode;
    private boolean enabled;
    private String remark;
    private int paramCount;

    public boolean isInherited() { return inherited; }
    public void setInherited(boolean inherited) { this.inherited = inherited; }
    public String getClientCode() { return clientCode; }
    public void setClientCode(String clientCode) { this.clientCode = clientCode; }
    public String getMethodName() { return methodName; }
    public void setMethodName(String methodName) { this.methodName = methodName; }
    public String getSchemaName() { return schemaName; }
    public void setSchemaName(String schemaName) { this.schemaName = schemaName; }
    public String getPackageName() { return packageName; }
    public void setPackageName(String packageName) { this.packageName = packageName; }
    public String getProcedureName() { return procedureName; }
    public void setProcedureName(String procedureName) { this.procedureName = procedureName; }
    public String getBindMode() { return bindMode; }
    public void setBindMode(String bindMode) { this.bindMode = bindMode; }
    public String getResultMode() { return resultMode; }
    public void setResultMode(String resultMode) { this.resultMode = resultMode; }
    public String getTransactionMode() { return transactionMode; }
    public void setTransactionMode(String transactionMode) { this.transactionMode = transactionMode; }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public String getRemark() { return remark; }
    public void setRemark(String remark) { this.remark = remark; }
    public int getParamCount() { return paramCount; }
    public void setParamCount(int paramCount) { this.paramCount = paramCount; }
}
