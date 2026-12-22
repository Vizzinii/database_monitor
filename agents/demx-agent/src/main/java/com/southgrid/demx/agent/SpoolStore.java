package com.southgrid.demx.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * W4.1 Agent 持久化 spool：每个待上报批次保存为 spool 目录下的一个 JSON 文件（payload + 元数据）。
 *
 * <ul>
 *   <li>写入：临时文件（fsync）→ 原子 rename；启动扫描 {@code batch-*.json} 恢复，残留临时文件清理。</li>
 *   <li>损坏文件（无法解析/缺字段/重复 batchId/运行期读取失败）移入 {@code quarantined/} 并对 corrupt/quarantined 计数，</li>
 *   <li>只有平台 2xx ACK 才 {@link #ack(Entry)} 删除文件；4xx 由调用方 {@link #quarantine(Entry, String)} 隔离。</li>
 *   <li>容量上限（字节/批次数）满时按 FIFO（queuedAt/seq）淘汰最旧，dropped 计数并记 WARN 日志。</li>
 *   <li>重试退避：{@code min(retryMaxMs, retryBaseMs * 2^(attempts-1))}，由调用方按 {@link Entry#nextAttemptAtMs} 调度。</li>
 *   <li>内存只保存元数据索引（不含 payload），payload 按需从磁盘读取，避免大积压 OOM。</li>
 * </ul>
 *
 * <p>所有公开方法均 synchronized；方法内不做网络调用。损坏/隔离计数与 lastError 持久化到 counters.json，
 * 重启后仍可在心跳诊断中看到。文件权限（POSIX）尽力收紧为 600。</p>
 */
public final class SpoolStore {
    public static final int FORMAT_VERSION = 1;
    public static final long DEFAULT_MAX_BYTES = 64L * 1024 * 1024;
    public static final int DEFAULT_MAX_BATCHES = 1000;
    public static final long DEFAULT_RETRY_BASE_MS = 5000L;
    public static final long DEFAULT_RETRY_MAX_MS = 300000L;
    public static final int DEFAULT_QUARANTINE_MAX_FILES = 100;
    private static final int MAX_ERROR_CHARS = 500;

    /** 单条待上报批次的元数据（payload 不常驻内存）。 */
    public static final class Entry {
        public final String batchId;
        public final String collectedAt;
        public final long seq;
        public final long bytes;
        public final long queuedAtMs;
        public final Path file;
        public int attempts;
        public long nextAttemptAtMs;
        public String lastError;
        /** 启动扫描恢复的批次（视为重放；首次发送也带 replay/originalCollectedAt）。 */
        public boolean recovered;
        /** R2.2：经历过失败/断网等待的待发批次（含尚未尝试的 #2..N），恢复后必须全部带 replay。 */
        public boolean replayPending;

        Entry(String batchId, String collectedAt, long seq, long bytes, long queuedAtMs, Path file) {
            this.batchId = batchId;
            this.collectedAt = collectedAt;
            this.seq = seq;
            this.bytes = bytes;
            this.queuedAtMs = queuedAtMs;
            this.file = file;
        }
    }

    /** 心跳/上报诊断（不含任何 payload 内容）。 */
    public record Diagnostics(int spooled, long dropped, long quarantined, long corrupt, long bytes,
                              String lastError) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("spooled", spooled);
            m.put("dropped", dropped);
            m.put("quarantined", quarantined);
            m.put("corrupt", corrupt);
            m.put("spoolBytes", bytes);
            m.put("lastError", lastError);
            return m;
        }
    }

    private final Path dir;
    private final Path quarantineDir;
    private final long maxBytes;
    private final int maxBatches;
    private final long retryBaseMs;
    private final long retryMaxMs;
    private final int quarantineMaxFiles;
    private final ObjectMapper mapper = new ObjectMapper();
    private final LinkedHashMap<String, Entry> index = new LinkedHashMap<>();
    private long totalBytes;
    private long nextSeq = 1;
    private long dropped;
    private long quarantined;
    private long corrupt;
    private String lastError;

    private SpoolStore(Path dir, long maxBytes, int maxBatches, long retryBaseMs, long retryMaxMs,
                       int quarantineMaxFiles) {
        this.dir = dir;
        this.quarantineDir = dir.resolve("quarantined");
        this.maxBytes = Math.max(1L, maxBytes);
        this.maxBatches = Math.max(1, maxBatches);
        this.retryBaseMs = Math.max(1L, retryBaseMs);
        this.retryMaxMs = Math.max(this.retryBaseMs, retryMaxMs);
        this.quarantineMaxFiles = Math.max(1, quarantineMaxFiles);
    }

    /** 打开（不存在则创建）spool 目录并恢复其中批次；损坏文件隔离计数，不向外抛异常。 */
    public static SpoolStore open(Path dir, long maxBytes, int maxBatches, long retryBaseMs, long retryMaxMs,
                                  int quarantineMaxFiles) {
        SpoolStore store = new SpoolStore(dir, maxBytes, maxBatches, retryBaseMs, retryMaxMs, quarantineMaxFiles);
        try {
            Files.createDirectories(dir);
            Files.createDirectories(store.quarantineDir);
            restrict(dir);
            restrict(store.quarantineDir);
        } catch (IOException e) {
            Log.error("Spool: cannot create directory " + dir, e);
        }
        store.loadCounters();
        store.scan();
        return store;
    }

    private static void restrict(Path dir) {
        try {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        } catch (Exception ignored) {
            // 非 POSIX 文件系统忽略
        }
    }

    // ------------------------------------------------------------------ startup scan / recovery

    private void scan() {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(dir)) {
            for (Path p : ds) {
                String n = p.getFileName().toString();
                if (n.startsWith(".tmp-")) {
                    // 上次写临时文件时崩溃留下的残片：不是已提交批次，直接清理
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                        // ignore
                    }
                    continue;
                }
                if (n.startsWith("batch-") && n.endsWith(".json")) {
                    files.add(p);
                }
            }
        } catch (IOException e) {
            Log.error("Spool: scan failed for " + dir, e);
            return;
        }
        files.sort(Comparator.comparingLong(SpoolStore::seqFromFileName)
            .thenComparing(p -> p.getFileName().toString()));
        List<Entry> loaded = new ArrayList<>();
        for (Path p : files) {
            try {
                byte[] raw = Files.readAllBytes(p);
                JsonNode root = mapper.readTree(raw);
                if (root == null || !root.isObject()) {
                    throw new IOException("not a JSON object");
                }
                String batchId = text(root, "batchId");
                JsonNode body = root.get("body");
                String collectedAt = text(root, "collectedAt");
                if (batchId == null || batchId.isBlank() || body == null || !body.isObject()
                    || collectedAt == null || collectedAt.isBlank()) {
                    throw new IOException("missing batchId/collectedAt/body");
                }
                long seq = root.path("seq").asLong(-1);
                if (seq < 0) {
                    seq = seqFromFileName(p);
                }
                for (Entry existing : loaded) {
                    if (existing.batchId.equals(batchId)) {
                        throw new IOException("duplicate batchId " + batchId);
                    }
                }
                long bytes = root.path("bytes").asLong(0);
                if (bytes <= 0) {
                    bytes = mapper.writeValueAsBytes(body).length;
                }
                Entry e = new Entry(batchId, collectedAt, seq, bytes,
                    root.path("queuedAtMs").asLong(System.currentTimeMillis()), p);
                e.attempts = Math.max(0, root.path("attempts").asInt(0));
                e.nextAttemptAtMs = root.path("nextAttemptAtMs").asLong(0);
                e.lastError = root.hasNonNull("lastError") ? root.get("lastError").asText() : null;
                e.replayPending = root.path("replayPending").asBoolean(false);
                e.recovered = true;
                loaded.add(e);
                nextSeq = Math.max(nextSeq, seq + 1);
            } catch (Exception ex) {
                corrupt++;
                quarantined++;
                lastError = truncate("corrupt spool file " + p.getFileName() + ": " + ex.getMessage(), MAX_ERROR_CHARS);
                Log.warn("Spool: corrupt file quarantined: " + p.getFileName() + " :: " + ex.getMessage());
                quarantineFile(p, null, lastError, System.currentTimeMillis());
            }
        }
        loaded.sort(Comparator.comparingLong(e -> e.seq));
        for (Entry e : loaded) {
            index.put(e.batchId, e);
            totalBytes += e.bytes;
        }
        enforceCapacity(System.currentTimeMillis(), "startup-scan");
        persistCounters();
    }

    private static long seqFromFileName(Path p) {
        String n = p.getFileName().toString();
        try {
            return Long.parseLong(n.substring("batch-".length(), n.length() - ".json".length()));
        } catch (RuntimeException e) {
            return Long.MAX_VALUE;
        }
    }

    // ------------------------------------------------------------------ enqueue / capacity

    /**
     * 追加一个待上报批次（payload 为 /agent/report 请求体：batchId/collectedAt/configVersion/samples）。
     * 同 batchId 已存在时返回已有条目而不重复落盘。容量不足时按 seq 淘汰最旧；若新批次本身超限则返回 null。
     */
    public synchronized Entry enqueue(Map<String, Object> body) {
        Object idValue = body == null ? null : body.get("batchId");
        String batchId = idValue == null ? null : String.valueOf(idValue);
        if (batchId == null || batchId.isBlank()) {
            throw new IllegalArgumentException("batchId is required for spool enqueue");
        }
        Entry existing = index.get(batchId);
        if (existing != null) {
            return existing;
        }
        long nowMs = System.currentTimeMillis();
        long seq = nextSeq++;
        try {
            byte[] payloadBytes = mapper.writeValueAsBytes(body);
            long bytes = payloadBytes.length;
            // W4 复审 P2：单批本身超过 maxBytes 时直接拒收并计数，绝不能先写盘再让 enforceCapacity
            // 把已有的正常积压全部淘汰掉（那会把一个超大新批次变成清空整个 spool 的副作用）。
            if (bytes > maxBytes) {
                dropped++;
                lastError = truncate("spool single batch exceeds max bytes: batchId=" + batchId + " bytes=" + bytes
                    + " maxBytes=" + maxBytes, MAX_ERROR_CHARS);
                Log.warn("Spool: rejected oversized single batch: batchId=" + batchId + " bytes=" + bytes
                    + " maxBytes=" + maxBytes + " dropped=" + dropped);
                persistCounters();
                return null;
            }
            ObjectNode root = mapper.createObjectNode();
            root.put("version", FORMAT_VERSION);
            root.put("batchId", batchId);
            root.put("collectedAt", body.get("collectedAt") == null ? "" : String.valueOf(body.get("collectedAt")));
            root.put("queuedAtMs", nowMs);
            root.put("queuedAt", OffsetDateTime.now().toString());
            root.put("attempts", 0);
            root.put("nextAttemptAtMs", 0L);
            root.put("lastError", (String) null);
            root.put("replayPending", false);
            root.put("seq", seq);
            root.put("bytes", bytes);
            root.set("body", mapper.readTree(payloadBytes));
            Path file = dir.resolve("batch-" + seq + ".json");
            writeAtomically(file, mapper.writeValueAsBytes(root));
            Entry e = new Entry(batchId, String.valueOf(root.get("collectedAt").asText("")), seq, bytes, nowMs, file);
            index.put(batchId, e);
            totalBytes += bytes;
            enforceCapacity(nowMs, "enqueue");
            return index.get(batchId);
        } catch (IOException e) {
            lastError = truncate("spool write failed: " + e.getMessage(), MAX_ERROR_CHARS);
            Log.error("Spool: enqueue failed batchId=" + batchId, e);
            persistCounters();
            return null;
        }
    }

    private void enforceCapacity(long nowMs, String reason) {
        boolean changed = false;
        while (!index.isEmpty() && (index.size() > maxBatches || totalBytes > maxBytes)) {
            Iterator<Map.Entry<String, Entry>> it = index.entrySet().iterator();
            Entry victim = it.next().getValue();
            it.remove();
            totalBytes -= victim.bytes;
            try {
                Files.deleteIfExists(victim.file);
            } catch (IOException e) {
                Log.warn("Spool: could not delete evicted file " + victim.file.getFileName() + ": " + e.getMessage());
            }
            dropped++;
            changed = true;
            lastError = truncate("spool capacity exceeded (" + reason + "): evicted oldest batchId=" + victim.batchId
                + " bytes=" + victim.bytes + " attempts=" + victim.attempts, MAX_ERROR_CHARS);
            Log.warn("Spool: evicted oldest batch due to capacity: batchId=" + victim.batchId + " bytes=" + victim.bytes
                + " reason=" + reason + " dropped=" + dropped);
        }
        if (changed) {
            persistCounters();
        }
    }

    // ------------------------------------------------------------------ scheduling / ack / retry / quarantine

    /** 到期的批次（nextAttemptAtMs <= nowMs），按 seq（排队先后）升序。 */
    public synchronized List<Entry> due(long nowMs) {
        List<Entry> out = new ArrayList<>();
        for (Entry e : index.values()) {
            if (e.nextAttemptAtMs <= nowMs) {
                out.add(e);
            }
        }
        return out;
    }

    /** 读取 payload（每次从磁盘读，不在内存长期保留）；读取/解析失败时隔离并计数，返回 null。 */
    @SuppressWarnings("unchecked")
    public synchronized Map<String, Object> payload(Entry e) {
        if (e == null || index.get(e.batchId) != e) {
            return null;
        }
        try {
            JsonNode root = mapper.readTree(Files.readAllBytes(e.file));
            JsonNode body = root == null ? null : root.get("body");
            if (body == null || !body.isObject()) {
                throw new IOException("missing body");
            }
            return mapper.convertValue(body, LinkedHashMap.class);
        } catch (Exception ex) {
            markCorrupt(e, "payload unreadable: " + ex.getMessage());
            return null;
        }
    }

    /** 平台 2xx ACK 后调用：删除本地文件并从索引移除。删除失败只记日志（重启后会重发同一 batchId，服务端幂等）。 */
    public synchronized boolean ack(Entry e) {
        if (e == null || index.get(e.batchId) != e) {
            return false;
        }
        index.remove(e.batchId);
        totalBytes -= e.bytes;
        try {
            Files.deleteIfExists(e.file);
        } catch (IOException ex) {
            Log.warn("Spool: ACK received but delete failed batchId=" + e.batchId + " :: " + ex.getMessage());
        }
        return true;
    }

    /**
     * R2.2：检测到一次可重试失败（5xx/网络异常）后，把当前在队的全部批次（含尚未尝试的 #2..N）
     * 持久化为“经历过失败等待”，下次发送时全部带 replay=true + originalCollectedAt。
     */
    public synchronized void markReplayPendingAll() {
        for (Entry e : index.values()) {
            if (!e.replayPending) {
                e.replayPending = true;
                updateFileMetadata(e);
            }
        }
    }

    /** 可重试失败：attempts+1、按指数退避设置 nextAttemptAtMs、记录 lastError（元数据原子回写）。 */
    public synchronized void retryLater(Entry e, long nowMs, String error) {
        if (e == null || index.get(e.batchId) != e) {
            return;
        }
        e.attempts++;
        e.nextAttemptAtMs = nowMs + backoffMs(e.attempts);
        e.lastError = truncate(error, MAX_ERROR_CHARS);
        lastError = e.lastError;
        updateFileMetadata(e);
        persistCounters();
        Log.warn("Spool: retry scheduled: batchId=" + e.batchId + " attempts=" + e.attempts
            + " nextAttemptAtMs=" + e.nextAttemptAtMs + " error=" + e.lastError);
    }

    /** 第 attempts 次失败后的等待毫秒数：base * 2^(attempts-1)，封顶 retryMaxMs（不做忙等）。 */
    public long backoffMs(int attempts) {
        long d = retryBaseMs;
        for (int i = 1; i < attempts && d < retryMaxMs; i++) {
            d = d > retryMaxMs / 2 ? retryMaxMs : d * 2;
        }
        return Math.min(retryMaxMs, d);
    }

    /** 4xx 等不可重试失败：移入 quarantined/（带 quarantineReason）并计数；不再重试。 */
    public synchronized void quarantine(Entry e, String reason) {
        if (e == null || index.get(e.batchId) != e) {
            return;
        }
        index.remove(e.batchId);
        totalBytes -= e.bytes;
        quarantined++;
        lastError = truncate("quarantined batchId=" + e.batchId + ": " + reason, MAX_ERROR_CHARS);
        Log.warn("Spool: batch quarantined: batchId=" + e.batchId + " reason=" + reason);
        quarantineFile(e.file, e, reason, System.currentTimeMillis());
        persistCounters();
    }

    private void markCorrupt(Entry e, String reason) {
        index.remove(e.batchId);
        totalBytes -= e.bytes;
        corrupt++;
        quarantined++;
        lastError = truncate("corrupt spool batchId=" + e.batchId + ": " + reason, MAX_ERROR_CHARS);
        Log.warn("Spool: batch became unreadable and was quarantined: batchId=" + e.batchId + " :: " + reason);
        quarantineFile(e.file, e, reason, System.currentTimeMillis());
        persistCounters();
    }

    /** 隔离文件：能解析则附加 quarantineReason/quarantinedAt 后写入 quarantined/，并删除原文件。 */
    private void quarantineFile(Path src, Entry entry, String reason, long nowMs) {
        try {
            Files.createDirectories(quarantineDir);
            String base = src.getFileName().toString();
            Path target = quarantineDir.resolve(base);
            if (Files.exists(target)) {
                target = quarantineDir.resolve(base.replace(".json", "") + "-" + nowMs + ".json");
            }
            String text = null;
            try {
                JsonNode root = mapper.readTree(Files.readAllBytes(src));
                if (root != null && root.isObject()) {
                    ObjectNode on = (ObjectNode) root;
                    on.put("quarantineReason", truncate(reason, MAX_ERROR_CHARS));
                    on.put("quarantinedAtMs", nowMs);
                    if (entry != null) {
                        on.put("attempts", entry.attempts);
                    }
                    text = mapper.writeValueAsString(on);
                }
            } catch (Exception ignored) {
                // 损坏文件按原始字节移动
            }
            if (text != null) {
                writeAtomically(target, text.getBytes(StandardCharsets.UTF_8));
                Files.deleteIfExists(src);
            } else {
                Files.move(src, target, StandardCopyOption.REPLACE_EXISTING);
            }
            pruneQuarantine();
        } catch (IOException ex) {
            Log.warn("Spool: quarantine move failed for " + src.getFileName() + " :: " + ex.getMessage());
        }
    }

    private void pruneQuarantine() {
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(quarantineDir)) {
            for (Path p : ds) {
                if (Files.isRegularFile(p)) {
                    files.add(p);
                }
            }
        } catch (IOException e) {
            return;
        }
        if (files.size() <= quarantineMaxFiles) {
            return;
        }
        files.sort(Comparator.comparingLong((Path p) -> {
            try {
                return Files.getLastModifiedTime(p).toMillis();
            } catch (IOException e) {
                return Long.MAX_VALUE;
            }
        }).thenComparing(p -> p.getFileName().toString()));
        int remove = files.size() - quarantineMaxFiles;
        for (int i = 0; i < remove; i++) {
            try {
                Files.deleteIfExists(files.get(i));
            } catch (IOException ignored) {
                // ignore
            }
        }
    }

    // ------------------------------------------------------------------ diagnostics / counters

    public synchronized Diagnostics diagnostics() {
        return new Diagnostics(index.size(), dropped, quarantined, corrupt, totalBytes, lastError);
    }

    /** 测试/运维只读：当前索引快照（按 seq 排序）。 */
    public synchronized List<Entry> entries() {
        return new ArrayList<>(index.values());
    }

    public synchronized int size() {
        return index.size();
    }

    public synchronized long getDropped() {
        return dropped;
    }

    public synchronized long getQuarantined() {
        return quarantined;
    }

    public synchronized long getCorrupt() {
        return corrupt;
    }

    public synchronized long getTotalBytes() {
        return totalBytes;
    }

    public Path dir() {
        return dir;
    }

    public Path quarantineDir() {
        return quarantineDir;
    }

    private void loadCounters() {
        Path f = dir.resolve("counters.json");
        if (!Files.isRegularFile(f)) {
            return;
        }
        try {
            JsonNode root = mapper.readTree(Files.readAllBytes(f));
            dropped = Math.max(0, root.path("dropped").asLong(0));
            quarantined = Math.max(0, root.path("quarantined").asLong(0));
            corrupt = Math.max(0, root.path("corrupt").asLong(0));
            lastError = root.hasNonNull("lastError") ? root.get("lastError").asText() : null;
        } catch (Exception e) {
            Log.warn("Spool: counters.json unreadable (ignored): " + e.getMessage());
        }
    }

    private void persistCounters() {
        ObjectNode root = mapper.createObjectNode();
        root.put("dropped", dropped);
        root.put("quarantined", quarantined);
        root.put("corrupt", corrupt);
        root.put("lastError", lastError);
        try {
            writeAtomically(dir.resolve("counters.json"), mapper.writeValueAsBytes(root));
        } catch (IOException e) {
            Log.warn("Spool: counters persist failed: " + e.getMessage());
        }
    }

    private void updateFileMetadata(Entry e) {
        try {
            JsonNode parsed = mapper.readTree(Files.readAllBytes(e.file));
            if (parsed == null || !parsed.isObject()) {
                throw new IOException("not a JSON object");
            }
            ObjectNode root = (ObjectNode) parsed;
            root.put("attempts", e.attempts);
            root.put("nextAttemptAtMs", e.nextAttemptAtMs);
            root.put("lastError", e.lastError);
            root.put("replayPending", e.replayPending);
            writeAtomically(e.file, mapper.writeValueAsBytes(root));
        } catch (IOException ex) {
            Log.warn("Spool: metadata update failed batchId=" + e.batchId + " :: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------ atomic file write

    /** 临时文件 → fsync → 原子 rename；不支持 ATOMIC_MOVE 时退化为 REPLACE_EXISTING move。权限 600。 */
    private void writeAtomically(Path target, byte[] content) throws IOException {
        Files.createDirectories(target.toAbsolutePath().getParent());
        Path tmp = target.resolveSibling(".tmp-" + target.getFileName() + "-" + UUID.randomUUID());
        try {
            try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                ByteBuffer buf = ByteBuffer.wrap(content);
                while (buf.hasRemaining()) {
                    ch.write(buf);
                }
                ch.force(true);
            }
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            try {
                Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
            } catch (Exception ignored) {
                // 非 POSIX 文件系统忽略
            }
        } finally {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException ignored) {
                // ignore
            }
        }
    }

    private static String text(JsonNode root, String field) {
        JsonNode n = root.get(field);
        return n == null || n.isNull() ? null : n.asText();
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return null;
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}