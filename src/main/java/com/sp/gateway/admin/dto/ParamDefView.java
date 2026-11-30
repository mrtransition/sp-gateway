package com.sp.gateway.admin.dto;

/**
 * 参数定义回显。
 */
public class ParamDefView {

    private Long id;
    /** 存储过程真实参数名。 */
    private String paramName;
    /** 对外参数名（为空表示与 paramName 相同）。 */
    private String apiName;
    private String paramDirection;
    /** 存储过程参数类型。 */
    private String sqlType;
    /** 对外类型（为空表示与 sqlType 相同）。 */
    private String apiType;
    private Integer position;
    private boolean required;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getParamName() { return paramName; }
    public void setParamName(String paramName) { this.paramName = paramName; }
    public String getApiName() { return apiName; }
    public void setApiName(String apiName) { this.apiName = apiName; }
    public String getApiType() { return apiType; }
    public void setApiType(String apiType) { this.apiType = apiType; }
    public String getParamDirection() { return paramDirection; }
    public void setParamDirection(String paramDirection) { this.paramDirection = paramDirection; }
    public String getSqlType() { return sqlType; }
    public void setSqlType(String sqlType) { this.sqlType = sqlType; }
    public Integer getPosition() { return position; }
    public void setPosition(Integer position) { this.position = position; }
    public boolean isRequired() { return required; }
    public void setRequired(boolean required) { this.required = required; }
}
