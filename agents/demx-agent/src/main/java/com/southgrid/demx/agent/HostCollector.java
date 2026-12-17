package com.southgrid.demx.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 主机指标采集（Linux /proc + FileStore）。
 * 采样区间：两次快照间隔 windowMs（默认 1000ms），CPU/网络/磁盘吞吐都按区间差分计算，单位见指标字典。
 */
public class HostCollector {
    private static final Pattern WHOLE_DISK =
        Pattern.compile("^(sd[a-z]+|vd[a-z]+|xvd[a-z]+|hd[a-z]+|nvme\\d+n\\d+|mmcblk\\d+)$");

    private final Path procRoot;
    private final Path rootFs;
    private final long windowMs;

    public HostCollector(Path procRoot, Path rootFs, long windowMs) {
        this.procRoot = procRoot;
        this.rootFs = rootFs;
        this.windowMs = windowMs;
    }

    public static List<String> metricNames() {
        return Metrics.HOST_METRICS;
    }

    private static final class Snapshot {
        long nanos;
        long cpuTotal;
        long cpuIdle;
        long netRxBytes;
        long netTxBytes;
        long diskReadSectors;
        long diskWriteSectors;
        long memTotalKb;
        long memAvailableKb;
        long swapTotalKb;
        long swapFreeKb;
        double load1;
        double load5;
        double load15;
        double uptimeSec;
    }

    public List<AgentSample> collect(long hostId) throws Exception {
        Snapshot a = readSnapshot();
        if (windowMs > 0) {
            Thread.sleep(windowMs);
        }
        Snapshot b = readSnapshot();
        double elapsedSec = (b.nanos - a.nanos) / 1_000_000_000.0;
        List<AgentSample> out = new ArrayList<>();
        String fam = Metrics.HOST_FAMILY;

        // 1. CPU 使用率（%）
        long dTotal = b.cpuTotal - a.cpuTotal;
        long dIdle = b.cpuIdle - a.cpuIdle;
        if (dTotal <= 0) {
            out.add(AgentSample.noData(fam, "HOST", hostId, "host.cpu.usage_percent", "%", "CPU 计数器无变化，无法计算使用率"));
        } else {
            double pct = clampPercent((1.0 - (double) dIdle / dTotal) * 100.0);
            out.add(AgentSample.ok(fam, "HOST", hostId, "host.cpu.usage_percent", round2(pct), "%"));
        }

        // 2. 内存使用率（%）
        if (b.memTotalKb <= 0) {
            out.add(AgentSample.noData(fam, "HOST", hostId, "host.memory.usage_percent", "%", "MemTotal 不可用"));
        } else {
            double pct = clampPercent((double) (b.memTotalKb - b.memAvailableKb) * 100.0 / b.memTotalKb);
            out.add(AgentSample.ok(fam, "HOST", hostId, "host.memory.usage_percent", round2(pct), "%"));
        }

        // 3. 交换区使用率（%）
        if (b.swapTotalKb <= 0) {
            out.add(AgentSample.noData(fam, "HOST", hostId, "host.swap.usage_percent", "%", "未配置交换区或 SwapTotal=0"));
        } else {
            double pct = clampPercent((double) (b.swapTotalKb - b.swapFreeKb) * 100.0 / b.swapTotalKb);
            out.add(AgentSample.ok(fam, "HOST", hostId, "host.swap.usage_percent", round2(pct), "%"));
        }

        // 4. 文件系统使用率（%）：rootFs 所在文件系统
        try {
            var store = Files.getFileStore(rootFs);
            long total = store.getTotalSpace();
            long usable = store.getUsableSpace();
            if (total <= 0) {
                out.add(AgentSample.noData(fam, "HOST", hostId, "host.disk.usage_percent", "%", "文件系统总容量为 0"));
            } else {
                double pct = clampPercent((double) (total - usable) * 100.0 / total);
                out.add(AgentSample.ok(fam, "HOST", hostId, "host.disk.usage_percent", round2(pct), "%"));
            }
        } catch (IOException e) {
            out.add(AgentSample.error(fam, "HOST", hostId, "host.disk.usage_percent", "%", "读取文件系统失败: " + e.getMessage()));
        }

        // 5. load（1m/5m/15m）
        out.add(AgentSample.ok(fam, "HOST", hostId, "host.load.1m", round2(b.load1), "count"));
        out.add(AgentSample.ok(fam, "HOST", hostId, "host.load.5m", round2(b.load5), "count"));
        out.add(AgentSample.ok(fam, "HOST", hostId, "host.load.15m", round2(b.load15), "count"));

        // 6. 网络吞吐（kbit/s）与磁盘读写（KB/s）——按采样区间差分，首次即有效
        if (elapsedSec <= 0.05) {
            String reason = "采样区间过短，无法计算速率";
            for (String m : List.of("host.net.rx_kbps", "host.net.tx_kbps", "host.disk.read_kbps", "host.disk.write_kbps")) {
                out.add(AgentSample.noData(fam, "HOST", hostId, m, m.startsWith("host.net") ? "kbit/s" : "KB/s", reason));
            }
        } else {
            long dNetRx = Math.max(0L, b.netRxBytes - a.netRxBytes);
            long dNetTx = Math.max(0L, b.netTxBytes - a.netTxBytes);
            long dRead = Math.max(0L, b.diskReadSectors - a.diskReadSectors);
            long dWrite = Math.max(0L, b.diskWriteSectors - a.diskWriteSectors);
            out.add(AgentSample.ok(fam, "HOST", hostId, "host.net.rx_kbps", round2(dNetRx * 8.0 / 1000.0 / elapsedSec), "kbit/s"));
            out.add(AgentSample.ok(fam, "HOST", hostId, "host.net.tx_kbps", round2(dNetTx * 8.0 / 1000.0 / elapsedSec), "kbit/s"));
            out.add(AgentSample.ok(fam, "HOST", hostId, "host.disk.read_kbps", round2(dRead * 512.0 / 1024.0 / elapsedSec), "KB/s"));
            out.add(AgentSample.ok(fam, "HOST", hostId, "host.disk.write_kbps", round2(dWrite * 512.0 / 1024.0 / elapsedSec), "KB/s"));
        }

        // 7. 运行时长
        out.add(AgentSample.ok(fam, "HOST", hostId, "host.uptime_seconds", round2(Math.max(0.0, b.uptimeSec)), "s"));
        return out;
    }

    private Snapshot readSnapshot() throws IOException {
        Snapshot s = new Snapshot();
        s.nanos = System.nanoTime();

        // /proc/stat
        String stat = read("stat");
        String[] lines = stat.split("\\R");
        boolean gotCpu = false;
        for (String line : lines) {
            if (line.startsWith("cpu ")) {
                String[] f = line.trim().split("\\s+");
                int n = Math.min(f.length - 1, 8);
                long total = 0;
                long idle = 0;
                for (int i = 0; i < n; i++) {
                    long v = Long.parseLong(f[i + 1]);
                    total += v;
                    if (i == 3 || i == 4) {
                        idle += v;
                    }
                }
                s.cpuTotal = total;
                s.cpuIdle = idle;
                gotCpu = true;
                break;
            }
        }
        if (!gotCpu) {
            throw new IOException("/proc/stat 缺少 cpu 行");
        }

        // /proc/meminfo
        Map<String, Long> mem = new LinkedHashMap<>();
        for (String line : read("meminfo").split("\\R")) {
            int idx = line.indexOf(':');
            if (idx <= 0) {
                continue;
            }
            String key = line.substring(0, idx).trim();
            String[] parts = line.substring(idx + 1).trim().split("\\s+");
            if (parts.length > 0) {
                try {
                    mem.put(key, Long.parseLong(parts[0]));
                } catch (NumberFormatException ignored) {
                    // 非数值行忽略
                }
            }
        }
        s.memTotalKb = mem.getOrDefault("MemTotal", 0L);
        if (mem.containsKey("MemAvailable")) {
            s.memAvailableKb = mem.get("MemAvailable");
        } else {
            s.memAvailableKb = mem.getOrDefault("MemFree", 0L) + mem.getOrDefault("Buffers", 0L)
                + mem.getOrDefault("Cached", 0L);
        }
        s.swapTotalKb = mem.getOrDefault("SwapTotal", 0L);
        s.swapFreeKb = mem.getOrDefault("SwapFree", 0L);

        // /proc/loadavg
        String[] load = read("loadavg").trim().split("\\s+");
        if (load.length < 3) {
            throw new IOException("/proc/loadavg 格式异常");
        }
        s.load1 = Double.parseDouble(load[0]);
        s.load5 = Double.parseDouble(load[1]);
        s.load15 = Double.parseDouble(load[2]);

        // /proc/uptime
        String[] uptime = read("uptime").trim().split("\\s+");
        s.uptimeSec = Double.parseDouble(uptime[0]);

        // /proc/net/dev
        for (String line : read(Paths.get("net", "dev").toString()).split("\\R")) {
            int colon = line.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            String iface = line.substring(0, colon).trim();
            if ("lo".equals(iface)) {
                continue;
            }
            String[] f = line.substring(colon + 1).trim().split("\\s+");
            if (f.length >= 9) {
                try {
                    s.netRxBytes += Long.parseLong(f[0]);
                    s.netTxBytes += Long.parseLong(f[8]);
                } catch (NumberFormatException ignored) {
                    // 跳过异常行
                }
            }
        }

        // /proc/diskstats（整盘合计，排除分区/loop/内存盘）
        for (String line : read("diskstats").split("\\R")) {
            String[] f = line.trim().split("\\s+");
            if (f.length < 10) {
                continue;
            }
            String name = f[2];
            if (!WHOLE_DISK.matcher(name).matches()) {
                continue;
            }
            try {
                s.diskReadSectors += Long.parseLong(f[5]);
                s.diskWriteSectors += Long.parseLong(f[9]);
            } catch (NumberFormatException ignored) {
                // 跳过异常行
            }
        }
        return s;
    }

    private String read(String relative) throws IOException {
        return Files.readString(procRoot.resolve(relative));
    }

    static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    static double clampPercent(double v) {
        if (v < 0) {
            return 0;
        }
        return Math.min(v, 100.0);
    }
}
