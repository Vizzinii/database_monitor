package com.southgrid.demx.service;

import com.southgrid.demx.common.TimeService;
import java.time.LocalDateTime;
import java.util.concurrent.locks.ReentrantLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * W1.6 命令后台任务：独立 @Scheduled（不依赖 JobLease/W1.3 并行实现），
 * 用简单本地锁避免同一实例内重叠执行；数据库侧每次状态迁移仍走条件 UPDATE（affected rows），
 * 多实例下也不会有两个赢家，最多是重复扫描做无害的 0 行更新。
 * 标记过期（EXPIRED）与执行超时/租约耗尽（TIMEOUT）并写审计（AuditService.failure）。
 */
@Component
public class AgentCommandScheduler {
    private static final Logger log = LoggerFactory.getLogger(AgentCommandScheduler.class);
    private static final long TICK_MS = 5000;

    private final AgentCommandService commands;
    private final AgentUpgradeService upgrades;
    private final TimeService times;
    private final ReentrantLock lock = new ReentrantLock();

    public AgentCommandScheduler(AgentCommandService commands, AgentUpgradeService upgrades, TimeService times) {
        this.commands = commands;
        this.upgrades = upgrades;
        this.times = times;
    }

    @Scheduled(initialDelay = 5000, fixedDelay = TICK_MS)
    public void tick() {
        if (!lock.tryLock()) {
            return; // 上一轮尚未结束：跳过本轮，避免重叠
        }
        try {
            LocalDateTime now = times.now();
            int changed = commands.sweep(now);
            if (changed > 0) {
                log.info("Agent command sweep marked {} command(s) EXPIRED/TIMEOUT at {}", changed, times.iso(now));
            }
            int upg = upgrades.sweep(now);
            if (upg > 0) {
                log.info("Agent upgrade sweep marked {} upgrade(s) EXPIRED/FAILED at {}", upg, times.iso(now));
            }
        } catch (RuntimeException e) {
            log.error("Agent command sweep tick failed: {}", e.getMessage(), e);
        } finally {
            lock.unlock();
        }
    }
}