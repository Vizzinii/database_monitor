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

/** 主机静态信息：注册时上报。 */
public final class HostFacts {
    private HostFacts() {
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
        return env == null || env.isBlank() ? "unknown" : env;
    }

    public static String osName() {
        String n = System.getProperty("os.name", "Linux");
        int space = n.indexOf(' ');
        return space > 0 ? n.substring(0, space) : n;
    }

    public static String osVersion() {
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

    public static long diskTotalMb() {
        try {
            var store = Files.getFileStore(Path.of("/"));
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
