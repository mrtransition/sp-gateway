package com.sp.gateway.plan;

/**
 * 配置解析失败（配置缺失或已停用）。
 *
 * 单独定义，便于接入层把「配置问题」与「存储过程执行错误」区分开：
 * 前者返回 404 / 403，后者返回 500。
 */
public class ConfigResolutionException extends RuntimeException {

    public ConfigResolutionException(String message) {
        super(message);
    }
}
