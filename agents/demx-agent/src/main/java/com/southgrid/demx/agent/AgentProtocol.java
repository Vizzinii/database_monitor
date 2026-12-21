package com.southgrid.demx.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Agent 协议 v1.2 常量（W1.6）：协议版本、能力宣告、W1 最小命令白名单。 */
public final class AgentProtocol {
    private AgentProtocol() {
    }

    public static final String PROTOCOL_VERSION = "1.4";

    /** 注册/心跳宣告的完整能力：旧能力 host/db/probe + v1.2 新能力。 */
    public static final List<String> CAPABILITIES = List.of(
        "host", "db", "probe",
        "commands.v1", "agent.ping", "agent.sync_config", "collect.now", "script.v1", "exec.v2", "proc.v1");

    /**
     * W4 复审 P1-6：仅 Linux 实现的能力（/bin/sh 脚本、systemd 服务控制、tar 自升级）。
     * Windows Agent 不得宣告这些能力，避免平台把 Linux-only 命令/升级包下发给无法执行的 Windows 主机。
     */
    public static final List<String> LINUX_ONLY_CAPABILITIES = List.of("script.v1", "exec.v2", "proc.v1", "upgrade.v1");

    /** 返回某 OS 的注册能力宣告（Windows 过滤掉 Linux-only 能力；不修改共享的 CAPABILITIES 常量）。 */
    public static List<String> capabilitiesFor(boolean windows) {
        List<String> caps = new ArrayList<>(CAPABILITIES);
        if (windows) {
            caps.removeAll(LINUX_ONLY_CAPABILITIES);
        }
        return caps;
    }

    /**
     * 统一的“运行期能力宣告”：注册/心跳与 /agent/commands/claim 请求体必须用同一份列表（二次复审 P3-1）。
     * 在 capabilitiesFor(windows) 基础上追加 W4 能力：process.v1（进程监控）、deep.v1、upgrade.v1（仅非 Windows）、
     * os.windows / os.linux。避免注册能力与 claim 请求体能力不一致。
     */
    public static List<String> registrationCapabilities(boolean windows) {
        List<String> caps = new ArrayList<>(capabilitiesFor(windows));
        caps.add("process.v1");
        caps.add("deep.v1");
        if (!windows) {
            caps.add("upgrade.v1");
        }
        caps.add("os." + (windows ? "windows" : "linux"));
        return caps;
    }

    /** 命令白名单：W1 三个内置命令 + W3 受控 script.run（平台侧 agent_script_enabled 开关 + sha256 校验）。 */
    public static final Set<String> COMMANDS = Set.of("agent.ping", "agent.sync_config", "collect.now", "script.run",
        "process.start", "process.stop", "process.restart");

    /** W4.2：受管 systemd 服务名白名单正则（与平台 SERVICE_NAME_REGEX 一致；首字符须字母/数字）。 */
    public static final String SERVICE_NAME_REGEX = "[A-Za-z0-9][A-Za-z0-9_.@-]{0,79}";

    /** collect.now 的 target 参数白名单。 */
    public static final Set<String> COLLECT_TARGETS = Set.of("ALL", "HOST");
}
