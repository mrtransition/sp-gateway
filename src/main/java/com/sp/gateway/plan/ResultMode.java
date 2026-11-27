package com.sp.gateway.plan;

/**
 * 结果返回模式。
 * CURSOR: 存在 SYS_REFCURSOR OUT 参数；
 * OUT_PARAMS: 只返回标量 OUT 参数；
 * NONE: 无返回。
 */
public enum ResultMode {
    CURSOR,
    OUT_PARAMS,
    NONE
}
