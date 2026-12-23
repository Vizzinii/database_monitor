package com.southgrid.demx.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * W2.4 Linux /proc 受管进程采集（只读）。
 *
 * <p>匹配规则（顺序即语义）：matchType=NAME 时 /proc/&lt;pid&gt;/comm 精确等于 matchValue；
 * COMMAND 时完整 cmdline（空格拼接）包含 matchValue；PID 时 pid 等于 matchValue。
 * argsFilter 非空时还要求 cmdline 包含该子串。多个匹配时选择 <b>启动最早</b>（starttime 最小）的进程，
 * 相同 starttime 取最小 PID——即同一服务的主进程，而不是 worker 子进程。</p>
 *
 * <p>exists=1/0 为真实状态；进程不存在时 exists=0(OK)、其余指标 NO_DATA(null 值)。
 * 首次采样 CPU 无基线 → NO_DATA；任何 /proc 结构错误/读取失败抛异常由调度器生成整族 ERROR，
 * 不把“采集失败”伪装成“进程不存在”。线程数/uptime 取自 /proc/&lt;pid&gt;/stat；内存占用率=RSS/主机 MemTotal。</p>
 */
public class ProcessCollector implements ProcessMetricsCollector {
    static final long CLK_TCK = 100L;
    /** R4.2：回退用的系统页大小（读 /proc/self/auxv 的 AT_PAGESZ；失败时 4096）。 */
    private static final long PAGE_SIZE = detectPageSize();

    private static long detectPageSize() {
        try {
            byte[] raw = Files.readAllBytes(Paths.get("/proc/self/auxv"));
            java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(raw).order(java.nio.ByteOrder.nativeOrder());
            while (b.remaining() >= 16) {
                long type = b.getLong();
                long value = b.getLong();
                if (type == 0) {
                    break;
                }
                if (type == 6 && value > 0) {
                    return value; // AT_PAGESZ
                }
            }
        } catch (Exception ignored) {
        }
        return 4096L;
    }

    private final Path procRoot;
    private final Map<Long, CpuBaseline> baselines = new ConcurrentHashMap<>();

    public ProcessCollector() {
        this(Paths.get("/proc"));
    }

    public ProcessCollector(Path procRoot) {
        this.procRoot = procRoot;
    }

    private static final class CpuBaseline {
        long cpuTicks;
        long nanos;
        long pid;
        long starttimeTicks;
    }

    static final class ProcInfo {
        long pid;
        String comm;
        String cmdline;
        long utimeTicks;
        long stimeTicks;
        int threads;
        long starttimeTicks;
        long rssPages;
        /** R4.2：/proc/<pid>/status 的 VmRSS（kB）；-1 表示 status 缺失/不可解析，回退 rssPages 估算。 */
        long rssKb = -1;
    }

    public List<AgentSample> collect(long processId, String matchType, String matchValue, String argsFilter, long hostId)
        throws Exception {
        String fam = Metrics.PROCESS_FAMILY;
        String type = matchType == null ? "NAME" : matchType.trim().toUpperCase(java.util.Locale.ROOT);
        ProcInfo match = findMatch(type, matchValue, argsFilter);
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
        long ticks = match.utimeTicks + match.stimeTicks;
        CpuBaseline prev = baselines.get(processId);
        // W2 审批整改 P1-6：基线与 pid+starttime 绑定 —— 进程重启或换了匹配进程后不得沿用旧基线
        // （否则累计 ticks 差会算出虚假 CPU 尖峰），重新当首次采样（NO_DATA）。
        if (prev == null || prev.pid != match.pid || prev.starttimeTicks != match.starttimeTicks) {
            out.add(AgentSample.noData(fam, "PROCESS", processId, "process.cpu.usage_percent", "%",
                prev == null ? "首次采样无 CPU 时间基线" : "进程已重启/匹配进程变化，等待新的 CPU 基线"));
        } else {
            long elapsed = nowNanos - prev.nanos;
            long deltaTicks = ticks - prev.cpuTicks;
            if (elapsed <= 100_000_000L) {
                out.add(AgentSample.noData(fam, "PROCESS", processId, "process.cpu.usage_percent", "%",
                    "采样区间过短，无法计算 CPU 使用率"));
            } else if (deltaTicks < 0) {
                out.add(AgentSample.noData(fam, "PROCESS", processId, "process.cpu.usage_percent", "%",
                    "进程 CPU 计数回退（可能 PID 被复用），等待下一周期"));
            } else {
                double pct = (deltaTicks / (double) CLK_TCK) / (elapsed / 1_000_000_000.0) * 100.0;
                out.add(AgentSample.ok(fam, "PROCESS", processId, "process.cpu.usage_percent", round2(pct), "%"));
            }
        }
        CpuBaseline nb = new CpuBaseline();
        nb.cpuTicks = ticks;
        nb.nanos = nowNanos;
        nb.pid = match.pid;
        nb.starttimeTicks = match.starttimeTicks;
        baselines.put(processId, nb);

        long memTotalKb = hostMemTotalKb();
        if (memTotalKb <= 0) {
            out.add(AgentSample.noData(fam, "PROCESS", processId, "process.memory.usage_percent", "%",
                "主机 MemTotal 不可用"));
        } else {
            // R4.2：优先用 /proc/<pid>/status 的 VmRSS（kB；内核换算，与页大小无关，修 ARM64 64KB 页少算 16 倍）。
            // 仅在 status 缺失/无 VmRSS 时回退到 stat 的 rss 页数 × 4096。
            double kb = match.rssKb >= 0 ? (double) match.rssKb : match.rssPages * (double) PAGE_SIZE / 1024.0;
            double pct = kb * 100.0 / memTotalKb;
            out.add(AgentSample.ok(fam, "PROCESS", processId, "process.memory.usage_percent",
                round2(Math.max(0.0, pct)), "%"));
        }
        out.add(AgentSample.ok(fam, "PROCESS", processId, "process.threads", match.threads, "count"));
        Double up = uptimeSeconds(match.starttimeTicks);
        if (up == null) {
            out.add(AgentSample.noData(fam, "PROCESS", processId, "process.uptime_seconds", "s",
                "无法读取 /proc/uptime 计算运行时长"));
        } else {
            out.add(AgentSample.ok(fam, "PROCESS", processId, "process.uptime_seconds", up, "s"));
        }
        return out;
    }

    public void retain(Set<Long> validIds) {
        baselines.keySet().retainAll(validIds);
    }

    private ProcInfo findMatch(String type, String matchValue, String argsFilter) throws IOException {
        if (matchValue == null || matchValue.isBlank()) {
            return null;
        }
        if ("PID".equals(type)) {
            long pid;
            try {
                pid = Long.parseLong(matchValue.trim());
            } catch (NumberFormatException e) {
                return null;
            }
            ProcInfo info = readProc(pid);
            if (info == null) {
                return null;
            }
            if (argsFilter != null && !argsFilter.isBlank()
                && (info.cmdline == null || !info.cmdline.contains(argsFilter))) {
                return null;
            }
            return info;
        }
        ProcInfo best = null;
        try (DirectoryStream<Path> ds = Files.newDirectoryStream(procRoot)) {
            for (Path p : ds) {
                String name = p.getFileName().toString();
                if (!isNumber(name)) {
                    continue;
                }
                long pid = Long.parseLong(name);
                ProcInfo info;
                try {
                    info = readProc(pid);
                } catch (IOException e) {
                    continue; // 单个进程在读的过程中退出/不可读；整体 /proc 不可读由 DirectoryStream 抛错
                }
                if (info == null) {
                    continue; // 进程可能刚退出
                }
                boolean hit;
                if ("NAME".equals(type)) {
                    hit = matchValue.equals(info.comm);
                } else if ("COMMAND".equals(type)) {
                    hit = info.cmdline != null && info.cmdline.contains(matchValue);
                } else {
                    throw new IllegalArgumentException("未知 matchType: " + type);
                }
                if (hit && argsFilter != null && !argsFilter.isBlank()) {
                    hit = info.cmdline != null && info.cmdline.contains(argsFilter);
                }
                if (!hit) {
                    continue;
                }
                if (best == null || info.starttimeTicks < best.starttimeTicks
                    || (info.starttimeTicks == best.starttimeTicks && info.pid < best.pid)) {
                    best = info;
                }
            }
        }
        return best;
    }

    private static boolean isNumber(String s) {
        if (s.isEmpty()) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    ProcInfo readProc(long pid) throws IOException {
        Path dir = procRoot.resolve(Long.toString(pid));
        String stat;
        try {
            stat = Files.readString(dir.resolve("stat"), StandardCharsets.UTF_8);
        } catch (java.nio.file.NoSuchFileException e) {
            return null; // 进程不存在（或刚退出）
        }
        // 其他 IOException（权限不足、I/O 错误）必须向上抛 → 调度器记为整族 ERROR，
        // 不能当作“进程不存在 exists=0 (OK)”。
        try {
            int lp = stat.lastIndexOf(')');
            int lpar = stat.indexOf('(');
            if (lp < 0 || lpar < 0 || lp < lpar) {
                return null;
            }
            ProcInfo info = new ProcInfo();
            info.pid = pid;
            info.comm = stat.substring(lpar + 1, lp);
            String[] rest = stat.substring(lp + 1).trim().split("\\s+");
            // rest[0]=state(3), utime=14 -> rest[11], stime=15 -> rest[12], threads=20 -> rest[17],
            // starttime=22 -> rest[19], rss=24 -> rest[21]
            if (rest.length < 22) {
                return null;
            }
            info.utimeTicks = Long.parseLong(rest[11]);
            info.stimeTicks = Long.parseLong(rest[12]);
            info.threads = Integer.parseInt(rest[17]);
            info.starttimeTicks = Long.parseLong(rest[19]);
            info.rssPages = Long.parseLong(rest[21]);
            info.rssKb = readVmRssKb(dir);
            try {
                byte[] raw = Files.readAllBytes(dir.resolve("cmdline"));
                String cmd = new String(raw, StandardCharsets.UTF_8).replace('\0', ' ').trim();
                info.cmdline = cmd;
            } catch (IOException e) {
                info.cmdline = "";
            }
            return info;
        } catch (RuntimeException e) {
            return null; // 解析异常视为不可读进程（瞬态），不当作不存在
        }
    }

    /** 读 /proc/<pid>/status 的 VmRSS:（kB）；缺失/格式异常返回 -1（调用方回退页大小估算）。 */
    private static long readVmRssKb(Path dir) {
        try {
            for (String line : Files.readAllLines(dir.resolve("status"), StandardCharsets.UTF_8)) {
                if (line.startsWith("VmRSS:")) {
                    String[] p = line.trim().split("\\s+");
                    if (p.length >= 2) {
                        return Long.parseLong(p[1]);
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            return -1;
        }
        return -1;
    }

    private long hostMemTotalKb() {
        try {
            for (String line : Files.readAllLines(procRoot.resolve("meminfo"), StandardCharsets.UTF_8)) {
                if (line.startsWith("MemTotal:")) {
                    String[] p = line.trim().split("\\s+");
                    if (p.length >= 2) {
                        return Long.parseLong(p[1]);
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            return 0;
        }
        return 0;
    }

    private Double uptimeSeconds(long starttimeTicks) {
        try {
            String up = Files.readString(procRoot.resolve("uptime"), StandardCharsets.UTF_8).trim();
            String[] p = up.split("\\s+");
            double upSec = Double.parseDouble(p[0]);
            double startedAt = starttimeTicks / (double) CLK_TCK;
            return Math.max(0.0, Math.round((upSec - startedAt) * 100.0) / 100.0);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
