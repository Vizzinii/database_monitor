package com.southgrid.demx.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import oshi.SystemInfo;

/**
 * W4.4：在真实 Windows 主机上运行 WindowsHostCollector 与 HostFacts 的实测（非 mock）。
 * 其它 OS 自动 skip；Linux 仍由 HostCollectorTest（/proc 夹具）覆盖。
 */
class WindowsHostCollectorTest {
    private static Map<String, AgentSample> byMetric(List<AgentSample> samples) {
        Map<String, AgentSample> m = new LinkedHashMap<>();
        for (AgentSample s : samples) {
            m.put(s.metric(), s);
        }
        return m;
    }

    @Test
    void collectsRealHostMetricsFromWindows() throws Exception {
        assumeTrue(HostFacts.isWindows(), "Windows-only real probe");
        AtomicBoolean stop = new AtomicBoolean(false);
        List<Thread> burners = new ArrayList<>();
        int n = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        for (int i = 0; i < n; i++) {
            Thread t = new Thread(() -> {
                long x = 0;
                while (!stop.get()) {
                    x += System.nanoTime();
                }
                if (x == -1) {
                    System.out.print("");
                }
            }, "win-cpu-burn-" + i);
            t.setDaemon(true);
            t.start();
            burners.add(t);
        }
        try {
            oshi.software.os.OperatingSystem os = new SystemInfo().getOperatingSystem();
            long upBefore = os.getSystemUptime();
            List<AgentSample> samples = new WindowsHostCollector(700).collect(77L);
            long upAfter = os.getSystemUptime();
            assertEquals(Metrics.HOST_METRICS.size(), samples.size());
            List<String> names = new ArrayList<>();
            for (AgentSample s : samples) {
                names.add(s.metric());
                assertEquals("HOST", s.resourceType());
                assertEquals(77L, s.resourceId());
                assertEquals(Metrics.HOST_FAMILY, s.family());
                assertEquals(Metrics.unitOf(s.metric()), s.unit(), s.metric());
            }
            assertEquals(Metrics.HOST_METRICS, names, "指标名与顺序必须与 Linux/指标字典一致");
            Map<String, AgentSample> m = byMetric(samples);

            AgentSample cpu = m.get("host.cpu.usage_percent");
            assertEquals("OK", cpu.status(), "CPU: " + cpu.error());
            assertNotNull(cpu.value());
            assertTrue(cpu.value() > 0.0, "制造 CPU 负载后使用率应 >0，实际=" + cpu.value());
            assertTrue(cpu.value() <= 100.0, "CPU 使用率范围 0..100，实际=" + cpu.value());

            AgentSample mem = m.get("host.memory.usage_percent");
            assertEquals("OK", mem.status(), "内存: " + mem.error());
            assertNotNull(mem.value());
            assertTrue(mem.value() > 0.0 && mem.value() <= 100.0, "内存使用率=" + mem.value());

            AgentSample swap = m.get("host.swap.usage_percent");
            if ("OK".equals(swap.status())) {
                assertNotNull(swap.value());
                assertTrue(swap.value() >= 0.0 && swap.value() <= 100.0, "页面文件使用率=" + swap.value());
            } else {
                assertEquals("NO_DATA", swap.status());
                assertNull(swap.value());
                assertNotNull(swap.error());
            }

            AgentSample disk = m.get("host.disk.usage_percent");
            assertEquals("OK", disk.status(), "磁盘: " + disk.error());
            assertNotNull(disk.value());
            assertTrue(disk.value() > 0.0 && disk.value() <= 100.0, "磁盘使用率=" + disk.value());
            FileStore store = Files.getFileStore(HostFacts.diskRoot());
            double expected = (store.getTotalSpace() - store.getUsableSpace()) * 100.0 / store.getTotalSpace();
            assertEquals(expected, disk.value(), 1.5, "host.disk.usage 与 HostFacts.diskRoot 同口径");

            String loadReason = "Windows 无 POSIX load → NO_DATA";
            for (String name : List.of("host.load.1m", "host.load.5m", "host.load.15m",
                "host.disk.read_wait_ms_per_op", "host.disk.write_wait_ms_per_op")) {
                AgentSample s = m.get(name);
                assertEquals("NO_DATA", s.status(), loadReason + ": " + name);
                assertNull(s.value(), name + " 不可得时不得写 0");
                assertNotNull(s.error(), name + " 必须记录原因");
            }

            for (String name : List.of("host.net.rx_kbps", "host.net.tx_kbps", "host.disk.read_kbps",
                "host.disk.write_kbps")) {
                AgentSample s = m.get(name);
                assertEquals("OK", s.status(), name + ": " + s.error());
                assertNotNull(s.value(), name);
                assertTrue(s.value() >= 0.0, name);
            }

            AgentSample uptime = m.get("host.uptime_seconds");
            assertEquals("OK", uptime.status(), "uptime: " + uptime.error());
            assertNotNull(uptime.value());
            assertTrue(uptime.value() >= upBefore - 2 && uptime.value() <= upAfter + 2,
                "uptime=" + uptime.value() + " before=" + upBefore + " after=" + upAfter);
        } finally {
            stop.set(true);
            for (Thread t : burners) {
                t.join(1000);
            }
        }
    }

    @Test
    void hostFactsAreRealOnWindows() throws Exception {
        assumeTrue(HostFacts.isWindows(), "Windows-only real probe");
        assertEquals("Windows", HostFacts.osName());
        String osVersion = HostFacts.osVersion();
        assertNotNull(osVersion);
        assertFalse(osVersion.isBlank(), "Windows osVersion 不能为空");
        assertTrue(osVersion.contains("Windows"), "osVersion=" + osVersion);
        assertNotNull(HostFacts.arch());
        assertFalse(HostFacts.arch().isBlank());
        assertTrue(HostFacts.cpuCores() > 0);

        long memMb = HostFacts.memTotalMb();
        long oshiMemMb = new SystemInfo().getHardware().getMemory().getTotal() / (1024L * 1024L);
        assertTrue(memMb > 0, "memTotalMb 不能为 0: " + memMb);
        assertEquals(oshiMemMb, memMb, 2.0, "memTotalMb 应来自真实物理内存");

        long diskMb = HostFacts.diskTotalMb();
        long expectedDiskMb = Files.getFileStore(HostFacts.diskRoot()).getTotalSpace() / 1024L / 1024L;
        assertTrue(diskMb > 0, "diskTotalMb 不能为 0: " + diskMb);
        assertEquals(expectedDiskMb, diskMb);

        String hostname = HostFacts.hostname();
        assertNotNull(hostname);
        assertFalse(hostname.isBlank());
        assertNotEquals("unknown", hostname);

        List<String> ips = HostFacts.ipList();
        assertFalse(ips.isEmpty(), "Windows ipList 不能为空");
        Set<String> local = new HashSet<>();
        for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
            if (ni.isUp() && !ni.isLoopback()) {
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address) {
                        local.add(a.getHostAddress());
                    }
                }
            }
        }
        for (String ip : ips) {
            assertTrue(ip.matches("^\\d{1,3}(\\.\\d{1,3}){3}$"), "非法 IPv4: " + ip);
            assertNotEquals("127.0.0.1", ip);
            assertTrue(local.contains(ip), "ipList 必须是真实本机接口地址: " + ip + " local=" + local);
        }
        assertTrue(HostFacts.isWindows());
    }
}
