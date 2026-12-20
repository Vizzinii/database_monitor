package com.southgrid.demx.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * W4.2 Agent 本地命令执行台账（data/command-state/，文件权限 0600；目录 0700）。
 *
 * <p>每条命令按 (commandId, attempt) 记一条：执行前先落 STARTED（含类型与参数摘要 sha256，不存明文参数）；
 * 终态后写 DONE + 完整回执体（pending=true，重启后继续补发）；收到 2xx/4xx 后 pending=false（记录仍保留，用于同一
 * attempt 重复领取时直接重发而不重复执行）。只对同一 attempt 去重：服务端租约到期重领会生成新的 attempt（最多 3 次），
 * 新 attempt 是服务端明确授权的重试，会重新执行（副作用需由脚本自身保持幂等）。
 *
 * <p>条数有上限（默认 200）：超出时优先清理最旧的已送达 DONE 记录；仍超出再清理最旧的 pending。
 * STARTED 记录不清理。全部写操作使用“临时文件 → 原子 rename”，损坏文件忽略并记日志。
 */
final class CommandLedger {
    static final String STARTED = "STARTED";
    static final String DONE = "DONE";

    static final class Entry {
        String commandId;
        int attempt;
        String type;
        String paramsHash;
        String state;
        Map<String, Object> resultBody;
        boolean pending;
        long updatedAt;
    }

    private final ObjectMapper mapper = new ObjectMapper();
    private final Path dir;
    private final int maxEntries;
    private final Map<String, Entry> entries = new LinkedHashMap<>();

    CommandLedger(Path dir, int maxEntries) {
        this.dir = dir;
        this.maxEntries = Math.max(1, maxEntries);
        if (dir != null) {
            try {
                Files.createDirectories(dir);
                try {
                    Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
                } catch (Exception ignored) {
                    // 非 POSIX 文件系统忽略
                }
            } catch (IOException e) {
                Log.warn("Command ledger dir create failed: " + e.getMessage());
            }
            load();
        }
    }

    private static String key(String commandId, int attempt) {
        return commandId + "#" + attempt;
    }

    synchronized Entry get(String commandId, int attempt) {
        return entries.get(key(commandId, attempt));
    }

    /** 执行前落盘 STARTED；若已存在（同 attempt 重复领取）返回已有记录，调用方不得再次执行。 */
    synchronized Entry begin(String commandId, int attempt, String type, String paramsHash) {
        Entry e = new Entry();
        e.commandId = commandId;
        e.attempt = attempt;
        e.type = type;
        e.paramsHash = paramsHash;
        e.state = STARTED;
        e.updatedAt = System.currentTimeMillis();
        entries.put(key(commandId, attempt), e);
        persist(e);
        cleanup();
        return e;
    }

    synchronized void finish(String commandId, int attempt, Map<String, Object> body) {
        Entry e = entries.get(key(commandId, attempt));
        if (e == null) {
            return;
        }
        e.state = DONE;
        e.resultBody = body;
        e.pending = true;
        e.updatedAt = System.currentTimeMillis();
        persist(e);
        cleanup();
    }

    synchronized void markDelivered(String commandId, int attempt) {
        Entry e = entries.get(key(commandId, attempt));
        if (e == null || !e.pending) {
            return;
        }
        e.pending = false;
        e.updatedAt = System.currentTimeMillis();
        persist(e);
    }

    synchronized List<Entry> pending() {
        List<Entry> out = new ArrayList<>();
        for (Entry e : entries.values()) {
            if (DONE.equals(e.state) && e.pending && e.resultBody != null) {
                out.add(e);
            }
        }
        out.sort(Comparator.comparingLong((Entry e) -> e.updatedAt));
        return out;
    }

    synchronized int size() {
        return entries.size();
    }

    private void persist(Entry e) {
        if (dir == null) {
            return;
        }
        try {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("commandId", e.commandId);
            m.put("attempt", e.attempt);
            m.put("type", e.type);
            m.put("paramsHash", e.paramsHash);
            m.put("state", e.state);
            m.put("pending", e.pending);
            m.put("updatedAt", e.updatedAt);
            m.put("resultBody", e.resultBody);
            byte[] bytes = mapper.writeValueAsString(m).getBytes(StandardCharsets.UTF_8);
            Path target = dir.resolve(fileName(e.commandId, e.attempt));
            Path tmp = dir.resolve(fileName(e.commandId, e.attempt) + ".tmp");
            Files.write(tmp, bytes);
            try {
                Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
            } catch (Exception ignored) {
                // 非 POSIX 文件系统忽略
            }
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException ex) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            try {
                Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
            } catch (Exception ignored) {
                // 非 POSIX 文件系统忽略
            }
        } catch (Exception ex) {
            Log.warn("Command ledger write failed: " + ex.getMessage());
        }
    }

    private static String fileName(String commandId, int attempt) {
        return "cmd-" + attempt + "-" + commandId + ".json";
    }

    @SuppressWarnings("unchecked")
    private void load() {
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir, "*.json")) {
            for (Path p : ds) {
                try {
                    JsonNode n = mapper.readTree(Files.readAllBytes(p));
                    Entry e = new Entry();
                    e.commandId = n.path("commandId").asText(null);
                    e.attempt = n.path("attempt").asInt(-1);
                    e.type = n.path("type").asText(null);
                    e.paramsHash = n.path("paramsHash").asText(null);
                    e.state = n.path("state").asText(null);
                    e.pending = n.path("pending").asBoolean(false);
                    e.updatedAt = n.path("updatedAt").asLong(0L);
                    JsonNode bn = n.get("resultBody");
                    if (bn != null && !bn.isNull()) {
                        e.resultBody = mapper.convertValue(bn, Map.class);
                    }
                    if (e.commandId == null || e.commandId.isBlank() || e.attempt < 1 || e.state == null) {
                        Log.warn("Ignore invalid command ledger file: " + p.getFileName());
                        continue;
                    }
                    entries.put(key(e.commandId, e.attempt), e);
                } catch (Exception ex) {
                    Log.warn("Ignore corrupt command ledger file: " + p.getFileName() + " (" + ex.getMessage() + ")");
                }
            }
        } catch (IOException ex) {
            Log.warn("Command ledger load failed: " + ex.getMessage());
        }
    }

    private void cleanup() {
        if (entries.size() <= maxEntries) {
            return;
        }
        List<Entry> done = new ArrayList<>();
        for (Entry e : entries.values()) {
            if (DONE.equals(e.state)) {
                done.add(e);
            }
        }
        // 优先清理已送达的旧记录，再清理最旧 pending；STARTED 永不清理。
        done.sort(Comparator.comparingInt((Entry e) -> e.pending ? 1 : 0)
            .thenComparingLong(e -> e.updatedAt));
        int excess = entries.size() - maxEntries;
        for (Entry e : done) {
            if (excess <= 0) {
                break;
            }
            entries.remove(key(e.commandId, e.attempt));
            if (dir != null) {
                try {
                    Files.deleteIfExists(dir.resolve(fileName(e.commandId, e.attempt)));
                } catch (IOException ignored) {
                    // 清理失败不影响内存结果
                }
            }
            excess--;
        }
    }
}
