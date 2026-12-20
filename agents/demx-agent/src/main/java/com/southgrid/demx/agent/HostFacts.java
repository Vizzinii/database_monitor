package com.southgrid.demx.agent;

import java.io.File;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import oshi.SystemInfo;
import oshi.software.os.OperatingSystem;

/** 主机静态信息：注册时上报。W4.4：Linux 读 /proc、/etc/os-release；Windows 用 OSHI（不访问 /proc）。 */
public final class HostFacts {
    private HostFacts() {
    }

    /** 仅在 Windows 分支首次访问时初始化 OSHI（Linux 运行期不触发 JNA 加载）。 */
    private static final class WindowsInfo {
        static final SystemInfo SYSTEM_INFO = new SystemInfo();
        static final long MEM_TOTAL_MB = SYSTEM_INFO.getHardware().getMemory().getTotal() / (1024L * 1024L);
        static final String OS_VERSION = buildOsVersion();

        private static String buildOsVersion() {
            try {
                OperatingSystem.OSVersionInfo vi = SYSTEM_INFO.getOperatingSystem().getVersionInfo();
                String version = vi == null ? "" : nullToEmpty(vi.getVersion());
                String codeName = vi == null ? "" : nullToEmpty(vi.getCodeName());
                String build = vi == null ? "" : nullToEmpty(vi.getBuildNumber());
                StringBuilder sb = new StringBuilder("Windows");
                if (!version.isBlank()) {
                    sb.append(' ').append(version);
                }
                if (!codeName.isBlank()) {
                    sb.append(' ').append(codeName);
                }
                if (!build.isBlank()) {
                    sb.append(" (build ").append(build).append(')');
                }
                if (sb.length() > "Windows".length()) {
                    return sb.toString();
                }
            } catch (Throwable ignored) {
                // fall through to system properties
            }
            String name = System.getProperty("os.name", "Windows");
            String ver = System.getProperty("os.version", "");
            return (name + " " + ver).trim();
        }

        private static String nullToEmpty(String s) {
            return s == null ? "" : s;
        }
    }

    public static String hostname() {
        try {
            String name = InetAddress.getLocalHost().getHostName();
            if (name != null && !name.isBlank()) {
                return name;
            }
        } catch (Exception ignored) {
            // fall through
        }
        String env = System.getenv("HOSTNAME");
        if (env == null || env.isBlank()) {
            // Windows 的主机名环境变量是 COMPUTERNAME（HOSTNAME 通常不存在）
            env = System.getenv("COMPUTERNAME");
        }
        return env == null || env.isBlank() ? "unknown" : env;
    }

    public static String osName() {
        String n = System.getProperty("os.name", "Linux");
        int space = n.indexOf(' ');
        return space > 0 ? n.substring(0, space) : n;
    }

    public static String osVersion() {
        if (isWindows()) {
            try {
                String v = WindowsInfo.OS_VERSION;
                if (v != null && !v.isBlank()) {
                    return v;
                }
            } catch (Throwable ignored) {
                // fall through
            }
            return System.getProperty("os.version", "");
        }
        try {
            Path f = Path.of("/etc/os-release");
            if (Files.isRegularFile(f)) {
                for (String line : Files.readAllLines(f)) {
                    if (line.startsWith("PRETTY_NAME=")) {
                        String v = line.substring("PRETTY_NAME=".length()).trim();
                        if (v.startsWith("\"") && v.endsWith("\"") && v.length() > 1) {
                            v = v.substring(1, v.length() - 1);
                        }
                        if (!v.isBlank()) {
                            return v;
                        }
                    }
                }
            }
        } catch (Exception ignored) {
            // fall through
        }
        return System.getProperty("os.version", "");
    }

    public static String arch() {
        return System.getProperty("os.arch", "amd64");
    }

    public static int cpuCores() {
        return Runtime.getRuntime().availableProcessors();
    }

    public static long memTotalMb() {
        if (isWindows()) {
            try {
                long mb = WindowsInfo.MEM_TOTAL_MB;
                if (mb > 0) {
                    return mb;
                }
            } catch (Throwable ignored) {
                // fall through to JDK MXBean
            }
            try {
                java.lang.management.OperatingSystemMXBean bean =
                    java.lang.management.ManagementFactory.getOperatingSystemMXBean();
                if (bean instanceof com.sun.management.OperatingSystemMXBean sun) {
                    long v = sun.getTotalMemorySize();
                    if (v > 0) {
                        return v / 1024L / 1024L;
                    }
                }
            } catch (Throwable ignored) {
                // fall through
            }
            return 0L;
        }
        try {
            for (String line : Files.readAllLines(Path.of("/proc/meminfo"))) {
                if (line.startsWith("MemTotal:")) {
                    String[] f = line.trim().split("\\s+");
                    return Long.parseLong(f[1]) / 1024L;
                }
            }
        } catch (Exception ignored) {
            // fall through
        }
        return 0L;
    }

    /**
     * 磁盘容量/使用率口径对应的根：Linux 为 /；Windows 为系统盘根（SystemDrive，默认 C:\\）。
     * WindowsHostCollector 与 diskTotalMb 共用，保证注册信息与 host.disk.usage_percent 口径一致。
     */
    public static Path diskRoot() {
        if (isWindows()) {
            String drive = System.getenv("SystemDrive");
            if (drive != null && !drive.isBlank()) {
                try {
                    Path p = Path.of(drive.endsWith("\\") ? drive : drive + "\\");
                    if (Files.exists(p)) {
                        return p;
                    }
                } catch (RuntimeException ignored) {
                    // fall through
                }
            }
            try {
                Path root = Path.of(System.getProperty("user.dir", ".")).toAbsolutePath().getRoot();
                if (root != null) {
                    return root;
                }
            } catch (RuntimeException ignored) {
                // fall through
            }
        }
        return Path.of("/");
    }

    public static long diskTotalMb() {
        try {
            var store = Files.getFileStore(diskRoot());
            return store.getTotalSpace() / 1024L / 1024L;
        } catch (Exception e) {
            return 0L;
        }
    }

    /** 本机 IPv4 列表：排除回环/虚拟网桥接口，内网地址优先；最多 8 个。 */
    public static List<String> ipList() {
        List<String> siteLocal = new ArrayList<>();
        List<String> others = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        boolean windows = isWindows();
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) {
                    continue;
                }
                String lower = ni.getName().toLowerCase(Locale.ROOT);
                if (lower.startsWith("docker") || lower.startsWith("br-") || lower.startsWith("veth")
                    || lower.startsWith("virbr") || lower.startsWith("cni") || lower.startsWith("flannel")
                    || lower.startsWith("tun") || lower.startsWith("tap")) {
                    continue;
                }
                if (windows) {
                    // Windows 上 JDK 接口名是 eth0/wlan0 这类短名，虚拟网卡需看 displayName。
                    String disp = ni.getDisplayName() == null ? "" : ni.getDisplayName().toLowerCase(Locale.ROOT);
                    if (lower.startsWith("vethernet") || disp.contains("vethernet") || disp.contains("hyper-v")
                        || disp.contains("vmware") || disp.contains("virtual") || disp.contains("tap-windows")
                        || disp.contains("wan miniport") || disp.contains("teredo") || disp.contains("isatap")
                        || disp.contains("wi-fi direct") || disp.contains("loopback")) {
                        continue;
                    }
                }
                for (InetAddress addr : Collections.list(ni.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        String ip = addr.getHostAddress();
                        if (seen.add(ip)) {
                            if (addr.isSiteLocalAddress()) {
                                siteLocal.add(ip);
                            } else {
                                others.add(ip);
                            }
                        }
                    }
                }
            }
            if (siteLocal.isEmpty() && others.isEmpty()) {
                String fallback = InetAddress.getLocalHost().getHostAddress();
                if (fallback != null && !fallback.contains(":")) {
                    siteLocal.add(fallback);
                }
            }
        } catch (Exception ignored) {
            // fall through
        }
        List<String> out = new ArrayList<>();
        out.addAll(siteLocal);
        out.addAll(others);
        return out.size() > 8 ? out.subList(0, 8) : out;
    }

    public static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    public static String pathSeparator() {
        return File.pathSeparator;
    }
}
