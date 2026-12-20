package com.southgrid.demx.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import oshi.SystemInfo;
import oshi.software.os.OSProcess;
import oshi.software.os.OperatingSystem;

/**
 * W4.4 Windows 受管进程采集（OSHI core 6.9.3；只读）。
 *
 * <p>与 Linux {@link ProcessCollector} 保持同一 PROCESS 指标名与状态语义：</p>
 * <ul>
 *   <li>matchType=NAME：进程名匹配（Windows 不区分大小写，{@code .exe} 后缀可省略，等价 {@code java} / {@code java.exe}）。</li>
 *   <li>matchType=COMMAND：OSHI 取到的完整命令行包含 matchValue（区分大小写，与 Linux 一致）。</li>
 *   <li>matchType=PID：进程 ID 等于 matchValue。</li>
 *   <li>argsFilter 非空时还要求命令行包含该子串；多个匹配取启动最早（getStartTime 最小），相同则最小 PID。</li>
 * </ul>
 *
 * <p>exists=1/0 为真实状态；进程不存在时 exists=0(OK)、其余指标 NO_DATA(null)。
 * CPU% 用 OSHI OSProcess user+kernel 时间（ms）相对上次采样的差分（首次 NO_DATA；绑定 pid+startTime，进程重启后重新建立基线）；
 * 内存%=RSS(ResidentSetSize)/主机总内存；线程数=getThreadCount；uptime=getUpTime（ms→s）。</p>
 */
public final class WindowsProcessCollector implements ProcessMetricsCollector {
    static {
        // 重要：OSHI 默认对每个进程单独 WMI 查命令行（250 进程实测 ~20s/次）。
        // 打开 OSHI 自带的批量 WMI 命令行缓存（~200ms 查全部）后，COMMAND/argsFilter 匹配才可在采集周期内完成。
        // 必须在 WindowsOSProcess 类加载前设置（AgentMain 构造时先加载本类；main 也在早期设置）。
        if (System.getProperty("oshi.os.windows.commandline.batch") == null) {
            System.setProperty("oshi.os.windows.commandline.batch", "true");
        }
    }

    private final Map<Long, CpuBaseline> baselines = new ConcurrentHashMap<>();
    private volatile SystemInfo systemInfo;

    private static final class CpuBaseline {
        long cpuMs;
        long nanos;
        long pid;
        long startTime;
    }

    private SystemInfo info() {
        SystemInfo si = systemInfo;
        if (si == null) {
            si = new SystemInfo();
            systemInfo = si;
        }
        return si;
    }

    @Override
    public List<AgentSample> collect(long processId, String matchType, String matchValue, String argsFilter, long hostId)
        throws Exception {
        String fam = Metrics.PROCESS_FAMILY;
        String type = matchType == null ? "NAME" : matchType.trim().toUpperCase(Locale.ROOT);
        OperatingSystem os = info().getOperatingSystem();
        OSProcess match = findMatch(os, type, matchValue, argsFilter);
        if (match == null) {
            baselines.remove(processId);
            List<AgentSample> out = new ArrayList<>();
            out.add(AgentSample.ok(fam, "PROCESS", processId, "process.exists", 0, "bool"));
            for (String m : Metrics.PROCESS_METRICS) {
                if (!"process.exists".equals(m)) {
                    out.add(AgentSample.noData(fam, "PROCESS", processId, m, Metrics.unitOf(m), "进程不存在"));
                }
            }
            return out;
        }
        long nowNanos = System.nanoTime();
        List<AgentSample> out = new ArrayList<>();
        out.add(AgentSample.ok(fam, "PROCESS", processId, "process.exists", 1, "bool"));

        // CPU%：delta(user+kernel ms) / delta elapsed ms * 100（与 Linux ticks 口径一致：单核百分比，多线程可 >100）
        long cpuMs = match.getUserTime() + match.getKernelTime();
        CpuBaseline prev = baselines.get(processId);
        if (prev == null || prev.pid != match.getProcessID() || prev.startTime != match.getStartTime()) {
            out.add(AgentSample.noData(fam, "PROCESS", processId, "process.cpu.usage_percent", "%",
                prev == null ? "首次采样无 CPU 时间基线" : "进程已重启/匹配进程变化，等待新的 CPU 基线"));
        } else {
            long elapsed = nowNanos - prev.nanos;
            long deltaMs = cpuMs - prev.cpuMs;
            if (elapsed <= 100_000_000L) {
                out.add(AgentSample.noData(fam, "PROCESS", processId, "process.cpu.usage_percent", "%",
                    "采样区间过短，无法计算 CPU 使用率"));
            } else if (deltaMs < 0) {
                out.add(AgentSample.noData(fam, "PROCESS", processId, "process.cpu.usage_percent", "%",
                    "进程 CPU 计数回退（可能 PID 被复用），等待下一周期"));
            } else {
                double pct = deltaMs * 100.0 / (elapsed / 1_000_000.0);
                out.add(AgentSample.ok(fam, "PROCESS", processId, "process.cpu.usage_percent",
                    HostCollector.round2(pct), "%"));
            }
        }
        CpuBaseline nb = new CpuBaseline();
        nb.cpuMs = cpuMs;
        nb.nanos = nowNanos;
        nb.pid = match.getProcessID();
        nb.startTime = match.getStartTime();
        baselines.put(processId, nb);

        // 内存占用率 = RSS bytes / 主机总内存 bytes（与 Linux RSS/MemTotal 语义一致）
        long memTotal = info().getHardware().getMemory().getTotal();
        if (memTotal <= 0) {
            out.add(AgentSample.noData(fam, "PROCESS", processId, "process.memory.usage_percent", "%",
                "主机总内存不可用"));
        } else {
            long rss = Math.max(0L, match.getResidentSetSize());
            double pct = rss * 100.0 / memTotal;
            out.add(AgentSample.ok(fam, "PROCESS", processId, "process.memory.usage_percent",
                HostCollector.round2(pct), "%"));
        }
        out.add(AgentSample.ok(fam, "PROCESS", processId, "process.threads", match.getThreadCount(), "count"));
        long upMs = match.getUpTime();
        if (upMs < 0) {
            out.add(AgentSample.noData(fam, "PROCESS", processId, "process.uptime_seconds", "s",
                "OSHI 无法取得进程运行时长"));
        } else {
            out.add(AgentSample.ok(fam, "PROCESS", processId, "process.uptime_seconds",
                HostCollector.round2(upMs / 1000.0), "s"));
        }
        return out;
    }

    @Override
    public void retain(Set<Long> validIds) {
        baselines.keySet().retainAll(validIds);
    }

    private OSProcess findMatch(OperatingSystem os, String type, String matchValue, String argsFilter) {
        if (matchValue == null || matchValue.isBlank()) {
            return null;
        }
        boolean hasArgsFilter = argsFilter != null && !argsFilter.isBlank();
        if ("PID".equals(type)) {
            long pid;
            try {
                pid = Long.parseLong(matchValue.trim());
            } catch (NumberFormatException e) {
                return null;
            }
            if (pid < 0 || pid > Integer.MAX_VALUE) {
                return null;
            }
            OSProcess info = os.getProcess((int) pid);
            if (info == null || info.getProcessID() != pid) {
                return null;
            }
            if (hasArgsFilter && !commandContains(info, argsFilter)) {
                return null;
            }
            return info;
        }
        if (!"NAME".equals(type) && !"COMMAND".equals(type)) {
            throw new IllegalArgumentException("未知 matchType: " + type);
        }
        OSProcess best = null;
        for (OSProcess p : os.getProcesses()) {
            if (p == null) {
                continue;
            }
            boolean hit;
            if ("NAME".equals(type)) {
                hit = nameMatches(p.getName(), matchValue);
            } else {
                hit = commandContains(p, matchValue);
            }
            if (hit && hasArgsFilter) {
                hit = commandContains(p, argsFilter);
            }
            if (hit && (best == null || earlier(p, best))) {
                best = p;
            }
        }
        return best;
    }

    private static boolean commandContains(OSProcess p, String needle) {
        String cmd = p.getCommandLine();
        return cmd != null && cmd.contains(needle);
    }

    /** Windows 进程名不区分大小写；.exe 后缀可省略（java 与 java.exe 等价）。 */
    static boolean nameMatches(String actual, String wanted) {
        if (actual == null || wanted == null) {
            return false;
        }
        String a = actual.trim();
        String b = wanted.trim();
        if (a.isEmpty() || b.isEmpty()) {
            return false;
        }
        if (a.toLowerCase(Locale.ROOT).endsWith(".exe")) {
            a = a.substring(0, a.length() - 4);
        }
        if (b.toLowerCase(Locale.ROOT).endsWith(".exe")) {
            b = b.substring(0, b.length() - 4);
        }
        return a.equalsIgnoreCase(b);
    }

    private static boolean earlier(OSProcess a, OSProcess b) {
        long as = a.getStartTime() > 0 ? a.getStartTime() : Long.MAX_VALUE;
        long bs = b.getStartTime() > 0 ? b.getStartTime() : Long.MAX_VALUE;
        if (as != bs) {
            return as < bs;
        }
        return a.getProcessID() < b.getProcessID();
    }
}
