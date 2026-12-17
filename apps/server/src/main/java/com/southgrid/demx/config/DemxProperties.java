package com.southgrid.demx.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "demx")
public class DemxProperties {
    private String timezone = "Asia/Shanghai";
    private String masterKey = "";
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
        private boolean enabled = false;
        private String username = "admin";
        private String password = "";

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
    }
}
