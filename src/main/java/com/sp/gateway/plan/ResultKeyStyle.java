package com.sp.gateway.plan;

/**
 * 返回结果中 OUT 参数键的命名风格。
 *
 * CAMEL:    P_RESULT -> pResult，与游标列名（DEPT_CODE -> deptCode）保持一致；
 * ORIGINAL: 保留配置中的原始参数名 P_RESULT，用于兼容既有调用方。
 */
public enum ResultKeyStyle {
    CAMEL,
    ORIGINAL
}
