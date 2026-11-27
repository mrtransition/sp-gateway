package com.sp.gateway.plan;

/**
 * 参数定义（Java 8 兼容，不使用 record）。
 */
public class ParamDefinition {

    private final String name;
    private final Direction direction;
    private final String sqlType;
    private final Integer position;
    private final boolean required;

    public ParamDefinition(String name, Direction direction, String sqlType,
                           Integer position, boolean required) {
        this.name = name;
        this.direction = direction;
        this.sqlType = sqlType;
        this.position = position;
        this.required = required;
    }

    public String getName() { return name; }
    public Direction getDirection() { return direction; }
    public String getSqlType() { return sqlType; }
    public Integer getPosition() { return position; }
    public boolean isRequired() { return required; }

    @Override
    public String toString() {
        return "ParamDefinition{name='" + name + "', direction=" + direction +
               ", sqlType='" + sqlType + "', position=" + position + ", required=" + required + "}";
    }
}
