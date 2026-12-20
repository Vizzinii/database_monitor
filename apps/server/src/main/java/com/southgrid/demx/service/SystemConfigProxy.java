package com.southgrid.demx.service;

import com.southgrid.demx.store.ConfigStore;
import org.springframework.stereotype.Component;

/** W2 内部：读取 SYSTEM_CONFIG 整数的薄封装（便于调度器单测替换）。 */
@Component
public class SystemConfigProxy {
    private final ConfigStore configs;

    public SystemConfigProxy(ConfigStore configs) {
        this.configs = configs;
    }

    public int getInt(String key, int fallback) {
        return configs.systemConfigInt(key, fallback);
    }

    /** W4.2：读取字符串配置（agent_process_services 服务白名单）。 */
    public String getString(String key, String fallback) {
        String v = configs.systemConfig(key);
        return v == null ? fallback : v;
    }
}
