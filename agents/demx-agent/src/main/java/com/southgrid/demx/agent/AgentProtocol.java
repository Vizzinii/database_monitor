package com.southgrid.demx.agent;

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

    /** 命令白名单：W1 三个内置命令 + W3 受控 script.run（平台侧 agent_script_enabled 开关 + sha256 校验）。 */
    public static final Set<String> COMMANDS = Set.of("agent.ping", "agent.sync_config", "collect.now", "script.run",
        "process.start", "process.stop", "process.restart");

    /** W4.2：受管 systemd 服务名白名单正则（与平台 SERVICE_NAME_REGEX 一致；首字符须字母/数字）。 */
    public static final String SERVICE_NAME_REGEX = "[A-Za-z0-9][A-Za-z0-9_.@-]{0,79}";

    /** collect.now 的 target 参数白名单。 */
    public static final Set<String> COLLECT_TARGETS = Set.of("ALL", "HOST");
}
