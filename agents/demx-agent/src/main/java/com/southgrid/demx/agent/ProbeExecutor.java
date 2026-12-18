package com.southgrid.demx.agent;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 连接探针执行器（仅“代理测试”连接检查）：
 * 解密平台下发的一次性口令 → JDBC 连接目标库并执行 SELECT INSTANCE_NAME, SVR_VERSION FROM V$INSTANCE → 回传成功/失败原因。
 * 不执行脚本/命令/SQL 文本（探针不含这些字段）。
 */
public final class ProbeExecutor {
    public record ProbeTaskSpec(String probeId, long dbInstanceId, String host, int port, String username,
                                String passwordCipher, String passwordAlg, String instanceName,
                                String connectParams, int timeoutMs, String expiresAt) {
    }

    public record ProbeResult(boolean success, String message, long latencyMs) {
    }

    private final ExecutorService pool = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "probe-worker");
        t.setDaemon(true);
        return t;
    });

    public ProbeResult execute(String agentId, String agentKey, ProbeTaskSpec task) {
        long start = System.currentTimeMillis();
        Future<ProbeResult> future = pool.submit(() -> run(agentId, agentKey, task));
        try {
            return future.get(Math.max(200, task.timeoutMs()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            return new ProbeResult(false, "连接超时（超过 " + task.timeoutMs() + "ms）", System.currentTimeMillis() - start);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new ProbeResult(false, "探针执行被中断", System.currentTimeMillis() - start);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            return new ProbeResult(false, "探针执行失败：" + DbCollector.describe(cause), System.currentTimeMillis() - start);
        }
    }

    private ProbeResult run(String agentId, String agentKey, ProbeTaskSpec task) {
        long start = System.currentTimeMillis();
        String password;
        // 2026-12-18 复审二轮：先校验 host/connectParams（白名单），再做口令解密/连接
        try {
            DbCollector.normalizeParams(task.connectParams());
            if (!DbCollector.validHost(task.host()) || task.port() < 1 || task.port() > 65535) {
                throw new IllegalArgumentException("invalid host or port");
            }
        } catch (IllegalArgumentException e) {
            return new ProbeResult(false, "探针失败：连接参数或主机不合法", 0);
        }
        try {
            if (task.passwordAlg() == null || !task.passwordAlg().startsWith("AES-256-GCM")) {
                return new ProbeResult(false, "探针失败：不支持的探针口令算法", 0);
            }
            password = Crypto.decryptFromPlatform(agentId, agentKey, task.passwordCipher());
        } catch (Exception e) {
            return new ProbeResult(false, "探针失败：无法解密探针口令", System.currentTimeMillis() - start);
        }
        try {
            DriverManager.setLoginTimeout(Math.max(1, (task.timeoutMs() + 999) / 1000));
            try (Connection c = DbCollector.openTestConnection(task.host(), task.port(), task.username(), password,
                task.connectParams()); Statement st = c.createStatement()) {
                st.setQueryTimeout(Math.max(1, (task.timeoutMs() + 999) / 1000));
                String instanceName = "?";
                String version = "?";
                try (ResultSet rs = st.executeQuery("SELECT INSTANCE_NAME, SVR_VERSION FROM V$INSTANCE")) {
                    if (rs.next()) {
                        instanceName = rs.getString(1);
                        version = rs.getString(2);
                    }
                }
                long ms = System.currentTimeMillis() - start;
                String msg = "连接成功：" + instanceName + " (" + version + ")";
                if (msg.length() > 480) {
                    msg = msg.substring(0, 480);
                }
                return new ProbeResult(true, msg, ms);
            }
        } catch (SQLException e) {
            long ms = System.currentTimeMillis() - start;
            String msg = "连接失败：" + DbCollector.describe(e);
            if (msg.length() > 480) {
                msg = msg.substring(0, 480);
            }
            return new ProbeResult(false, msg, ms);
        } catch (Exception e) {
            long ms = System.currentTimeMillis() - start;
            String msg = "连接失败：" + DbCollector.describe(e);
            if (msg.length() > 480) {
                msg = msg.substring(0, 480);
            }
            return new ProbeResult(false, msg, ms);
        }
    }
}
