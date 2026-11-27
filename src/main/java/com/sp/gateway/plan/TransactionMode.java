package com.sp.gateway.plan;

/**
 * 事务模式。
 * NONE: 由存储过程自行控制提交/回滚，执行器不启动 Spring 事务；
 * SPRING: 执行器将调用包裹在 Spring 事务中。
 */
public enum TransactionMode {
    NONE,
    SPRING
}
