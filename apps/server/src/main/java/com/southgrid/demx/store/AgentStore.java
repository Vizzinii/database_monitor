package com.southgrid.demx.store;

import com.southgrid.demx.model.Models.AgentNode;
import com.southgrid.demx.model.Models.Host;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class AgentStore {
    private static final String AGENT_COLS =
        "ID, AGENT_ID, AGENT_KEY_HASH, AGENT_KEY_ENC, AGENT_KEY_MASKED, HOSTNAME, OS, OS_VERSION, ARCH, IP_LIST, "
            + "CPU_CORES, MEM_TOTAL_MB, DISK_TOTAL_MB, VERSION, CAPABILITIES, STATUS, LAST_HEARTBEAT_AT, "
            + "REGISTERED_AT, CREATED_AT, UPDATED_AT";
    private static final String HOST_COLS =
        "ID, AGENT_ID, NAME, OS, OS_VERSION, ARCH, CPU_CORES, MEM_TOTAL_MB, DISK_TOTAL_MB, STATUS, INNER_IP, "
            + "OUTER_IP, IP_LIST, LAST_HEARTBEAT_AT, LAST_REPORT_AT, REGISTERED_AT, CREATED_AT, UPDATED_AT";

    private final JdbcTemplate jdbc;

    public AgentStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public long nextId() {
        Long id = jdbc.queryForObject("SELECT SEQ_DEMX.NEXTVAL FROM DUAL", Long.class);
        return Objects.requireNonNull(id);
    }

    public static AgentNode mapAgent(ResultSet rs, int rowNum) throws SQLException {
        return new AgentNode(
            rs.getLong("ID"), rs.getString("AGENT_ID"), rs.getString("AGENT_KEY_HASH"),
            rs.getString("AGENT_KEY_ENC"), rs.getString("AGENT_KEY_MASKED"), rs.getString("HOSTNAME"),
            rs.getString("OS"), rs.getString("OS_VERSION"), rs.getString("ARCH"), rs.getString("IP_LIST"),
            Rows.intObj(rs, "CPU_CORES"), Rows.longObj(rs, "MEM_TOTAL_MB"), Rows.longObj(rs, "DISK_TOTAL_MB"),
            rs.getString("VERSION"), rs.getString("CAPABILITIES"), rs.getString("STATUS"),
            Rows.ldt(rs, "LAST_HEARTBEAT_AT"), Rows.ldt(rs, "REGISTERED_AT"),
            Rows.ldt(rs, "CREATED_AT"), Rows.ldt(rs, "UPDATED_AT"));
    }

    public static Host mapHost(ResultSet rs, int rowNum) throws SQLException {
        return new Host(
            rs.getLong("ID"), rs.getString("AGENT_ID"), rs.getString("NAME"), rs.getString("OS"),
            rs.getString("OS_VERSION"), rs.getString("ARCH"), Rows.intObj(rs, "CPU_CORES"),
            Rows.longObj(rs, "MEM_TOTAL_MB"), Rows.longObj(rs, "DISK_TOTAL_MB"), rs.getString("STATUS"),
            rs.getString("INNER_IP"), rs.getString("OUTER_IP"), rs.getString("IP_LIST"),
            Rows.ldt(rs, "LAST_HEARTBEAT_AT"), Rows.ldt(rs, "LAST_REPORT_AT"), Rows.ldt(rs, "REGISTERED_AT"),
            Rows.ldt(rs, "CREATED_AT"), Rows.ldt(rs, "UPDATED_AT"));
    }

    public AgentNode findAgentByAgentId(String agentId) {
        List<AgentNode> list = jdbc.query(
            "SELECT " + AGENT_COLS + " FROM AGENT_NODE WHERE AGENT_ID = ?", this::mapAgentSafe, agentId);
        return list.isEmpty() ? null : list.get(0);
    }

    public AgentNode findAgentByKeyHash(String keyHash) {
        List<AgentNode> list = jdbc.query(
            "SELECT " + AGENT_COLS + " FROM AGENT_NODE WHERE AGENT_KEY_HASH = ?", this::mapAgentSafe, keyHash);
        return list.isEmpty() ? null : list.get(0);
    }

    public AgentNode findAgentByHostId(long hostId) {
        List<AgentNode> list = jdbc.query(
            "SELECT " + AGENT_COLS + " FROM AGENT_NODE WHERE AGENT_ID = (SELECT AGENT_ID FROM HOST WHERE ID = ?)",
            this::mapAgentSafe, hostId);
        return list.isEmpty() ? null : list.get(0);
    }

    public AgentNode findAgentById(long id) {
        List<AgentNode> list = jdbc.query(
            "SELECT " + AGENT_COLS + " FROM AGENT_NODE WHERE ID = ?", this::mapAgentSafe, id);
        return list.isEmpty() ? null : list.get(0);
    }

    private AgentNode mapAgentSafe(ResultSet rs, int rowNum) throws SQLException {
        return mapAgent(rs, rowNum);
    }

    public List<AgentNode> listAgents() {
        return jdbc.query("SELECT " + AGENT_COLS + " FROM AGENT_NODE ORDER BY ID", AgentStore::mapAgent);
    }

    public void insertAgent(AgentNode a) {
        jdbc.update("INSERT INTO AGENT_NODE (ID, AGENT_ID, AGENT_KEY_HASH, AGENT_KEY_ENC, AGENT_KEY_MASKED, "
                + "HOSTNAME, OS, OS_VERSION, ARCH, IP_LIST, CPU_CORES, MEM_TOTAL_MB, DISK_TOTAL_MB, VERSION, "
                + "CAPABILITIES, STATUS, LAST_HEARTBEAT_AT, REGISTERED_AT, CREATED_AT, UPDATED_AT) "
                + "VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            a.id(), a.agentId(), a.agentKeyHash(), a.agentKeyEnc(), a.agentKeyMasked(), a.hostname(), a.os(),
            a.osVersion(), a.arch(), a.ipList(), a.cpuCores(), a.memTotalMb(), a.diskTotalMb(), a.version(),
            a.capabilities(), a.status(), Rows.ts(a.lastHeartbeatAt()), Rows.ts(a.registeredAt()),
            Rows.ts(a.createdAt()), Rows.ts(a.updatedAt()));
    }

    public void updateAgentOnRegister(AgentNode a) {
        jdbc.update("UPDATE AGENT_NODE SET HOSTNAME=?, OS=?, OS_VERSION=?, ARCH=?, IP_LIST=?, CPU_CORES=?, "
                + "MEM_TOTAL_MB=?, DISK_TOTAL_MB=?, VERSION=?, CAPABILITIES=?, STATUS='ONLINE', "
                + "LAST_HEARTBEAT_AT=?, UPDATED_AT=? WHERE AGENT_ID=?",
            a.hostname(), a.os(), a.osVersion(), a.arch(), a.ipList(), a.cpuCores(), a.memTotalMb(),
            a.diskTotalMb(), a.version(), a.capabilities(), Rows.ts(a.lastHeartbeatAt()), Rows.ts(a.updatedAt()),
            a.agentId());
    }

    public void touchHeartbeat(String agentId, LocalDateTime now) {
        jdbc.update("UPDATE AGENT_NODE SET LAST_HEARTBEAT_AT=?, STATUS='ONLINE', UPDATED_AT=? WHERE AGENT_ID=?",
            Rows.ts(now), Rows.ts(now), agentId);
        jdbc.update("UPDATE HOST SET LAST_HEARTBEAT_AT=?, STATUS='ONLINE', UPDATED_AT=? WHERE AGENT_ID=?",
            Rows.ts(now), Rows.ts(now), agentId);
    }

    public Host findHostById(long id) {
        List<Host> list = jdbc.query("SELECT " + HOST_COLS + " FROM HOST WHERE ID = ?", AgentStore::mapHost, id);
        return list.isEmpty() ? null : list.get(0);
    }

    /**
     * R2.3：在事务内锁 HOST 行（SELECT ... FOR UPDATE）。deleteHost 先锁 HOST 再查 DB 列表，
     * createDbInstance 在事务内锁 HOST 再插入，避免并发下出现孤儿 DB 或漏删。
     */
    public Host lockHost(long id) {
        List<Host> list = jdbc.query("SELECT " + HOST_COLS + " FROM HOST WHERE ID = ? FOR UPDATE",
            AgentStore::mapHost, id);
        return list.isEmpty() ? null : list.get(0);
    }

    public Host findHostByAgentId(String agentId) {
        List<Host> list = jdbc.query(
            "SELECT " + HOST_COLS + " FROM HOST WHERE AGENT_ID = ?", AgentStore::mapHost, agentId);
        return list.isEmpty() ? null : list.get(0);
    }

    public List<Host> listHosts() {
        return jdbc.query("SELECT " + HOST_COLS + " FROM HOST ORDER BY ID", AgentStore::mapHost);
    }

    public void insertHost(Host h) {
        jdbc.update("INSERT INTO HOST (ID, AGENT_ID, NAME, OS, OS_VERSION, ARCH, CPU_CORES, MEM_TOTAL_MB, "
                + "DISK_TOTAL_MB, STATUS, INNER_IP, OUTER_IP, IP_LIST, LAST_HEARTBEAT_AT, LAST_REPORT_AT, "
                + "REGISTERED_AT, CREATED_AT, UPDATED_AT) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
            h.id(), h.agentId(), h.name(), h.os(), h.osVersion(), h.arch(), h.cpuCores(), h.memTotalMb(),
            h.diskTotalMb(), h.status(), h.innerIp(), h.outerIp(), h.ipList(), Rows.ts(h.lastHeartbeatAt()),
            Rows.ts(h.lastReportAt()), Rows.ts(h.registeredAt()), Rows.ts(h.createdAt()), Rows.ts(h.updatedAt()));
    }

    public void updateHostOnRegister(Host h) {
        jdbc.update("UPDATE HOST SET NAME=?, OS=?, OS_VERSION=?, ARCH=?, CPU_CORES=?, MEM_TOTAL_MB=?, "
                + "DISK_TOTAL_MB=?, IP_LIST=?, STATUS='ONLINE', INNER_IP=?, OUTER_IP=?, LAST_HEARTBEAT_AT=?, "
                + "UPDATED_AT=? WHERE ID=?",
            h.name(), h.os(), h.osVersion(), h.arch(), h.cpuCores(), h.memTotalMb(), h.diskTotalMb(),
            h.ipList(), h.innerIp(), h.outerIp(), Rows.ts(h.lastHeartbeatAt()), Rows.ts(h.updatedAt()), h.id());
    }

    /**
     * R2.3：上报到达时只推进 LAST_REPORT_AT；仅当心跳仍新鲜（mf_invalid_time 内）才把 HOST 置 ONLINE，
     * 避免心跳已过期的 HOST 被每 5s 的报告翻回 ONLINE 造成状态抖动。
     */
    public void updateHostReport(String agentId, LocalDateTime now) {
        int threshold = 180;
        try {
            String raw = jdbc.queryForObject("SELECT CONFIG_VALUE FROM SYSTEM_CONFIG WHERE CONFIG_KEY='mf_invalid_time'",
                String.class);
            if (raw != null) {
                threshold = Math.max(1, Integer.parseInt(raw.trim()));
            }
        } catch (RuntimeException ignored) {
            // 配置缺失/解析失败走默认 180s（与 SystemConfigService.DEFAULTS 一致）
        }
        jdbc.update("UPDATE HOST SET LAST_REPORT_AT=?, UPDATED_AT=?, "
                + "STATUS=CASE WHEN LAST_HEARTBEAT_AT IS NOT NULL AND "
                + "DATEDIFF(SS, LAST_HEARTBEAT_AT, ?) <= ? THEN 'ONLINE' ELSE STATUS END "
                + "WHERE AGENT_ID=?",
            Rows.ts(now), Rows.ts(now), Rows.ts(now), threshold, agentId);
    }

    /** W1.7 人工编辑主机基本信息（不改 IP/状态/心跳/报告时间；Agent 重新注册会刷新硬件事实）。 */
    public int updateHostProfile(long id, String name, String os, String osVersion, String arch, Integer cpuCores,
                                 Long memTotalMb, Long diskTotalMb, LocalDateTime now) {
        return jdbc.update("UPDATE HOST SET NAME=?, OS=?, OS_VERSION=?, ARCH=?, CPU_CORES=?, MEM_TOTAL_MB=?, "
                + "DISK_TOTAL_MB=?, UPDATED_AT=? WHERE ID=?",
            name, os, osVersion, arch, cpuCores, memTotalMb, diskTotalMb, Rows.ts(now), id);
    }

    /** W1.7 删除主机时同时移除其 Agent 注册（该 Agent 的密钥随之失效）；历史样本/事件保留。 */
    public int deleteAgent(String agentId) {
        return jdbc.update("DELETE FROM AGENT_NODE WHERE AGENT_ID=?", agentId);
    }

    public int deleteHost(long id) {
        return jdbc.update("DELETE FROM HOST WHERE ID=?", id);
    }

    public int updateHostNetwork(long id, String innerIp, String outerIp, String ipList, LocalDateTime now) {
        return jdbc.update("UPDATE HOST SET INNER_IP=?, OUTER_IP=?, IP_LIST=?, UPDATED_AT=? WHERE ID=?",
            innerIp, outerIp, ipList, Rows.ts(now), id);
    }

    public void updateHostsForDbInstances(long hostId, String host, LocalDateTime now) {
        jdbc.update("UPDATE DB_INSTANCE SET HOST=?, UPDATED_AT=? WHERE HOST_ID=?", host, Rows.ts(now), hostId);
    }

    /** 失联判定：心跳早于 cutoff 的 ONLINE Agent → OFFLINE。 */
    public int markStaleAgents(LocalDateTime cutoff, LocalDateTime now) {
        return jdbc.update("UPDATE AGENT_NODE SET STATUS='OFFLINE', UPDATED_AT=? WHERE STATUS='ONLINE' "
            + "AND (LAST_HEARTBEAT_AT IS NULL OR LAST_HEARTBEAT_AT < ?)", Rows.ts(now), Rows.ts(cutoff));
    }

    /** 失联判定：心跳早于 cutoff 的 ONLINE 主机 → UNKNOWN。 */
    public int markStaleHosts(LocalDateTime cutoff, LocalDateTime now) {
        return jdbc.update("UPDATE HOST SET STATUS='UNKNOWN', UPDATED_AT=? WHERE STATUS='ONLINE' "
            + "AND (LAST_HEARTBEAT_AT IS NULL OR LAST_HEARTBEAT_AT < ?)", Rows.ts(now), Rows.ts(cutoff));
    }

    public int markHostsOnlineByAgent(String agentId, LocalDateTime reportAt) {
        return jdbc.update("UPDATE HOST SET STATUS='ONLINE', LAST_REPORT_AT=?, UPDATED_AT=? WHERE AGENT_ID=?",
            Rows.ts(reportAt), Rows.ts(reportAt), agentId);
    }
}
