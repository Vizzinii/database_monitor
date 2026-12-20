package com.southgrid.demx.agent;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import oshi.SystemInfo;
import oshi.hardware.CentralProcessor;
import oshi.hardware.GlobalMemory;
import oshi.hardware.HWDiskStore;
import oshi.hardware.HardwareAbstractionLayer;
import oshi.hardware.NetworkIF;
import oshi.hardware.VirtualMemory;
import oshi.software.os.OperatingSystem;

/**
 * W4.4 Windows 主机指标采集（OSHI core 6.9.3，MIT 许可；依赖 SBOM 见 docs/adr/ADR-008-windows-os-adapter.md）。
 *
 * <p>与 Linux {@link HostCollector} 使用完全相同的指标名/单位/状态语义：</p>
 * <ul>
 *   <li>CPU：OSHI {@code getSystemCpuLoadTicks()} 两次快照差（windowMs 采样窗）→ {@code getSystemCpuLoadBetweenTicks}。</li>
 *   <li>内存：{@code GlobalMemory.getTotal()/getAvailable()}；swap：{@code VirtualMemory.getSwapTotal()/getSwapUsed()}（Windows 页面文件）。</li>
 *   <li>磁盘使用率：Agent 指定卷（Windows 为系统盘，见 {@link HostFacts#diskRoot()}）的 FileStore。</li>
 *   <li>网络/磁盘吞吐：OSHI NetworkIF bytesRecv/bytesSent 与 HWDiskStore readBytes/writeBytes 的采样窗差分。</li>
 *   <li>uptime：{@code OperatingSystem.getSystemUptime()}。</li>
 *   <li>load average：Windows 无 POSIX load → 三条 load 指标均 NO_DATA（value=null，不写 0）。</li>
 *   <li>磁盘读写等待（ms/op）：Windows/OSHI 无 /proc/diskstats 等价口径 → 两条 NO_DATA（不写 0）。</li>
 * </ul>
 * 第一采样窗内 CPU 使用率由两次 ticks 差直接得到；OSHI 不可用/计数器异常时抛异常，由调度器生成整族 ERROR。
 */
public final class WindowsHostCollector implements HostMetricsCollector {
    static {
        // 与 WindowsProcessCollector 一致：OSHI 批量 WMI 命令行查询须在 WindowsOSProcess 类加载前设置。
        if (System.getProperty("oshi.os.windows.commandline.batch") == null) {
            System.setProperty("oshi.os.windows.commandline.batch", "true");
        }
    }

    private final long windowMs;
    private volatile SystemInfo systemInfo;

    public WindowsHostCollector(long windowMs) {
        this.windowMs = Math.max(0L, windowMs);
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
    public List<AgentSample> collect(long hostId) throws Exception {
        String fam = Metrics.HOST_FAMILY;
        SystemInfo si = info();
        HardwareAbstractionLayer hal = si.getHardware();
        OperatingSystem os = si.getOperatingSystem();
        CentralProcessor cpu = hal.getProcessor();
        GlobalMemory memory = hal.getMemory();

        // 采样窗起点：CPU ticks、网卡字节计数、整盘读写字节计数。
        long[] ticksBefore = cpu.getSystemCpuLoadTicks();
        List<NetworkIF> nics = hal.getNetworkIFs(false);
        long netRxBefore = 0L;
        long netTxBefore = 0L;
        for (NetworkIF nic : nics) {
            try {
                nic.updateAttributes();
                netRxBefore += nic.getBytesRecv();
                netTxBefore += nic.getBytesSent();
            } catch (RuntimeException ignored) {
                // 单个虚拟/已移除网卡失败不影响其它网卡
            }
        }
        List<HWDiskStore> disks = hal.getDiskStores();
        long diskReadBefore = 0L;
        long diskWriteBefore = 0L;
        for (HWDiskStore disk : disks) {
            try {
                diskReadBefore += disk.getReadBytes();
                diskWriteBefore += disk.getWriteBytes();
            } catch (RuntimeException ignored) {
                // 不计入该盘
            }
        }
        long t0 = System.nanoTime();
        if (windowMs > 0) {
            Thread.sleep(windowMs);
        }
        double elapsedSec = (System.nanoTime() - t0) / 1_000_000_000.0;
        long[] ticksAfter = cpu.getSystemCpuLoadTicks();
        double cpuLoad = -1.0;
        try {
            cpuLoad = cpu.getSystemCpuLoadBetweenTicks(ticksBefore, ticksAfter);
        } catch (RuntimeException ignored) {
            // 下方按 NO_DATA 处理
        }
        long netRxAfter = 0L;
        long netTxAfter = 0L;
        for (NetworkIF nic : nics) {
            try {
                nic.updateAttributes();
                netRxAfter += nic.getBytesRecv();
                netTxAfter += nic.getBytesSent();
            } catch (RuntimeException ignored) {
                // 同上
            }
        }
        long diskReadAfter = 0L;
        long diskWriteAfter = 0L;
        for (HWDiskStore disk : disks) {
            try {
                disk.updateAttributes();
                diskReadAfter += disk.getReadBytes();
                diskWriteAfter += disk.getWriteBytes();
            } catch (RuntimeException ignored) {
                // 同上
            }
        }

        List<AgentSample> out = new ArrayList<>(Metrics.HOST_METRICS.size());

        // 1. CPU 使用率（%）
        if (Double.isNaN(cpuLoad) || cpuLoad < 0.0) {
            out.add(AgentSample.noData(fam, "HOST", hostId, "host.cpu.usage_percent", "%",
                "OSHI CPU ticks 不可用或采样窗内无变化，无法计算使用率"));
        } else {
            out.add(AgentSample.ok(fam, "HOST", hostId, "host.cpu.usage_percent",
                HostCollector.round2(HostCollector.clampPercent(cpuLoad * 100.0)), "%"));
        }

        // 2. 内存使用率（%）
        long memTotal = memory.getTotal();
        long memAvail = Math.max(0L, memory.getAvailable());
        if (memTotal <= 0) {
            out.add(AgentSample.noData(fam, "HOST", hostId, "host.memory.usage_percent", "%",
                "OSHI GlobalMemory.getTotal() 不可用"));
        } else {
            double pct = HostCollector.clampPercent(
                (double) (memTotal - Math.min(memAvail, memTotal)) * 100.0 / memTotal);
            out.add(AgentSample.ok(fam, "HOST", hostId, "host.memory.usage_percent", HostCollector.round2(pct), "%"));
        }

        // 3. 交换区/页面文件使用率（%）
        VirtualMemory vm = memory.getVirtualMemory();
        long swapTotal = vm == null ? 0L : vm.getSwapTotal();
        long swapUsed = vm == null ? 0L : vm.getSwapUsed();
        if (swapTotal <= 0) {
            out.add(AgentSample.noData(fam, "HOST", hostId, "host.swap.usage_percent", "%",
                "未配置页面文件或 SwapTotal=0"));
        } else {
            double pct = HostCollector.clampPercent(Math.max(0L, swapUsed) * 100.0 / swapTotal);
            out.add(AgentSample.ok(fam, "HOST", hostId, "host.swap.usage_percent", HostCollector.round2(pct), "%"));
        }

        // 4. 文件系统使用率（%）：Windows 为系统盘根（与 HostFacts.diskTotalMb 同口径）
        try {
            FileStore store = Files.getFileStore(HostFacts.diskRoot());
            long total = store.getTotalSpace();
            long usable = store.getUsableSpace();
            if (total <= 0) {
                out.add(AgentSample.noData(fam, "HOST", hostId, "host.disk.usage_percent", "%", "文件系统总容量为 0"));
            } else {
                double pct = HostCollector.clampPercent((double) (total - usable) * 100.0 / total);
                out.add(AgentSample.ok(fam, "HOST", hostId, "host.disk.usage_percent", HostCollector.round2(pct), "%"));
            }
        } catch (IOException | RuntimeException e) {
            out.add(AgentSample.error(fam, "HOST", hostId, "host.disk.usage_percent", "%",
                "读取文件系统失败: " + e.getMessage()));
        }

        // 5. load average：Windows 无 POSIX load；不写 0。
        String loadReason = "Windows 无 POSIX load average（不可得，不写 0）";
        out.add(AgentSample.noData(fam, "HOST", hostId, "host.load.1m", "count", loadReason));
        out.add(AgentSample.noData(fam, "HOST", hostId, "host.load.5m", "count", loadReason));
        out.add(AgentSample.noData(fam, "HOST", hostId, "host.load.15m", "count", loadReason));

        // 6. 网络吞吐（kbit/s）与磁盘读写（KB/s）：采样窗差分
        if (elapsedSec <= 0.05) {
            String reason = "采样区间过短，无法计算速率";
            out.add(AgentSample.noData(fam, "HOST", hostId, "host.net.rx_kbps", "kbit/s", reason));
            out.add(AgentSample.noData(fam, "HOST", hostId, "host.net.tx_kbps", "kbit/s", reason));
            out.add(AgentSample.noData(fam, "HOST", hostId, "host.disk.read_kbps", "KB/s", reason));
            out.add(AgentSample.noData(fam, "HOST", hostId, "host.disk.write_kbps", "KB/s", reason));
        } else {
            long dNetRx = Math.max(0L, netRxAfter - netRxBefore);
            long dNetTx = Math.max(0L, netTxAfter - netTxBefore);
            long dRead = Math.max(0L, diskReadAfter - diskReadBefore);
            long dWrite = Math.max(0L, diskWriteAfter - diskWriteBefore);
            out.add(AgentSample.ok(fam, "HOST", hostId, "host.net.rx_kbps",
                HostCollector.round2(dNetRx * 8.0 / 1000.0 / elapsedSec), "kbit/s"));
            out.add(AgentSample.ok(fam, "HOST", hostId, "host.net.tx_kbps",
                HostCollector.round2(dNetTx * 8.0 / 1000.0 / elapsedSec), "kbit/s"));
            out.add(AgentSample.ok(fam, "HOST", hostId, "host.disk.read_kbps",
                HostCollector.round2(dRead / 1024.0 / elapsedSec), "KB/s"));
            out.add(AgentSample.ok(fam, "HOST", hostId, "host.disk.write_kbps",
                HostCollector.round2(dWrite / 1024.0 / elapsedSec), "KB/s"));
        }

        // 7. 运行时长（s）
        out.add(AgentSample.ok(fam, "HOST", hostId, "host.uptime_seconds",
            HostCollector.round2(Math.max(0.0, os.getSystemUptime())), "s"));

        // 8. 磁盘读写平均等待（ms/op）：Windows 无 /proc/diskstats ms_read/ms_write 等价计数 → NO_DATA，不写 0。
        String waitReason = "Windows 无 /proc/diskstats 等价磁盘读写等待计数器（不可得，不写 0）";
        out.add(AgentSample.noData(fam, "HOST", hostId, "host.disk.read_wait_ms_per_op", "ms/op", waitReason));
        out.add(AgentSample.noData(fam, "HOST", hostId, "host.disk.write_wait_ms_per_op", "ms/op", waitReason));
        return out;
    }
}
