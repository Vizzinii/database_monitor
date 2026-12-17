package com.southgrid.demx.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HostCollectorTest {
    private static void writeProc(Path proc, long cpuUser, long cpuSystem, long cpuIdle, long cpuIowait,
                                  long netRx, long netTx, long diskRead, long diskWrite) throws Exception {
        Files.writeString(proc.resolve("stat"),
            "cpu  " + cpuUser + " 0 " + cpuSystem + " " + cpuIdle + " " + cpuIowait + " 0 0 0 0 0\n"
                + "cpu0 100 0 50 800 50 0 0 0 0 0\n");
        Files.writeString(proc.resolve("meminfo"),
            "MemTotal:        2048000 kB\nMemFree:          100000 kB\nMemAvailable:    1024000 kB\n"
                + "Buffers:          100000 kB\nCached:           200000 kB\nSwapTotal:       1048576 kB\n"
                + "SwapFree:         524288 kB\n");
        Files.writeString(proc.resolve("loadavg"), "1.50 0.75 0.25 1/100 1234\n");
        Files.writeString(proc.resolve("uptime"), "12345.67 1000.00\n");
        Files.createDirectories(proc.resolve("net"));
        Files.writeString(proc.resolve("net/dev"),
            "Inter-|   Receive                                                |  Transmit\n"
                + " face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed\n"
                + "    lo: 999999 0 0 0 0 0 0 0 999999 0 0 0 0 0 0 0\n"
                + "  eth0: " + netRx + " 10 0 0 0 0 0 0 " + netTx + " 20 0 0 0 0 0 0\n");
        Files.writeString(proc.resolve("diskstats"),
            "   8       0 sda 10 0 " + diskRead + " 0 20 0 " + diskWrite + " 0 0 0 0 0 0 0\n"
                + "   8       1 sda1 1 0 999999 0 1 0 999999 0 0 0 0 0 0 0\n"
                + "   7       0 loop0 1 0 999999 0 1 0 999999 0 0 0 0 0 0 0\n");
    }

    @Test
    void collectsAllHostMetricsWithDeltas(@TempDir Path dir) throws Exception {
        Path proc = dir.resolve("proc");
        Path fs = dir.resolve("fs-root");
        Files.createDirectories(proc);
        Files.createDirectories(fs);
        writeProc(proc, 100, 50, 800, 50, 1000, 2000, 100, 200);
        Thread writer = new Thread(() -> {
            try {
                Thread.sleep(100);
                writeProc(proc, 200, 100, 1000, 50, 21000, 12000, 1100, 1200);
            } catch (Exception ignored) {
                // test thread
            }
        });
        writer.start();
        HostCollector collector = new HostCollector(proc, fs, 300);
        List<AgentSample> samples = collector.collect(7L);
        writer.join();
        assertEquals(Metrics.HOST_METRICS.size(), samples.size());
        Map<String, AgentSample> byMetric = new LinkedHashMap<>();
        for (AgentSample s : samples) {
            byMetric.put(s.metric(), s);
            assertEquals("HOST", s.resourceType());
            assertEquals(7L, s.resourceId());
            assertEquals("host.stat", s.family());
            assertEquals("OK", s.status(), s.metric() + " -> " + s.error());
            assertNotNull(s.value(), s.metric());
        }
        // 第一次 total=1000 idle=850；第二次 total=1350 idle=1050 → busy=150/350 = 42.86%
        assertEquals(42.86, byMetric.get("host.cpu.usage_percent").value(), 0.01);
        assertEquals(50.0, byMetric.get("host.memory.usage_percent").value(), 0.01);
        assertEquals(50.0, byMetric.get("host.swap.usage_percent").value(), 0.01);
        assertTrue(byMetric.get("host.disk.usage_percent").value() >= 0);
        assertEquals(1.5, byMetric.get("host.load.1m").value(), 0.001);
        assertTrue(byMetric.get("host.net.rx_kbps").value() > 0);
        assertTrue(byMetric.get("host.net.tx_kbps").value() > 0);
        assertTrue(byMetric.get("host.disk.read_kbps").value() > 0);
        assertTrue(byMetric.get("host.disk.write_kbps").value() > 0);
        assertEquals(12345.67, byMetric.get("host.uptime_seconds").value(), 0.01);
    }

    @Test
    void cpuWithoutCounterChangeIsNoDataNotNullZero(@TempDir Path dir) throws Exception {
        Path proc = dir.resolve("proc");
        Path fs = dir.resolve("fs-root");
        Files.createDirectories(proc);
        Files.createDirectories(fs);
        writeProc(proc, 100, 50, 800, 50, 1000, 2000, 100, 200);
        HostCollector collector = new HostCollector(proc, fs, 30);
        List<AgentSample> samples = collector.collect(1L);
        AgentSample cpu = samples.stream().filter(s -> s.metric().equals("host.cpu.usage_percent")).findFirst().orElseThrow();
        assertEquals("NO_DATA", cpu.status());
        assertTrue(cpu.value() == null);
        assertNotNull(cpu.error());
    }
}
