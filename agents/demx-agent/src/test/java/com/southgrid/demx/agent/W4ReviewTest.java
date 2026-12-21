package com.southgrid.demx.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** W4 复审 P1-6 纯逻辑回归：Windows 能力宣告过滤 Linux-only 能力；tar 条目类型白名单。 */
class W4ReviewTest {
    @Test
    void windowsCapabilitiesExcludeLinuxOnlyCommandAndUpgradeCaps() {
        List<String> win = AgentProtocol.capabilitiesFor(true);
        assertFalse(win.contains("script.v1"));
        assertFalse(win.contains("exec.v2"));
        assertFalse(win.contains("proc.v1"));
        assertFalse(win.contains("upgrade.v1"));
        assertTrue(win.contains("commands.v1"));
        assertTrue(win.contains("agent.ping"));
        assertTrue(win.contains("host"));
        assertTrue(win.contains("db"));
        List<String> linux = AgentProtocol.capabilitiesFor(false);
        assertTrue(linux.contains("script.v1"));
        assertTrue(linux.contains("exec.v2"));
        assertTrue(linux.contains("proc.v1"));
        // 共享常量自身保持不变（Linux 仍宣告）
        assertTrue(AgentProtocol.CAPABILITIES.contains("script.v1"));
        assertTrue(AgentProtocol.CAPABILITIES.contains("proc.v1"));
    }

    @Test
    void registrationCapabilitiesAreConsistentForBothOsAndIncludeW4Caps() {
        List<String> linux = AgentProtocol.registrationCapabilities(false);
        assertTrue(linux.containsAll(List.of("script.v1", "exec.v2", "proc.v1", "upgrade.v1", "process.v1", "deep.v1")));
        assertTrue(linux.contains("os.linux"));
        assertFalse(linux.contains("os.windows"));
        List<String> win = AgentProtocol.registrationCapabilities(true);
        assertFalse(win.contains("script.v1"));
        assertFalse(win.contains("exec.v2"));
        assertFalse(win.contains("proc.v1"));
        assertFalse(win.contains("upgrade.v1"));
        assertTrue(win.containsAll(List.of("process.v1", "deep.v1", "commands.v1", "agent.ping", "os.windows")));
        assertFalse(win.contains("os.linux"));
        // capabilitiesFor 仅基础能力（不含 registrationCapabilities 追加的 W4 能力）
        assertFalse(AgentProtocol.capabilitiesFor(false).contains("upgrade.v1"));
        assertTrue(linux.containsAll(AgentProtocol.capabilitiesFor(false)));
        // 注册/claim 同一来源：两次调用结果相同且独立可修改（返回新列表）
        List<String> again = AgentProtocol.registrationCapabilities(true);
        assertEquals(win, again);
        again.add("mutated");
        assertFalse(AgentProtocol.registrationCapabilities(true).contains("mutated"));
    }

    @Test
    void tarEntryTypesAllowOnlyRegularFilesAndDirectories() {
        assertTrue(AgentUpgradeManager.tarEntryTypeAllowed("-rw-r--r-- demxdev/demxdev 3 2026-12-20 19:25 ./a"));
        assertTrue(AgentUpgradeManager.tarEntryTypeAllowed("drwxrwxr-x demxdev/demxdev 0 2026-12-20 19:25 ./"));
        assertFalse(AgentUpgradeManager.tarEntryTypeAllowed("lrwxrwxrwx demxdev/demxdev 0 2026-12-20 19:25 ./link -> /etc/passwd"));
        assertFalse(AgentUpgradeManager.tarEntryTypeAllowed("hrw-rw-r-- demxdev/demxdev 0 2026-12-20 19:25 ./a link to ./hard"));
        assertFalse(AgentUpgradeManager.tarEntryTypeAllowed("crw-rw-rw- demxdev/demxdev 0 2026-12-20 19:25 ./dev"));
        assertFalse(AgentUpgradeManager.tarEntryTypeAllowed(""));
        assertFalse(AgentUpgradeManager.tarEntryTypeAllowed(null));
    }
}
