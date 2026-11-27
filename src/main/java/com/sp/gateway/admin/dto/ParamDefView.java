package com.sp.gateway.admin.dto;

/**
 * 参数定义回显。
 */
public class ParamDefView {

    private Long id;
    private String paramName;
    private String paramDirection;
    private String sqlType;
    private Integer position;
    private boolean required;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getParamName() { return paramName; }
    public void setParamName(String paramName) { this.paramName = paramName; }
    public String getParamDirection() { return paramDirection; }
    public void setParamDirection(String paramDirection) { this.paramDirection = paramDirection; }
    public String getSqlType() { return sqlType; }
    public void setSqlType(String sqlType) { this.sqlType = sqlType; }
    public Integer getPosition() { return position; }
    public void setPosition(Integer position) { this.position = position; }
    public boolean isRequired() { return required; }
    public void setRequired(boolean required) { this.required = required; }
}
