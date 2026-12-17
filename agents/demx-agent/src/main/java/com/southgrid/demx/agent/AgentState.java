package com.southgrid.demx.agent;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Properties;

/** 本机持久化状态（data/state.properties，权限 600）：agentId、hostId、installTime。重启不重复注册。 */
public final class AgentState {
    public String agentId;
    public Long hostId;
    public String installTime;

    public static AgentState load(Path file) {
        AgentState s = new AgentState();
        if (!Files.isRegularFile(file)) {
            return s;
        }
        try (InputStream in = Files.newInputStream(file)) {
            Properties p = new Properties();
            p.load(in);
            String id = p.getProperty("agent.id", "").trim();
            s.agentId = id.isEmpty() ? null : id;
            String host = p.getProperty("agent.hostId", "").trim();
            try {
                s.hostId = host.isEmpty() ? null : Long.parseLong(host);
            } catch (NumberFormatException ignored) {
                s.hostId = null;
            }
            s.installTime = p.getProperty("agent.installTime", null);
        } catch (IOException e) {
            Log.warn("读取状态文件失败，按未注册处理: " + e.getMessage());
        }
        return s;
    }

    public void save(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Properties p = new Properties();
        if (agentId != null) {
            p.setProperty("agent.id", agentId);
        }
        if (hostId != null) {
            p.setProperty("agent.hostId", String.valueOf(hostId));
        }
        if (installTime != null) {
            p.setProperty("agent.installTime", installTime);
        }
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try (OutputStream out = Files.newOutputStream(tmp)) {
            p.store(out, "DEMX agent local state (do not copy to other hosts)");
        }
        try {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
        try {
            Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        } catch (Exception ignored) {
            // 非 POSIX 文件系统（单元测试环境）忽略
        }
    }
}
