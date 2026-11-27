package com.sp.gateway.admin.dto;

import java.util.List;

/**
 * 方法配置请求：SP_METHOD_CONFIG + SP_PARAM_DEF 一次性保存。
 */
public class MethodConfigRequest {

    /**
     * 编辑时原方法名。非空且与新方法名不同时执行重命名。
     */
    private String originalMethodName;

    /** 编辑时的原调用方编码（换调用方时使用）。 */
    private String originalClientCode;

    /** 调用方编码，'*' 为公共默认配置；为空时按 '*' 处理。 */
    private String clientCode;

    private String methodName;
    private String schemaName;
    private String packageName;
    private String procedureName;
    private String bindMode;
    private String resultMode;
    private String transactionMode;
    private Boolean enabled;
    private String remark;
    private List<ParamDefRequest> params;

    public String getClientCode() { return clientCode; }
    public void setClientCode(String clientCode) { this.clientCode = clientCode; }
    public String getOriginalClientCode() { return originalClientCode; }
    public void setOriginalClientCode(String originalClientCode) { this.originalClientCode = originalClientCode; }
    public String getOriginalMethodName() { return originalMethodName; }
    public void setOriginalMethodName(String originalMethodName) { this.originalMethodName = originalMethodName; }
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
    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }
    public String getRemark() { return remark; }
    public void setRemark(String remark) { this.remark = remark; }
    public List<ParamDefRequest> getParams() { return params; }
    public void setParams(List<ParamDefRequest> params) { this.params = params; }
}
