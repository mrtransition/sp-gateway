package com.sp.gateway.plan;

/**
 * 参数定义（Java 8 兼容，不使用 record）。
 *
 * <p>命名解耦：
 * <ul>
 *   <li>{@link #getProcName()} 存储过程真实参数名 —— JDBC 绑定、结果取值、错误码识别只用它；</li>
 *   <li>{@link #getApiName()} 对外参数名 —— HTTP 请求与响应使用它，与过程实现解耦。</li>
 * </ul>
 * 未配置 API 名时 {@code apiName} 为空，{@code getApiName()} 回退到过程名，
 * 因此存量配置的行为与改造前一致。
 */
public class ParamDefinition {

    /** 存储过程参数名（JDBC 绑定用）。 */
    private final String procName;
    /** 对外参数名；为空表示与 {@link #procName} 相同。 */
    private final String apiName;
    private final Direction direction;
    /** 存储过程参数类型（JDBC 声明用）。 */
    private final String sqlType;
    /** 对外类型；为空表示与 {@link #sqlType} 相同，仅用于请求值转换。 */
    private final String apiType;
    private final Integer position;
    private final boolean required;

    /** 兼容构造器：API 名与过程名相同，对外类型与过程类型相同。 */
    public ParamDefinition(String name, Direction direction, String sqlType,
                           Integer position, boolean required) {
        this(name, null, direction, sqlType, null, position, required);
    }

    public ParamDefinition(String procName, String apiName, Direction direction,
                           String sqlType, String apiType, Integer position, boolean required) {
        this.procName = procName;
        this.apiName = apiName;
        this.direction = direction;
        this.sqlType = sqlType;
        this.apiType = apiType;
        this.position = position;
        this.required = required;
    }

    /** 存储过程参数名。旧代码里的 {@code getName()} 语义就是它。 */
    public String getProcName() { return procName; }

    /** 兼容旧调用：返回过程参数名。 */
    public String getName() { return procName; }

    /** 对外参数名：未配置时回退到过程参数名。 */
    public String getApiName() {
        return (apiName == null || apiName.trim().isEmpty()) ? procName : apiName;
    }

    /** 是否单独配置了对外参数名（与过程名不同）。 */
    public boolean hasDistinctApiName() {
        return apiName != null && !apiName.trim().isEmpty()
                && !apiName.trim().equalsIgnoreCase(procName);
    }

    /** 原始配置的对外名（可能为空），用于回显，避免回显时“补齐”成过程名。 */
    public String getRawApiName() { return apiName; }

    public Direction getDirection() { return direction; }

    /** 存储过程参数类型。 */
    public String getSqlType() { return sqlType; }

    /** 对外类型：未配置时回退到过程类型。 */
    public String getApiType() {
        return (apiType == null || apiType.trim().isEmpty()) ? sqlType : apiType;
    }

    /** 原始配置的对外类型（可能为空）。 */
    public String getRawApiType() { return apiType; }

    public Integer getPosition() { return position; }
    public boolean isRequired() { return required; }

    /** 是否可写入（IN / INOUT），决定是否需要从请求中取值。 */
    public boolean isInput() {
        return direction != Direction.OUT;
    }

    /** 是否可返回（OUT / INOUT）。 */
    public boolean isOutput() {
        return direction != Direction.IN;
    }

    @Override
    public String toString() {
        return "ParamDefinition{proc='" + procName + "', api='" + getApiName() +
               "', direction=" + direction + ", sqlType='" + sqlType +
               "', apiType='" + getApiType() + "', position=" + position +
               ", required=" + required + "}";
    }
}
