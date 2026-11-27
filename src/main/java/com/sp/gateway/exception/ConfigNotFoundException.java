package com.sp.gateway.exception;

/**
 * 配置对象不存在（方法配置等）。
 */
public class ConfigNotFoundException extends RuntimeException {

    public ConfigNotFoundException(String message) {
        super(message);
    }
}
