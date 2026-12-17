package com.southgrid.demx.agent;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Properties;

/** Agent 本地配置（conf/agent.properties）。密钥文件权限 600；日志绝不打印密钥。 */
public final class AgentConfig {
    public final Path home;
    public final String serverUrl;
    public final String agentKey;
    public final String enrollKey;
    public final String version;
    public final long heartbeatIntervalMs;
    public final long reportIntervalMs;
    public final long probePollIntervalMs;
    public final long hostSampleWindowMs;
    public final Path stateFile;

    private AgentConfig(Path home, Properties p) {
        this.home = home;
        this.serverUrl = trimSlash(req(p, "server.url"));
        this.agentKey = req(p, "agent.key");
        this.enrollKey = p.getProperty("agent.enroll.key", "").trim();
        this.version = p.getProperty("agent.version", "0.1.0").trim();
        this.heartbeatIntervalMs = seconds(p.getProperty("heartbeat.interval.sec", "15"), 15, 1, 3600) * 1000L;
        this.reportIntervalMs = seconds(p.getProperty("report.interval.sec", "1"), 1, 1, 3600) * 1000L;
        this.probePollIntervalMs = seconds(p.getProperty("probe.poll.interval.ms", "1000"), 1000, 200, 600000);
        this.hostSampleWindowMs = seconds(p.getProperty("host.sample.window.ms", "1000"), 1000, 50, 10000);
        String state = p.getProperty("state.file", "data/state.properties").trim();
        Path sp = Paths.get(state);
        this.stateFile = sp.isAbsolute() ? sp : home.resolve(sp).normalize();
    }

    public static AgentConfig load(Path home) throws IOException {
        Path file = home.resolve("conf").resolve("agent.properties");
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("找不到 Agent 配置文件: " + file);
        }
        Properties p = new Properties();
        try (InputStream in = Files.newInputStream(file)) {
            p.load(in);
        }
        return new AgentConfig(home, p);
    }

    private static String req(Properties p, String key) {
        String v = p.getProperty(key);
        if (v == null || v.trim().isEmpty()) {
            throw new IllegalStateException("Agent 配置缺少 " + key + "（conf/agent.properties）");
        }
        return v.trim();
    }

    private static long seconds(String raw, long fallback, long min, long max) {
        try {
            long v = Long.parseLong(raw.trim());
            return Math.max(min, Math.min(max, v));
        } catch (RuntimeException e) {
            return fallback;
        }
    }

    private static String trimSlash(String s) {
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }
}
