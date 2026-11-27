package com.sp.gateway.admin.dto;

/**
 * 启用/停用请求。
 */
public class ToggleRequest {

    private Boolean enabled;

    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }
}
