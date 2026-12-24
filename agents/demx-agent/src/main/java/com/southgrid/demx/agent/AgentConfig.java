package com.southgrid.demx.agent;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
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
    public final long commandPollIntervalMs;
    public final long hostSampleWindowMs;
    /** W2.7 深度快照（SQL/INI/日志/备份/作业）采集周期；默认 60s。 */
    public final long deepCollectIntervalMs;
    /** W3 审计整改：Agent 本地脚本执行开关（agent.exec.allowScripts，默认 false；与平台开关双重门禁）。 */
    public final boolean allowScripts;
    /** W4.2：本地受管服务控制开关（agent.process.enabled，默认 false；与平台 agent_process_enabled 双重门禁）。 */
    public final boolean allowProcessControl;
    /** W4.2：Agent 本地允许控制的 systemd unit 白名单（agent.process.services，逗号分隔；空=不允许）。 */
    public final Set<String> allowedProcessServices;
    /** W4.2：script.run.cwd 允许的根目录白名单（agent.exec.cwd.roots，逗号分隔；空=禁止 cwd）。 */
    public final List<Path> scriptCwdRoots;
    /** W4.2：命令持久化台账目录（command.state.dir，默认 data/command-state）。 */
    public final Path commandStateDir;
    /** W4.2：命令台账保留条数上限（command.state.max.entries，默认 200）。 */
    public final int commandStateMaxEntries;
    public final Path stateFile;
    /** W4.1 持久化 spool 目录（默认 data/spool，相对 Agent home）。 */
    public final Path spoolDir;
    /** spool 容量上限：payload 字节数（默认 64MiB）。 */
    public final long spoolMaxBytes;
    /** spool 容量上限：批次数（默认 1000）。 */
    public final int spoolMaxBatches;
    /** 可重试失败后的退避基数（毫秒，默认 5000）与上限（默认 300000）。 */
    public final long spoolRetryBaseMs;
    public final long spoolRetryMaxMs;
    /** 每个上报循环 tick 最多补传的批次数与时间预算（毫秒）；避免积压补传占满上报线程。 */
    public final long spoolReplayMaxBatchesPerTick;
    public final long spoolReplayMaxMsPerTick;
    /** quarantined/ 目录保留文件数上限（默认 100，超出删最旧）。 */
    public final int spoolQuarantineMaxFiles;
    /** W1.2 可选：显式配置的信任库（测试环境自签证书）。为空时使用 JVM 默认信任库，不信任所有证书。 */
    public final String tlsTrustStore;
    public final String tlsTrustStorePassword;
    public final String tlsTrustStoreType;

    private AgentConfig(Path home, Properties p) {
        this.home = home;
        this.serverUrl = trimSlash(req(p, "server.url"));
        this.agentKey = req(p, "agent.key");
        this.enrollKey = p.getProperty("agent.enroll.key", "").trim();
        this.version = p.getProperty("agent.version", "1.0.0").trim();
        this.heartbeatIntervalMs = seconds(p.getProperty("heartbeat.interval.sec", "15"), 15, 1, 3600) * 1000L;
        this.reportIntervalMs = seconds(p.getProperty("report.interval.sec", "1"), 1, 1, 3600) * 1000L;
        this.probePollIntervalMs = seconds(p.getProperty("probe.poll.interval.ms", "1000"), 1000, 200, 600000);
        // W1.6 协议 v1.2：命令轮询周期（仍为 Agent 主动出站；默认 5s，上限 60s）
        this.commandPollIntervalMs = seconds(p.getProperty("command.poll.interval.ms", "5000"), 5000, 500, 60000);
        this.hostSampleWindowMs = seconds(p.getProperty("host.sample.window.ms", "1000"), 1000, 50, 10000);
        this.deepCollectIntervalMs = seconds(p.getProperty("deep.collect.interval.ms", "60000"), 60000, 10000, 3600000);
        this.allowScripts = Boolean.parseBoolean(p.getProperty("agent.exec.allowScripts", "false").trim());
        this.allowProcessControl = Boolean.parseBoolean(p.getProperty("agent.process.enabled", "false").trim());
        this.allowedProcessServices = serviceWhitelist(p.getProperty("agent.process.services", ""));
        this.scriptCwdRoots = pathRoots(home, p.getProperty("agent.exec.cwd.roots", ""));
        String commandState = p.getProperty("command.state.dir", "data/command-state").trim();
        Path csd = Paths.get(commandState);
        this.commandStateDir = csd.isAbsolute() ? csd.normalize() : home.resolve(csd).normalize();
        this.commandStateMaxEntries = (int) seconds(p.getProperty("command.state.max.entries", "200"), 200, 10, 5000);
        this.tlsTrustStore = p.getProperty("tls.truststore", "").trim();
        this.tlsTrustStorePassword = p.getProperty("tls.truststore.password", "");
        this.tlsTrustStoreType = p.getProperty("tls.truststore.type", "PKCS12").trim();
        String state = p.getProperty("state.file", "data/state.properties").trim();
        Path sp = Paths.get(state);
        this.stateFile = sp.isAbsolute() ? sp : home.resolve(sp).normalize();
        String spool = p.getProperty("spool.dir", "data/spool").trim();
        Path spoolPath = Paths.get(spool.isEmpty() ? "data/spool" : spool);
        this.spoolDir = spoolPath.isAbsolute() ? spoolPath : home.resolve(spoolPath).normalize();
        this.spoolMaxBytes = number(p.getProperty("spool.max.bytes", "67108864"), SpoolStore.DEFAULT_MAX_BYTES,
            1024L, 1024L * 1024 * 1024);
        this.spoolMaxBatches = (int) number(p.getProperty("spool.max.batches", "1000"),
            SpoolStore.DEFAULT_MAX_BATCHES, 1, 100000);
        this.spoolRetryBaseMs = number(p.getProperty("spool.retry.base.ms", "5000"),
            SpoolStore.DEFAULT_RETRY_BASE_MS, 100, 3600000);
        this.spoolRetryMaxMs = number(p.getProperty("spool.retry.max.ms", "300000"),
            SpoolStore.DEFAULT_RETRY_MAX_MS, this.spoolRetryBaseMs, 86400000);
        this.spoolReplayMaxBatchesPerTick = number(p.getProperty("spool.replay.max.batches.per.tick", "8"), 8, 1, 1000);
        this.spoolReplayMaxMsPerTick = number(p.getProperty("spool.replay.max.ms.per.tick", "2000"), 2000, 100, 60000);
        this.spoolQuarantineMaxFiles = (int) number(p.getProperty("spool.quarantine.max.files", "100"),
            SpoolStore.DEFAULT_QUARANTINE_MAX_FILES, 1, 100000);
    }

    public static AgentConfig load(Path home) throws IOException {
        Path file = home.resolve("conf").resolve("agent.properties");
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("找不到 Agent 配置文件: " + file);
        }
        Properties p = new Properties();
        // W4.4：按 UTF-8 读取（Properties.load(Reader)），中文配置/注释不再按 ISO-8859-1 乱码；ASCII 旧配置完全兼容。
        try (Reader in = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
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

    private static long number(String raw, long fallback, long min, long max) {
        try {
            long v = Long.parseLong(raw.trim());
            return Math.max(min, Math.min(max, v));
        } catch (RuntimeException e) {
            return Math.max(min, Math.min(max, fallback));
        }
    }

    private static String trimSlash(String s) {
        while (s.endsWith("/")) {
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }


    private static Set<String> serviceWhitelist(String raw) {
        Set<String> out = new LinkedHashSet<>();
        if (raw == null) {
            return out;
        }
        for (String part : raw.split(",")) {
            String s = part.trim();
            if (!s.isEmpty() && s.matches(AgentProtocol.SERVICE_NAME_REGEX)) {
                out.add(s);
            }
        }
        return java.util.Collections.unmodifiableSet(out);
    }

    private static List<Path> pathRoots(Path home, String raw) {
        List<Path> out = new ArrayList<>();
        if (raw == null) {
            return List.of();
        }
        for (String part : raw.split(",")) {
            String s = part.trim();
            if (s.isEmpty()) {
                continue;
            }
            Path p = Paths.get(s);
            out.add((p.isAbsolute() ? p : home.resolve(p)).toAbsolutePath().normalize());
        }
        return java.util.Collections.unmodifiableList(out);
    }
}
