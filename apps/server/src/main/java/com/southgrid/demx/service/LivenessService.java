package com.southgrid.demx.service;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.ConfigStore;
import java.time.LocalDateTime;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

/**
 * 失联判定后台任务（执行计划 2.5）：
 *   - 主机/Agent：now - last_heartbeat_at > mf_invalid_time（默认 180s）→ AGENT_NODE.OFFLINE、HOST.UNKNOWN；
 *   - 数据库实例：now - LAST_REPORT_AT（每次收到该 DB 的样本批次刷新；独立于 UPDATED_AT）> db_invalid_time（默认 300s）→ DB_INSTANCE.UNKNOWN；
 *   - 只对 ONLINE/ERROR 的启用实例判定，禁用实例保持原状态；
 *   - 恢复上报后由心跳/上报把状态写回 ONLINE（数据库 ERROR 由采集结果写回）；
 *   - 后台任务自身异常只记日志，不影响 Agent 上报/页面请求。
 * 阈值每次从 SYSTEM_CONFIG 读取（系统配置页可修改，修改后下一个 tick 生效）。
 */
@Service
public class LivenessService {
    private static final Logger log = LoggerFactory.getLogger(LivenessService.class);

    private final AgentStore agents;
    private final ConfigStore configs;
    private final TimeService times;

    public LivenessService(AgentStore agents, ConfigStore configs, TimeService times) {
        this.agents = agents;
        this.configs = configs;
        this.times = times;
    }

    @Scheduled(initialDelay = 2000, fixedDelay = 5000)
    public void tick() {
        try {
            judge(times.now());
        } catch (RuntimeException e) {
            log.error("Liveness tick failed: {}", e.getMessage(), e);
        }
    }

    /** 可被测试直接调用；返回本次标记的各状态数量。 */
    public int[] judge(LocalDateTime now) {
        int mfSec = configs.systemConfigInt("mf_invalid_time", 180);
        int dbSec = configs.systemConfigInt("db_invalid_time", 300);
        LocalDateTime mfCutoff = now.minusSeconds(Math.max(1, mfSec));
        LocalDateTime dbCutoff = now.minusSeconds(Math.max(1, dbSec));
        int agentOff = agents.markStaleAgents(mfCutoff, now);
        int hostUnknown = agents.markStaleHosts(mfCutoff, now);
        int dbUnknown = configs.markStaleDbs(dbCutoff, now);
        if (agentOff > 0 || hostUnknown > 0 || dbUnknown > 0) {
            log.info("Liveness: marked {} agent(s) OFFLINE (mf_invalid_time={}s), {} host(s) UNKNOWN, "
                + "{} db instance(s) UNKNOWN (db_invalid_time={}s) at {}", agentOff, mfSec, hostUnknown, dbUnknown,
                dbSec, times.iso(now));
        }
        return new int[] {agentOff, hostUnknown, dbUnknown};
    }
}
