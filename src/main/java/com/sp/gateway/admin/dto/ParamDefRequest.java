package com.sp.gateway.admin.dto;

/**
 * 参数定义请求。保存时整体替换某个方法的参数，ID 仅用于回显，不参与更新。
 */
public class ParamDefRequest {

    private Long id;
    private String paramName;
    private String paramDirection;
    private String sqlType;
    private Integer position;
    private Boolean required;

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
    public Boolean getRequired() { return required; }
    public void setRequired(Boolean required) { this.required = required; }
}
