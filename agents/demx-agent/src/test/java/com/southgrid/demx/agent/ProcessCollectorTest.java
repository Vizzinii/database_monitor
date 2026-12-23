package com.southgrid.demx.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** W2.4 Linux /proc 进程采集单元测试（临时 proc 目录，不依赖真实进程）。 */
class ProcessCollectorTest {
    @TempDir
    Path tmp;

    private static final String REST = "S 1 1 0 0 0 0 0 0 0 0 %d %d 0 0 20 0 %d 0 %d 0 %d";

    private Path makeProc(long pid, String comm, String cmdline, long utime, long stime, int threads,
                         long starttime, long rssPages) throws Exception {
        Path proc = tmp.resolve("proc");
        Files.createDirectories(proc.resolve(Long.toString(pid)));
        Files.writeString(proc.resolve("meminfo"), "MemTotal:       1024000 kB\nMemFree: 1 kB\n");
        Files.writeString(proc.resolve("uptime"), "2000.00 1000.00\n");
        String stat = pid + " (" + comm + ") " + String.format(REST, utime, stime, threads, starttime, rssPages) + "\n";
        Files.writeString(proc.resolve(Long.toString(pid)).resolve("stat"), stat);
        Files.write(proc.resolve(Long.toString(pid)).resolve("cmdline"),
            (cmdline + "\0").getBytes(StandardCharsets.UTF_8));
        return proc;
    }

    private static Map<String, AgentSample> byMetric(List<AgentSample> samples) {
        return samples.stream().collect(Collectors.toMap(AgentSample::metric, s -> s));
    }

    @Test
    void collectsRealFieldsFromProcAndComputesUptimeAndMemory() throws Exception {
        Path proc = makeProc(1234, "dmserver", "dmserver -d /opt/dm", 200, 100, 7, 1000, 256);
        ProcessCollector pc = new ProcessCollector(proc);
        List<AgentSample> first = pc.collect(55L, "NAME", "dmserver", null, 1L);
        Map<String, AgentSample> m = byMetric(first);
        assertEquals(5, first.size());
        assertEquals("OK", m.get("process.exists").status());
        assertEquals(1.0, m.get("process.exists").value());
        assertEquals("OK", m.get("process.threads").status());
        assertEquals(7.0, m.get("process.threads").value());
        assertEquals("NO_DATA", m.get("process.cpu.usage_percent").status(), "首次采样无 CPU 基线 → NO_DATA，不写 0");
        assertEquals("OK", m.get("process.uptime_seconds").status());
        assertEquals(1990.0, m.get("process.uptime_seconds").value(), 0.1);
        assertEquals("OK", m.get("process.memory.usage_percent").status());
        // 256 pages * 4096 / 1024 = 1024 KB；/ 1024000 KB * 100 = 0.1 %
        assertEquals(0.1, m.get("process.memory.usage_percent").value(), 0.01);
        assertEquals("PROCESS", first.get(0).resourceType());
        assertEquals(55L, first.get(0).resourceId());
        // 第二次采样（同一 processId）有 CPU 基线，计数增加 → OK
        Thread.sleep(150);
        makeProc(1234, "dmserver", "dmserver -d /opt/dm", 400, 100, 7, 1000, 256);
        List<AgentSample> second = pc.collect(55L, "NAME", "dmserver", null, 1L);
        AgentSample cpu = byMetric(second).get("process.cpu.usage_percent");
        assertEquals("OK", cpu.status());
        assertNotNull(cpu.value());
        assertTrue(cpu.value() >= 0.0);
    }

    @Test
    void missingProcessIsExistsZeroNotError() throws Exception {
        Path proc = makeProc(1234, "dmserver", "dmserver -d /opt/dm", 200, 100, 7, 1000, 256);
        ProcessCollector pc = new ProcessCollector(proc);
        List<AgentSample> s = pc.collect(56L, "NAME", "no-such-process", null, 1L);
        Map<String, AgentSample> m = byMetric(s);
        assertEquals(5, s.size());
        assertEquals("OK", m.get("process.exists").status());
        assertEquals(0.0, m.get("process.exists").value(), "进程存在性探针成功：真实不存在 exists=0");
        for (String k : List.of("process.cpu.usage_percent", "process.memory.usage_percent",
            "process.threads", "process.uptime_seconds")) {
            assertEquals("NO_DATA", m.get(k).status(), k + " 在进程不存在时为 NO_DATA 而非 0");
            assertEquals(null, m.get(k).value());
        }
    }

    @Test
    void earliestStartTimeWinsAmongMultipleMatchesAndArgsFilterApplies() throws Exception {
        Path proc = makeProc(1234, "dmserver", "dmserver -d /opt/dmworker", 200, 100, 7, 1000, 256);
        makeProc(2345, "dmserver", "dmserver -d /opt/dm", 300, 50, 3, 500, 512);
        ProcessCollector pc = new ProcessCollector(proc);
        Map<String, AgentSample> m = byMetric(pc.collect(57L, "NAME", "dmserver", "-d /opt/dm", 1L));
        assertEquals(3.0, m.get("process.threads").value(), "argsFilter 生效：应命中 cmdline 含 -d /opt/dm 的 2345");
        // 无 argsFilter：NAME 命中 1234 与 2345，应选 starttime 更小（更早启动）的 2345
        Map<String, AgentSample> all = byMetric(pc.collect(58L, "NAME", "dmserver", null, 1L));
        assertEquals(3.0, all.get("process.threads").value(), "多匹配选启动最早（starttime 500 < 1000）");
        assertEquals(1995.0, all.get("process.uptime_seconds").value(), 0.1);
    }

    @Test
    void commandMatchRequiresSubstringOfFullCmdline() throws Exception {
        Path proc = makeProc(1234, "java", "java -jar /opt/demx/server.jar --port 18085", 200, 100, 30, 100, 1024);
        ProcessCollector pc = new ProcessCollector(proc);
        Map<String, AgentSample> hit = byMetric(pc.collect(59L, "COMMAND", "server.jar --port", null, 1L));
        assertEquals(1.0, hit.get("process.exists").value());
        Map<String, AgentSample> miss = byMetric(pc.collect(59L, "COMMAND", "not-there", null, 1L));
        assertEquals(0.0, miss.get("process.exists").value());
    }

    @Test
    void vmRssFromStatusIsUsedInsteadOfPageCountForArm64CorrectMemory() throws Exception {
        Path proc = makeProc(1234, "dmserver", "dmserver -d /opt/dm", 200, 100, 7, 1000, 256);
        // 模拟 ARM64 64KB 页：stat 的 rss 页数若按 4096 算会少算 16 倍；status 的 VmRSS 直接给 kB。
        Files.writeString(proc.resolve("1234").resolve("status"),
            "Name:\tdmserver\nVmSize:\t  100000 kB\nVmRSS:\t    2048 kB\nThreads:\t7\n");
        ProcessCollector pc = new ProcessCollector(proc);
        Map<String, AgentSample> m = byMetric(pc.collect(61L, "NAME", "dmserver", null, 1L));
        // 2048 kB / 1024000 kB * 100 = 0.2%（旧按 256 页 × 4096 = 0.1%）
        assertEquals(0.2, m.get("process.memory.usage_percent").value(), 0.01,
            "must use /proc/<pid>/status VmRSS (kB) rather than rss pages * 4096");
    }

    @Test
    void missingStatusFallsBackToPageCount() throws Exception {
        Path proc = makeProc(1234, "dmserver", "dmserver -d /opt/dm", 200, 100, 7, 1000, 256);
        assertTrue(Files.notExists(proc.resolve("1234").resolve("status")));
        ProcessCollector pc = new ProcessCollector(proc);
        Map<String, AgentSample> m = byMetric(pc.collect(62L, "NAME", "dmserver", null, 1L));
        assertEquals(0.1, m.get("process.memory.usage_percent").value(), 0.01,
            "no status/VmRSS -> legacy rss pages fallback");
    }

}
