package com.sp.gateway.admin.dto;

import java.util.List;

/**
 * 方法配置详情。
 */
public class MethodConfigView {

    private String clientCode;
    private String requestedClientCode;
    private boolean fallback;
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
    private List<ParamDefView> params;

    public String getClientCode() { return clientCode; }
    public void setClientCode(String clientCode) { this.clientCode = clientCode; }
    public String getRequestedClientCode() { return requestedClientCode; }
    public void setRequestedClientCode(String requestedClientCode) { this.requestedClientCode = requestedClientCode; }
    public boolean isFallback() { return fallback; }
    public void setFallback(boolean fallback) { this.fallback = fallback; }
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
    public List<ParamDefView> getParams() { return params; }
    public void setParams(List<ParamDefView> params) { this.params = params; }
}
