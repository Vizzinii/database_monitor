package com.southgrid.demx.agent;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.function.Supplier;

/**
 * W4.3 Agent 自升级管理器（平台下发、Agent 主动出站）：轮询 PENDING 升级任务 → 原子 claim → 流式下载资源包 →
 * 校验 SHA-256 → 安全解压到暂存目录 → 记录 current.properties → 启动独立的 upgrade-helper.sh 完成停旧、备份、替换、
 * 启动、健康检查和失败回滚。新 Agent 启动后写 health-&lt;upgradeId&gt;.ok，helper 据此写 result-&lt;upgradeId&gt;.properties，
 * 本轮或重启后的 Agent 读取并回传平台结果（幂等重试，直到 2xx 才清理本地结果文件）。
 *
 * <p>安全：升级包必须与平台登记 SHA-256 一致；tar 条目禁止绝对路径/'..'；不从升级包执行任意脚本，只执行包内固定的
 * upgrade-helper.sh（操作限于 Agent 自己的 home）。本管理器不触碰 spool/state/conf（conf 仅更新 agent.version）。</p>
 */
public final class AgentUpgradeManager {
    private static final int MAX_ARCHIVE_ENTRIES = 20000;
    private static final long MAX_ARCHIVE_BYTES = 200L * 1024 * 1024;

    private final PlatformClient client;
    private final Supplier<String> agentId;
    private final Supplier<String> agentKey;
    private final Path home;
    private final String currentVersion;
    private final Path upgradeDir;
    /** R4.1 可测试性：helper 进程启动入口（测试替换为抛 IOException 的实现以验证启动失败清理）。 */
    interface HelperLauncher {
        Process start(ProcessBuilder pb) throws IOException;
    }

    private final long pollIntervalMs;
    private final long processStartedAt = System.currentTimeMillis();
    HelperLauncher helperLauncher = ProcessBuilder::start;
    private volatile long lastHeartbeatOkAt;
    private long lastPollAt;
    private volatile boolean importing;

    public AgentUpgradeManager(PlatformClient client, Supplier<String> agentId, Supplier<String> agentKey, Path home,
                               String currentVersion) {
        this(client, agentId, agentKey, home, currentVersion, 5000L);
    }

    AgentUpgradeManager(PlatformClient client, Supplier<String> agentId, Supplier<String> agentKey, Path home,
                        String currentVersion, long pollIntervalMs) {
        this.client = client;
        this.agentId = agentId;
        this.agentKey = agentKey;
        this.home = home.toAbsolutePath().normalize();
        this.currentVersion = currentVersion;
        this.upgradeDir = this.home.resolve("data").resolve("upgrade");
        this.pollIntervalMs = Math.max(500L, pollIntervalMs);
    }

    public void tick() {
        if (HostFacts.isWindows()) {
            return; // W4 复审 P1-6：Windows Agent 不支持自升级（无 /bin/tar 与 Linux helper）
        }
        long now = System.currentTimeMillis();
        if (now - lastPollAt < pollIntervalMs) {
            return;
        }
        lastPollAt = now;
        try {
            pollOnce();
        } catch (Exception e) {
            Log.warn("Upgrade poll failed: " + DbCollector.describe(e));
        }
    }

    /** 心跳成功（平台返回 2xx）后调用；同版本重装时只有完成一次有效心跳的新进程才可写健康标记。 */
    public void onHeartbeatOk() {
        this.lastHeartbeatOkAt = System.currentTimeMillis();
    }

    void pollOnce() {
        try {
            Files.createDirectories(upgradeDir);
        } catch (IOException e) {
            Log.warn("Upgrade dir unavailable: " + e.getMessage());
            return;
        }
        reportResults();
        Map<String, String> cur = readProps(upgradeDir.resolve("current.properties"));
        if (!cur.isEmpty()) {
            writeHealthIfNeeded(cur);
            return; // 一轮升级进行中/待回执：不要领取新任务
        }
        if (importing) {
            return;
        }
        String id = agentId.get();
        if (id == null || id.isBlank()) {
            return;
        }
        PlatformClient.Resp r;
        try {
            r = client.pendingUpgrades(id, agentKey.get());
        } catch (Exception e) {
            return;
        }
        if (!r.ok()) {
            if (r.status() == 404 || r.status() == 405) {
                return; // 旧平台无升级能力
            }
            return;
        }
        JsonNode arr = r.body().path("upgrades");
        if (!arr.isArray() || arr.isEmpty()) {
            return;
        }
        for (JsonNode n : arr) {
            String uid = n.path("upgradeId").asText("");
            if (uid.isBlank() || uid.length() > 64 || !uid.matches("[A-Za-z0-9_.:-]+")) {
                continue;
            }
            startUpgrade(uid);
            break;
        }
    }

    private void writeHealthIfNeeded(Map<String, String> cur) {
        String uid = cur.getOrDefault("upgradeId", "");
        String target = cur.getOrDefault("targetVersion", "");
        if (uid.isBlank() || !currentVersion.equals(target) || agentId.get() == null) {
            return;
        }
        // R4.1：同版本重装时旧 Agent 在 current.properties 写入后、被 helper 停止前也会进到这里。
        // 只有“本次升级开始之后启动的进程”且“已完成至少一次有效心跳”才允许写健康标记。
        long startedAfterMs = parseLong(cur.get("startedAfterMs"), 0L);
        if (processStartedAt <= startedAfterMs) {
            return;
        }
        if (lastHeartbeatOkAt < processStartedAt) {
            return;
        }
        Path hp = upgradeDir.resolve("health-" + uid + ".ok");
        if (Files.exists(hp)) {
            return;
        }
        try {
            writeAtomic(hp, "version=" + currentVersion + "\n");
            Log.info("Upgrade health marker written: upgradeId=" + uid + " version=" + currentVersion);
        } catch (IOException e) {
            Log.warn("Health marker write failed: " + e.getMessage());
        }
    }

    private void reportResults() {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(upgradeDir, "result-*.properties")) {
            for (Path f : ds) {
                String name = f.getFileName().toString();
                String uid = name.substring("result-".length(), name.length() - ".properties".length());
                if (uid.isBlank() || uid.length() > 64 || !uid.matches("[A-Za-z0-9_.:-]+")) {
                    continue;
                }
                Properties p = new Properties();
                try (InputStream in = Files.newInputStream(f)) {
                    p.load(in);
                } catch (IOException e) {
                    continue;
                }
                String status = p.getProperty("status", "");
                if (!status.equals("SUCCEEDED") && !status.equals("FAILED") && !status.equals("ROLLED_BACK")) {
                    continue;
                }
                String msg = readSmall(upgradeDir.resolve("message-" + uid + ".txt"));
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("status", status);
                body.put("message", msg == null ? "" : msg.length() > 1900 ? msg.substring(0, 1900) : msg);
                Map<String, Object> res = new LinkedHashMap<>();
                res.put("fromVersion", p.getProperty("fromVersion", ""));
                res.put("toVersion", p.getProperty("toVersion", ""));
                res.put("currentVersion", currentVersion);
                res.put("helper", true);
                body.put("result", res);
                String id = agentId.get();
                if (id == null || id.isBlank()) {
                    return;
                }
                try {
                    PlatformClient.Resp r = client.upgradeResult(id, agentKey.get(), uid, body);
                    if (r.ok()) {
                        Log.info("Upgrade result reported: upgradeId=" + uid + " status=" + status);
                        Files.deleteIfExists(f);
                        Files.deleteIfExists(upgradeDir.resolve("message-" + uid + ".txt"));
                        Files.deleteIfExists(upgradeDir.resolve("health-" + uid + ".ok"));
                        Map<String, String> cur = readProps(upgradeDir.resolve("current.properties"));
                        if (uid.equals(cur.get("upgradeId"))) {
                            Files.deleteIfExists(upgradeDir.resolve("current.properties"));
                        }
                        importing = false;
                    } else if (isRetryableResultStatus(r.status())) {
                        Log.warn("Upgrade result not accepted yet: HTTP " + r.status() + " (will retry)");
                    } else {
                        // R4.1：非 408/429 的 4xx（400/404/409 等）是永久拒绝：继续重试只会永久卡住
                        // current.properties。记录告警并清理本地本次升级状态，允许领取下一次升级。
                        Log.error("Upgrade result permanently rejected: upgradeId=" + uid + " status=" + status
                            + " HTTP " + r.status() + " code=" + r.body().path("code").asText("?")
                            + " -> clear local result/current and stop retrying");
                        Files.deleteIfExists(f);
                        Files.deleteIfExists(upgradeDir.resolve("message-" + uid + ".txt"));
                        Files.deleteIfExists(upgradeDir.resolve("health-" + uid + ".ok"));
                        Map<String, String> cur = readProps(upgradeDir.resolve("current.properties"));
                        if (uid.equals(cur.get("upgradeId"))) {
                            Files.deleteIfExists(upgradeDir.resolve("current.properties"));
                        }
                        importing = false;
                    }
                } catch (Exception e) {
                    Log.warn("Upgrade result report failed (will retry): " + e.getMessage());
                }
            }
        } catch (IOException e) {
            Log.warn("Upgrade result scan failed: " + e.getMessage());
        }
    }

    /** 结果回传可重试：网络异常（catch 分支）以及 408/429/5xx；其余 4xx 视为永久拒绝。 */
    static boolean isRetryableResultStatus(int status) {
        return status == 408 || status == 429 || status >= 500 || status < 400;
    }

    private static long parseLong(String v, long dflt) {
        try {
            return v == null || v.isBlank() ? dflt : Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return dflt;
        }
    }

    private void startUpgrade(String uid) {
        String id = agentId.get();
        PlatformClient.Resp claim;
        try {
            claim = client.claimUpgrade(id, agentKey.get(), uid);
        } catch (Exception e) {
            Log.warn("Upgrade claim failed to send: " + e.getMessage());
            return;
        }
        if (!claim.ok()) {
            Log.warn("Upgrade claim rejected: HTTP " + claim.status() + " code=" + claim.body().path("code").asText("?"));
            return;
        }
        JsonNode up = claim.body().path("upgrade");
        String status = up.path("status").asText("");
        if (!"CLAIMED".equals(status)) {
            Log.info("Upgrade not claimable now: upgradeId=" + uid + " status=" + status);
            return;
        }
        String targetVersion = up.path("targetVersion").asText("");
        String sha = up.path("packageSha256").asText("");
        String fromVersion = up.path("fromVersion").asText(currentVersion);
        if (targetVersion.isBlank() || targetVersion.length() > 64 || !targetVersion.matches("[A-Za-z0-9_.+-]+")
            || !sha.matches("[0-9a-fA-F]{64}")) {
            failUpgrade(uid, "INVALID_UPGRADE_META", "平台下发升级元数据不合法", fromVersion, targetVersion);
            return;
        }
        Path work = upgradeDir.resolve(uid);
        Path archive = work.resolve("agent.tar.gz.tmp");
        Path stage = work.resolve("staging");
        try {
            Files.createDirectories(work);
            Files.deleteIfExists(archive);
            int http = client.downloadUpgrade(id, agentKey.get(), uid, archive);
            if (http < 200 || http >= 300) {
                failUpgrade(uid, "DOWNLOAD_FAILED", "升级包下载失败 HTTP " + http,
                    fromVersion, targetVersion);
                return;
            }
            long size = Files.size(archive);
            if (size <= 0 || size > MAX_ARCHIVE_BYTES) {
                failUpgrade(uid, "PACKAGE_SIZE", "升级包大小异常: " + size, fromVersion, targetVersion);
                return;
            }
            String actual = sha256(archive);
            if (!actual.equalsIgnoreCase(sha)) {
                failUpgrade(uid, "SHA256_MISMATCH", "升级包 SHA-256 与平台登记不一致，拒绝安装", fromVersion, targetVersion);
                return;
            }
            if (Files.exists(stage)) {
                deleteTree(stage);
            }
            Files.createDirectories(stage);
            String tarErr = validateTarEntries(archive);
            if (tarErr != null) {
                failUpgrade(uid, "UNSAFE_ARCHIVE", "升级包包含不安全路径: " + tarErr, fromVersion, targetVersion);
                return;
            }
            ProcessBuilder tb = new ProcessBuilder("/bin/tar", "-xzf", archive.toString(), "-C", stage.toString(),
                "--no-same-owner");
            tb.redirectErrorStream(true);
            tb.redirectOutput(work.resolve("tar-extract.log").toFile());
            Process tp = tb.start();
            if (!tp.waitFor(60, java.util.concurrent.TimeUnit.SECONDS) || tp.exitValue() != 0) {
                tp.destroyForcibly();
                failUpgrade(uid, "EXTRACT_FAILED", "升级包解压失败", fromVersion, targetVersion);
                return;
            }
            Path newJar = stage.resolve("demx-agent.jar");
            Path helper = stage.resolve("bin").resolve("upgrade-helper.sh");
            if (!Files.isRegularFile(newJar) || !Files.isRegularFile(helper)) {
                failUpgrade(uid, "INVALID_PACKAGE", "升级包缺少 demx-agent.jar 或 bin/upgrade-helper.sh",
                    fromVersion, targetVersion);
                return;
            }
            Path helperCopy = work.resolve("upgrade-helper.sh");
            Files.copy(helper, helperCopy, StandardCopyOption.REPLACE_EXISTING);
            helperCopy.toFile().setExecutable(true, false);
            Map<String, String> cur = new LinkedHashMap<>();
            cur.put("upgradeId", uid);
            cur.put("targetVersion", targetVersion);
            cur.put("fromVersion", fromVersion);
            cur.put("sha256", actual);
            cur.put("stage", stage.toString());
            cur.put("startedAfterMs", Long.toString(System.currentTimeMillis()));
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, String> e : cur.entrySet()) {
                sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
            }
            writeAtomic(upgradeDir.resolve("current.properties"), sb.toString());
            importing = true;
            ProcessBuilder hb = new ProcessBuilder("/bin/bash", helperCopy.toString(), home.toString(), uid,
                targetVersion, stage.toString(), fromVersion);
            hb.redirectErrorStream(true);
            hb.redirectOutput(work.resolve("helper.log").toFile());
            hb.redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null")));
            try {
                helperLauncher.start(hb);
            } catch (Exception startError) {
                // R4.1：helper 启动失败时 current.properties 已写入；旧逻辑因 catch 里判断“文件已存在”
                // 而跳过 failUpgrade，导致后续永远停在该升级上。这里强制清状态并回传失败。
                Log.error("Upgrade helper start failed: upgradeId=" + uid, startError);
                Files.deleteIfExists(upgradeDir.resolve("current.properties"));
                Files.deleteIfExists(upgradeDir.resolve("health-" + uid + ".ok"));
                importing = false;
                failUpgrade(uid, "HELPER_START_FAILED",
                    "升级助手启动失败: " + DbCollector.describe(startError), fromVersion, targetVersion);
                return;
            }
            Log.info("Upgrade staged; helper started: upgradeId=" + uid + " from=" + fromVersion
                + " to=" + targetVersion + " sha256=" + actual);
        } catch (Exception e) {
            if (!Files.exists(upgradeDir.resolve("current.properties"))) {
                failUpgrade(uid, "UPGRADE_PREPARE_FAILED", "升级准备失败: " + DbCollector.describe(e), fromVersion,
                    targetVersion);
            }
            Log.error("Upgrade prepare failed", e);
        }
    }

    private void failUpgrade(String uid, String code, String message, String from, String to) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("status", "FAILED");
            body.put("message", code + ": " + message);
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("fromVersion", from);
            res.put("toVersion", to);
            res.put("code", code);
            body.put("result", res);
            PlatformClient.Resp r = client.upgradeResult(agentId.get(), agentKey.get(), uid, body);
            Log.warn("Upgrade failed before install: " + code + " (result HTTP " + r.status() + ")");
        } catch (Exception e) {
            Log.warn("Upgrade failure report failed: " + e.getMessage());
        }
        try {
            Files.deleteIfExists(upgradeDir.resolve("current.properties"));
        } catch (IOException ignored) {
        }
        importing = false;
    }

    /** W4 复审 P1-6：tar 详细列表行首字符必须仅为普通文件 '-' 或目录 'd'（拒绝 symlink 'l'/硬链接 'h'/设备等）。 */
    static boolean tarEntryTypeAllowed(String verboseLine) {
        if (verboseLine == null || verboseLine.isEmpty()) {
            return false;
        }
        char t = verboseLine.charAt(0);
        return t == '-' || t == 'd';
    }

    /** 用 tar -tvzf 逐行检查条目类型；任何链接/设备/未知类型即拒绝。返回 null 表示通过。 */
    private String validateTarEntryTypes(Path archive) throws Exception {
        ProcessBuilder pb = new ProcessBuilder("/bin/tar", "-tvzf", archive.toString());
        pb.redirectErrorStream(true);
        pb.environment().put("LC_ALL", "C");
        Process p = pb.start();
        int count = 0;
        try (java.io.BufferedReader br = new java.io.BufferedReader(
            new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (++count > MAX_ARCHIVE_ENTRIES) {
                    p.destroyForcibly();
                    return "条目数超过上限";
                }
                if (!tarEntryTypeAllowed(line)) {
                    p.destroyForcibly();
                    return "升级包包含不允许的条目类型（符号链接/硬链接/设备等）: "
                        + (line.length() > 100 ? line.substring(0, 100) : line);
                }
            }
        }
        if (!p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS) || p.exitValue() != 0) {
            p.destroyForcibly();
            return "tar 类型列表读取失败";
        }
        return null;
    }

    private String validateTarEntries(Path archive) throws Exception {
        // W4 复审 P1-6：先拒绝 symlink/hardlink 等非普通文件条目，再检查路径（绝对路径/..）。
        String typeError = validateTarEntryTypes(archive);
        if (typeError != null) {
            return typeError;
        }
        ProcessBuilder pb = new ProcessBuilder("/bin/tar", "-tzf", archive.toString());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        List<String> entries = new ArrayList<>();
        try (java.io.BufferedReader br = new java.io.BufferedReader(
            new java.io.InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                entries.add(line);
                if (entries.size() > MAX_ARCHIVE_ENTRIES) {
                    p.destroyForcibly();
                    return "条目数超过上限";
                }
            }
        }
        if (!p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS) || p.exitValue() != 0) {
            p.destroyForcibly();
            return "tar 列表读取失败";
        }
        for (String e : entries) {
            if (e.startsWith("/") || e.contains("\\") || e.indexOf('\u0000') >= 0) {
                return e.length() > 80 ? e.substring(0, 80) : e;
            }
            for (String seg : e.split("/")) {
                if (seg.equals("..")) {
                    return e.length() > 80 ? e.substring(0, 80) : e;
                }
            }
        }
        return null;
    }

    static String sha256(Path file) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        try (InputStream in = Files.newInputStream(file)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
                md.update(buf, 0, n);
            }
        }
        return HexFormat.of().formatHex(md.digest());
    }

    private static void writeAtomic(Path target, String content) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        FilePerms.writeOwnerOnly(tmp, content);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
    }

    private static Map<String, String> readProps(Path f) {
        Properties p = new Properties();
        if (!Files.isRegularFile(f)) {
            return Map.of();
        }
        try (InputStream in = Files.newInputStream(f)) {
            p.load(in);
        } catch (IOException e) {
            return Map.of();
        }
        Map<String, String> m = new LinkedHashMap<>();
        for (String k : p.stringPropertyNames()) {
            m.put(k, p.getProperty(k, ""));
        }
        return m;
    }

    private static String readSmall(Path f) {
        try {
            if (!Files.isRegularFile(f)) {
                return null;
            }
            String s = Files.readString(f, StandardCharsets.UTF_8).trim();
            return s.isEmpty() ? null : s;
        } catch (IOException e) {
            return null;
        }
    }

    private static void deleteTree(Path p) throws IOException {
        if (!Files.exists(p)) {
            return;
        }
        try (java.util.stream.Stream<Path> w = Files.walk(p)) {
            w.sorted(java.util.Comparator.reverseOrder()).forEach(x -> {
                try {
                    Files.deleteIfExists(x);
                } catch (IOException ignored) {
                }
            });
        }
    }

    /** 仅属主读写的原子写工具（Agent data 目录 600 语义）。 */
    static final class FilePerms {
        private FilePerms() {
        }

        static void writeOwnerOnly(Path p, String content) throws IOException {
            Files.writeString(p, content, StandardCharsets.UTF_8);
            try {
                Files.setPosixFilePermissions(p, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
            } catch (UnsupportedOperationException | IOException ignored) {
                p.toFile().setReadable(false, false);
                p.toFile().setWritable(false, false);
                p.toFile().setReadable(true, true);
                p.toFile().setWritable(true, true);
            }
        }
    }
}
