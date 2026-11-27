package com.sp.gateway.exception;

/**
 * 配置管理冲突（如方法名已存在）。
 */
public class ConfigConflictException extends RuntimeException {

    public ConfigConflictException(String message) {
        super(message);
    }
}
