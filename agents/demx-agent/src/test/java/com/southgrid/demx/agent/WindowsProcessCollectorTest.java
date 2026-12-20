package com.southgrid.demx.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import oshi.SystemInfo;
import oshi.software.os.OSProcess;
import oshi.software.os.OperatingSystem;

/** W4.4：在真实 Windows 主机上对当前 JVM 进程做 OSHI 采集实测（非 mock）。其它 OS skip。 */
class WindowsProcessCollectorTest {
    private static Map<String, AgentSample> byMetric(List<AgentSample> samples) {
        Map<String, AgentSample> m = new LinkedHashMap<>();
        for (AgentSample s : samples) {
            m.put(s.metric(), s);
        }
        return m;
    }

    @Test
    void collectsRealCurrentJvmProcessByPidNameAndCommand() throws Exception {
        assumeTrue(HostFacts.isWindows(), "Windows-only real probe");
        long pid = ProcessHandle.current().pid();
        OperatingSystem os = new SystemInfo().getOperatingSystem();
        OSProcess self = os.getProcess((int) pid);
        assertNotNull(self, "OSHI 应能读取当前 JVM 进程");
        WindowsProcessCollector c = new WindowsProcessCollector();

        List<AgentSample> first = c.collect(501L, "PID", Long.toString(pid), null, 9L);
        assertEquals(Metrics.PROCESS_METRICS.size(), first.size());
        for (AgentSample s : first) {
            assertEquals("PROCESS", s.resourceType());
            assertEquals(501L, s.resourceId());
            assertEquals(Metrics.PROCESS_FAMILY, s.family());
            assertEquals(Metrics.unitOf(s.metric()), s.unit(), s.metric());
        }
        Map<String, AgentSample> m = byMetric(first);
        assertEquals("OK", m.get("process.exists").status());
        assertEquals(1.0, m.get("process.exists").value());
        AgentSample cpu1 = m.get("process.cpu.usage_percent");
        assertEquals("NO_DATA", cpu1.status(), "首次采样无基线 → NO_DATA，不写 0");
        assertNull(cpu1.value());
        assertNotNull(cpu1.error());
        AgentSample mem = m.get("process.memory.usage_percent");
        assertEquals("OK", mem.status(), "内存: " + mem.error());
        assertNotNull(mem.value());
        assertTrue(mem.value() > 0.0 && mem.value() <= 100.0, "RSS/总内存=" + mem.value());
        AgentSample threads = m.get("process.threads");
        assertEquals("OK", threads.status(), "线程: " + threads.error());
        assertNotNull(threads.value());
        assertTrue(threads.value() >= 1.0, "线程数=" + threads.value());
        AgentSample uptime = m.get("process.uptime_seconds");
        assertEquals("OK", uptime.status(), "uptime: " + uptime.error());
        assertNotNull(uptime.value());
        assertTrue(uptime.value() > 0.0, "JVM 进程运行时长应 >0，实际=" + uptime.value());
        assertTrue(uptime.value() <= os.getSystemUptime() + 1.0);

        // 制造 CPU 时间增量后再次采样：CPU% 必须 OK 且 >0（用 user+kernel 时间差）
        long end = System.nanoTime() + 300_000_000L;
        long x = 0;
        while (System.nanoTime() < end) {
            x += System.nanoTime();
        }
        Thread.sleep(200);
        if (x == -1) {
            System.out.print("");
        }
        Map<String, AgentSample> second = byMetric(c.collect(501L, "PID", Long.toString(pid), null, 9L));
        AgentSample cpu2 = second.get("process.cpu.usage_percent");
        assertEquals("OK", cpu2.status(), "第二次 CPU: " + cpu2.error());
        assertNotNull(cpu2.value());
        assertTrue(cpu2.value() > 0.0, "燃烧 CPU 后 process.cpu.usage_percent 应 >0，实际=" + cpu2.value());

        // NAME 匹配：OSHI 的进程名（Windows 上通常无 .exe，且不区分大小写）；.exe 后缀可省略
        String name = self.getName();
        assertNotNull(name);
        assertEquals(1.0, byMetric(c.collect(502L, "NAME", name, null, 9L)).get("process.exists").value());
        assertEquals(1.0, byMetric(c.collect(503L, "NAME", name.toUpperCase() + ".EXE", null, 9L))
            .get("process.exists").value());
        Map<String, AgentSample> missingName = byMetric(
            c.collect(504L, "NAME", "definitely-not-a-real-process-xyz", null, 9L));
        assertEquals(0.0, missingName.get("process.exists").value());
        assertEquals("OK", missingName.get("process.exists").status());
        for (String k : List.of("process.cpu.usage_percent", "process.memory.usage_percent",
            "process.threads", "process.uptime_seconds")) {
            assertEquals("NO_DATA", missingName.get(k).status(), k);
            assertNull(missingName.get(k).value(), k);
        }

        // COMMAND 匹配完整命令行；argsFilter 生效；PID 不存在 → exists=0 且其余 NO_DATA
        String cmd = self.getCommandLine();
        assertNotNull(cmd);
        assertFalse(cmd.isBlank());
        assertEquals(1.0, byMetric(c.collect(505L, "COMMAND",
            cmd.substring(0, Math.min(cmd.length(), 80)), null, 9L)).get("process.exists").value());
        assertEquals(1.0, byMetric(c.collect(506L, "NAME", name, cmd, 9L))
            .get("process.exists").value());
        assertEquals(0.0, byMetric(c.collect(507L, "NAME", name,
            "args-filter-not-in-cmdline-" + System.nanoTime(), 9L)).get("process.exists").value());

        Map<String, AgentSample> absent = byMetric(c.collect(508L, "PID", "2147483000", null, 9L));
        assertEquals("OK", absent.get("process.exists").status());
        assertEquals(0.0, absent.get("process.exists").value());
        for (String k : List.of("process.cpu.usage_percent", "process.memory.usage_percent",
            "process.threads", "process.uptime_seconds")) {
            assertEquals("NO_DATA", absent.get(k).status(), k);
            assertNull(absent.get(k).value(), k);
        }

        // 同一受管 processId 匹配到另一个 PID（模拟原进程退出/重启）→ 旧基线不得沿用，CPU 重新 NO_DATA
        long otherPid = os.getProcesses().stream()
            .map(OSProcess::getProcessID)
            .filter(p -> p > 0 && p != pid)
            .findFirst().orElse(4);
        AgentSample changedCpu = byMetric(c.collect(501L, "PID", Long.toString(otherPid), null, 9L))
            .get("process.cpu.usage_percent");
        assertEquals("NO_DATA", changedCpu.status(), "匹配进程变化应重置 CPU 基线");
        assertTrue(changedCpu.error() != null && changedCpu.error().contains("进程已重启/匹配进程变化"),
            "error=" + changedCpu.error());

        // retain() 清理已删除受管进程的基线：清空后重新采集必须回到首次 NO_DATA
        c.retain(Set.of());
        AgentSample clearedCpu = byMetric(c.collect(501L, "PID", Long.toString(pid), null, 9L))
            .get("process.cpu.usage_percent");
        assertEquals("NO_DATA", clearedCpu.status(), "retain 后基线应已清理");
    }

    @Test
    void nameMatchingIsCaseInsensitiveAndExeOptional() {
        assertTrue(WindowsProcessCollector.nameMatches("java", "JAVA"));
        assertTrue(WindowsProcessCollector.nameMatches("java", "java.exe"));
        assertTrue(WindowsProcessCollector.nameMatches("java.exe", "java"));
        assertFalse(WindowsProcessCollector.nameMatches("java", "javaw"));
        assertFalse(WindowsProcessCollector.nameMatches(null, "java"));
        assertFalse(WindowsProcessCollector.nameMatches("java", "  "));
    }
}
