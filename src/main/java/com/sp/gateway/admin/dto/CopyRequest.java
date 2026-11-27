package com.sp.gateway.admin.dto;

/**
 * 复制方法请求。
 */
public class CopyRequest {

    private String newMethodName;

    /** 目标调用方编码；为空表示沿用源配置的调用方（用于"从公共配置复制出专属覆盖"）。 */
    private String targetClientCode;

    public String getTargetClientCode() { return targetClientCode; }
    public void setTargetClientCode(String targetClientCode) { this.targetClientCode = targetClientCode; }
    public String getNewMethodName() { return newMethodName; }
    public void setNewMethodName(String newMethodName) { this.newMethodName = newMethodName; }
}
