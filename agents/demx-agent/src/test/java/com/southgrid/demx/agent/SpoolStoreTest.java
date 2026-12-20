package com.southgrid.demx.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * W4.1 持久化 spool 单测：原子写/崩溃恢复/损坏隔离/ACK 删除/4xx 隔离/容量淘汰/指数退避/计数持久化。
 */
class SpoolStoreTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static Map<String, Object> body(String batchId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("batchId", batchId);
        body.put("collectedAt", "2026-12-20T10:00:00+08:00");
        body.put("configVersion", 3);
        List<Map<String, Object>> samples = new ArrayList<>();
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("family", "host.stat");
        s.put("resourceType", "HOST");
        s.put("resourceId", 1);
        s.put("metric", "host.cpu.usage_percent");
        s.put("value", 12.5);
        s.put("status", "OK");
        samples.add(s);
        body.put("samples", samples);
        return body;
    }

    private static SpoolStore open(Path dir) {
        return SpoolStore.open(dir, 1024 * 1024, 100, 1000, 8000, 10);
    }

    private static long files(Path dir, String prefix) throws Exception {
        try (Stream<Path> s = Files.list(dir)) {
            return s.filter(Files::isRegularFile).filter(p -> p.getFileName().toString().startsWith(prefix)).count();
        }
    }

    @Test
    void enqueueWritesOneAtomicFileWithPayloadAndMetadata(@TempDir Path dir) throws Exception {
        SpoolStore spool = open(dir);
        SpoolStore.Entry e = spool.enqueue(body("b-1"));
        assertNotNull(e);
        assertEquals("b-1", e.batchId);
        assertEquals(1, spool.size());
        assertTrue(Files.isRegularFile(e.file));
        assertEquals(0, files(dir, ".tmp-"), "原子 rename 后不应残留临时文件");
        JsonNode root = MAPPER.readTree(Files.readAllBytes(e.file));
        assertEquals("b-1", root.path("batchId").asText());
        assertEquals("2026-12-20T10:00:00+08:00", root.path("collectedAt").asText());
        assertEquals(0, root.path("attempts").asInt());
        assertEquals(e.bytes, root.path("bytes").asLong());
        assertEquals("b-1", root.path("body").path("batchId").asText());
        assertEquals("host.cpu.usage_percent", root.path("body").path("samples").get(0).path("metric").asText());
        assertTrue(root.has("queuedAtMs"));
        Map<String, Object> payload = spool.payload(e);
        assertNotNull(payload);
        assertEquals("b-1", payload.get("batchId"));
        // 同 batchId 重复 enqueue 幂等（不新增文件/不重复计字节）
        long bytes = spool.getTotalBytes();
        SpoolStore.Entry again = spool.enqueue(body("b-1"));
        assertEquals(e.seq, again.seq);
        assertEquals(1, spool.size());
        assertEquals(bytes, spool.getTotalBytes());
    }

    @Test
    void restartScanRecoversPayloadAndMetadata(@TempDir Path dir) throws Exception {
        SpoolStore spool = open(dir);
        SpoolStore.Entry e1 = spool.enqueue(body("b-1"));
        SpoolStore.Entry e2 = spool.enqueue(body("b-2"));
        spool.retryLater(e1, 100000L, "HTTP 503");
        // 新实例（模拟进程重启）扫描目录恢复：seq 顺序、attempts/nextAttemptAt/lastError 持久化，recovered=true
        SpoolStore reopened = open(dir);
        assertEquals(2, reopened.size());
        List<SpoolStore.Entry> entries = reopened.entries();
        assertEquals("b-1", entries.get(0).batchId);
        assertEquals("b-2", entries.get(1).batchId);
        assertEquals(1, entries.get(0).attempts);
        assertEquals(101000L, entries.get(0).nextAttemptAtMs);
        assertEquals("HTTP 503", entries.get(0).lastError);
        assertTrue(entries.get(0).recovered);
        assertEquals(0, entries.get(1).attempts);
        assertNotNull(reopened.payload(entries.get(0)));
        assertEquals("b-2", reopened.payload(entries.get(1)).get("batchId"));
        // 重启后新 enqueue 的 seq 不复用
        SpoolStore.Entry e3 = reopened.enqueue(body("b-3"));
        assertTrue(e3.seq > Math.max(e1.seq, e2.seq));
        assertEquals(3, reopened.size());
    }

    @Test
    void corruptFilesAreQuarantinedWithoutBreakingRecovery(@TempDir Path dir) throws Exception {
        SpoolStore spool = open(dir);
        SpoolStore.Entry good = spool.enqueue(body("good-1"));
        Files.writeString(dir.resolve("batch-999999.json"), "{not json");
        Files.writeString(dir.resolve(".tmp-batch-5.json-dead"), "partial");
        SpoolStore reopened = open(dir);
        assertEquals(1, reopened.size());
        assertEquals("good-1", reopened.entries().get(0).batchId);
        assertEquals(1, reopened.getCorrupt());
        assertEquals(1, reopened.getQuarantined());
        assertNotNull(reopened.diagnostics().lastError());
        assertEquals(1, files(reopened.quarantineDir(), "batch-"));
        assertEquals(0, files(dir, ".tmp-"), "残留临时文件应被清理");
        assertTrue(Files.isRegularFile(good.file));
        // 缺失必填字段同样隔离
        Files.writeString(dir.resolve("batch-999998.json"), "{\"batchId\":\"x\"}");
        SpoolStore third = open(dir);
        assertEquals(2, third.getCorrupt());
        assertEquals(2, third.getQuarantined());
        assertEquals(1, third.size());
    }

    @Test
    void ackDeletesFileAndEntry(@TempDir Path dir) throws Exception {
        SpoolStore spool = open(dir);
        SpoolStore.Entry e = spool.enqueue(body("b-1"));
        assertTrue(Files.exists(e.file));
        assertTrue(spool.ack(e));
        assertFalse(Files.exists(e.file));
        assertEquals(0, spool.size());
        assertEquals(0, spool.getTotalBytes());
        assertTrue(spool.entries().isEmpty());
        // 再次 ack 同一 Entry 幂等返回 false
        assertFalse(spool.ack(e));
        assertEquals(0, open(dir).size());
    }

    @Test
    void retryBackoffIsExponentialCappedAndPersisted(@TempDir Path dir) throws Exception {
        SpoolStore spool = open(dir);
        SpoolStore.Entry e = spool.enqueue(body("b-1"));
        assertEquals(1000L, spool.backoffMs(1));
        assertEquals(2000L, spool.backoffMs(2));
        assertEquals(4000L, spool.backoffMs(3));
        assertEquals(8000L, spool.backoffMs(4));
        assertEquals(8000L, spool.backoffMs(50));
        assertEquals(1, spool.due(0L).size());
        spool.retryLater(e, 50000L, "HTTP 500");
        assertEquals(51000L, e.nextAttemptAtMs);
        assertTrue(spool.due(50999L).isEmpty(), "退避期内不得重试（不忙等）");
        assertEquals(1, spool.due(51000L).size());
        spool.retryLater(e, 51000L, "timeout");
        assertEquals(53000L, e.nextAttemptAtMs);
        assertEquals(2, e.attempts);
        SpoolStore reopened = open(dir);
        assertEquals(2, reopened.entries().get(0).attempts);
        assertEquals(53000L, reopened.entries().get(0).nextAttemptAtMs);
        assertEquals("timeout", reopened.entries().get(0).lastError);
    }

    @Test
    void quarantineOn4xxMovesFileAndCountsPersist(@TempDir Path dir) throws Exception {
        SpoolStore spool = open(dir);
        SpoolStore.Entry e = spool.enqueue(body("b-bad"));
        spool.quarantine(e, "HTTP 400 code=INVALID_BATCH");
        assertEquals(0, spool.size());
        assertEquals(1, spool.getQuarantined());
        assertEquals(0, spool.getDropped());
        assertFalse(Files.exists(e.file));
        assertEquals(1, files(dir.resolve("quarantined"), "batch-"));
        JsonNode q = MAPPER.readTree(Files.readAllBytes(spool.quarantineDir().resolve(e.file.getFileName())));
        assertTrue(q.path("quarantineReason").asText().contains("INVALID_BATCH"));
        assertTrue(q.path("quarantinedAtMs").asLong() > 0);
        assertTrue(q.path("body").isObject());
        assertTrue(spool.due(Long.MAX_VALUE).isEmpty());
        SpoolStore reopened = open(dir);
        assertEquals(0, reopened.size());
        assertEquals(1, reopened.getQuarantined());
        assertEquals(1, reopened.diagnostics().quarantined());
    }

    @Test
    void unreadablePayloadQuarantinedAtReadTime(@TempDir Path dir) throws Exception {
        SpoolStore spool = open(dir);
        SpoolStore.Entry e = spool.enqueue(body("b-1"));
        Files.writeString(e.file, "corrupted after startup");
        assertNull(spool.payload(e));
        assertEquals(1, spool.getCorrupt());
        assertEquals(1, spool.getQuarantined());
        assertEquals(0, spool.size());
    }

    @Test
    void capacityByBatchCountEvictsOldest(@TempDir Path dir) throws Exception {
        SpoolStore spool = SpoolStore.open(dir, 1024 * 1024, 3, 1000, 8000, 10);
        SpoolStore.Entry e1 = spool.enqueue(body("b-1"));
        spool.enqueue(body("b-2"));
        spool.enqueue(body("b-3"));
        assertEquals(3, spool.size());
        assertTrue(Files.exists(e1.file));
        spool.enqueue(body("b-4"));
        assertEquals(3, spool.size());
        assertEquals(1, spool.getDropped());
        assertEquals(1, spool.diagnostics().dropped());
        assertFalse(Files.exists(e1.file), "最旧批次文件应被删除");
        assertEquals("b-2", spool.entries().get(0).batchId);
        assertEquals("b-4", spool.entries().get(2).batchId);
        assertNotNull(spool.diagnostics().lastError());
        // dropped 计数持久化：重启后仍可见
        SpoolStore reopened = open(dir);
        assertEquals(1, reopened.getDropped());
        assertEquals(3, reopened.size());
    }

    @Test
    void capacityByBytesEvictsOldest(@TempDir Path dir) throws Exception {
        SpoolStore probe = SpoolStore.open(dir.resolve("probe"), 1024 * 1024, 100, 1000, 8000, 10);
        long one = probe.enqueue(body("probe")).bytes;
        Path d2 = dir.resolve("bytes");
        long maxBytes = one * 5 / 2; // 可容纳 2 批，但 3 批超限
        SpoolStore spool = SpoolStore.open(d2, maxBytes, 100, 1000, 8000, 10);
        SpoolStore.Entry e1 = spool.enqueue(body("b-1"));
        spool.enqueue(body("b-2"));
        assertEquals(2, spool.size());
        spool.enqueue(body("b-3"));
        assertEquals(2, spool.size());
        assertTrue(spool.getTotalBytes() <= maxBytes);
        assertEquals(1, spool.getDropped());
        assertFalse(Files.exists(e1.file));
        assertEquals("b-2", spool.entries().get(0).batchId);
        // 单批本身超上限：写入后立即被淘汰（不 OOM，不无限增长），计数可见
        Path d3 = dir.resolve("tiny");
        SpoolStore tiny = SpoolStore.open(d3, 10, 100, 1000, 8000, 10);
        assertNull(tiny.enqueue(body("too-big")));
        assertEquals(0, tiny.size());
        assertEquals(1, tiny.getDropped());
    }

    @Test
    void quarantinePruneKeepsBoundedFiles(@TempDir Path dir) throws Exception {
        SpoolStore spool = SpoolStore.open(dir, 1024 * 1024, 100, 1000, 8000, 2);
        for (int i = 0; i < 4; i++) {
            SpoolStore.Entry e = spool.enqueue(body("q-" + i));
            spool.quarantine(e, "HTTP 400");
        }
        assertEquals(4, spool.getQuarantined());
        assertTrue(files(spool.quarantineDir(), "batch-") <= 2, "quarantined/ 目录应有上限");
    }

    @Test
    void singleOversizedBatchIsRejectedWithoutEvictingExistingBacklog(@TempDir Path dir) throws Exception {
        SpoolStore probe = SpoolStore.open(dir.resolve("probe-oversize"), 1024 * 1024, 100, 1000, 8000, 10);
        long one = probe.enqueue(body("probe")).bytes;
        Path d = dir.resolve("oversize-existing");
        SpoolStore spool = SpoolStore.open(d, one * 3, 100, 1000, 8000, 10);
        SpoolStore.Entry e1 = spool.enqueue(body("b-1"));
        SpoolStore.Entry e2 = spool.enqueue(body("b-2"));
        Map<String, Object> huge = body("too-big");
        huge.put("pad", "x".repeat(5000));
        assertNull(spool.enqueue(huge), "single oversized batch must be rejected");
        assertEquals(2, spool.size(), "existing backlog must not be evicted by an oversized newcomer");
        assertTrue(Files.exists(e1.file) && Files.exists(e2.file));
        assertEquals(1, spool.getDropped());
        assertNotNull(spool.diagnostics().lastError());
    }
}
