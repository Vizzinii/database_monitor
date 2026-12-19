package com.southgrid.demx.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "demx")
public class DemxProperties {
    private String timezone = "Asia/Shanghai";
    private String masterKey = "";
    /** W3：报告/资源包等运行期文件的根目录（默认 ${DEMX_HOME}/data）。 */
    private String dataDir = "./data";
    private final Agent agent = new Agent();
    private final Auth auth = new Auth();

    public String getTimezone() {
        return timezone;
    }

    public void setTimezone(String timezone) {
        this.timezone = timezone;
    }

    public String getMasterKey() {
        return masterKey;
    }

    public void setMasterKey(String masterKey) {
        this.masterKey = masterKey;
    }

    public String getDataDir() {
        return dataDir;
    }

    public void setDataDir(String dataDir) {
        this.dataDir = dataDir;
    }

    public Agent getAgent() {
        return agent;
    }

    public Auth getAuth() {
        return auth;
    }

    public static class Agent {
        private String enrollKey = "";
        private int heartbeatIntervalSec = 15;
        private int reportIntervalSec = 1;
        private int maxClockSkewSec = 180;
        private int probeWaitMs = 12000;
        private int probeTimeoutMs = 5000;
        private int maxBatchSamples = 500;

        public String getEnrollKey() {
            return enrollKey;
        }

        public void setEnrollKey(String enrollKey) {
            this.enrollKey = enrollKey;
        }

        public int getHeartbeatIntervalSec() {
            return heartbeatIntervalSec;
        }

        public void setHeartbeatIntervalSec(int heartbeatIntervalSec) {
            this.heartbeatIntervalSec = heartbeatIntervalSec;
        }

        public int getReportIntervalSec() {
            return reportIntervalSec;
        }

        public void setReportIntervalSec(int reportIntervalSec) {
            this.reportIntervalSec = reportIntervalSec;
        }

        public int getMaxClockSkewSec() {
            return maxClockSkewSec;
        }

        public void setMaxClockSkewSec(int maxClockSkewSec) {
            this.maxClockSkewSec = maxClockSkewSec;
        }

        public int getProbeWaitMs() {
            return probeWaitMs;
        }

        public void setProbeWaitMs(int probeWaitMs) {
            this.probeWaitMs = probeWaitMs;
        }

        public int getProbeTimeoutMs() {
            return probeTimeoutMs;
        }

        public void setProbeTimeoutMs(int probeTimeoutMs) {
            this.probeTimeoutMs = probeTimeoutMs;
        }

        public int getMaxBatchSamples() {
            return maxBatchSamples;
        }

        public void setMaxBatchSamples(int maxBatchSamples) {
            this.maxBatchSamples = maxBatchSamples;
        }
    }

    public static class Auth {
        // W1 起新安装默认开启认证；false 只允许显式开发配置（DEMX_AUTH_ENABLED=false）。
        private boolean enabled = true;
        private String username = "admin";
        private String password = "";
        /** 会话滑动 TTL（分钟），默认 8 小时。 */
        private int sessionTtlMinutes = 480;
        /** 账号连续失败多少次锁定。 */
        private int loginMaxFailures = 5;
        /** 账号锁定时长（分钟）。 */
        private int loginLockMinutes = 15;
        /** 同一 IP 在窗口内允许的失败次数。 */
        private int ipMaxFailures = 10;
        /** IP 失败节流窗口（分钟）。 */
        private int ipWindowMinutes = 5;
        /**
         * 可信反向代理地址（逗号分隔，精确匹配 remoteAddr，例如 "127.0.0.1,::1"）。
         * W1 审批整改 P0-4：默认空 = 不信任任何 X-Forwarded-* 头，只使用 request.getRemoteAddr()。
         */
        private String trustedProxies = "";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }

        public int getSessionTtlMinutes() {
            return sessionTtlMinutes;
        }

        public void setSessionTtlMinutes(int sessionTtlMinutes) {
            this.sessionTtlMinutes = sessionTtlMinutes;
        }

        public int getLoginMaxFailures() {
            return loginMaxFailures;
        }

        public void setLoginMaxFailures(int loginMaxFailures) {
            this.loginMaxFailures = loginMaxFailures;
        }

        public int getLoginLockMinutes() {
            return loginLockMinutes;
        }

        public void setLoginLockMinutes(int loginLockMinutes) {
            this.loginLockMinutes = loginLockMinutes;
        }

        public int getIpMaxFailures() {
            return ipMaxFailures;
        }

        public void setIpMaxFailures(int ipMaxFailures) {
            this.ipMaxFailures = ipMaxFailures;
        }

        public int getIpWindowMinutes() {
            return ipWindowMinutes;
        }

        public void setIpWindowMinutes(int ipWindowMinutes) {
            this.ipWindowMinutes = ipWindowMinutes;
        }

        public String getTrustedProxies() {
            return trustedProxies;
        }

        public void setTrustedProxies(String trustedProxies) {
            this.trustedProxies = trustedProxies;
        }
    }
}
