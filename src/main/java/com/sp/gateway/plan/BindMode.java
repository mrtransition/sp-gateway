package com.sp.gateway.plan;

/**
 * 参数绑定模式。
 * METADATA: 依赖 JDBC 驱动自动发现参数；
 * DECLARED: 强制 withoutProcedureColumnMetaDataAccess()，参数全部来自 SP_PARAM_DEF。
 */
public enum BindMode {
    METADATA,
    DECLARED
}
