package com.southgrid.demx.agent;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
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

    /**
     * 探针专用有界线程池（与采集线程池完全隔离，保证探针优先、不被慢 JDBC 采集占满）。
     * 线程 daemon；execute 用 future.get(timeoutMs) 限时，超时 cancel(true) 并回传失败。
     */
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 60, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(16), r -> {
            Thread t = new Thread(r, "probe-worker");
            t.setDaemon(true);
            return t;
        }, new ThreadPoolExecutor.AbortPolicy());

    public ProbeResult execute(String agentId, String agentKey, ProbeTaskSpec task) {
        long start = System.currentTimeMillis();
        Future<ProbeResult> future;
        try {
            future = pool.submit(() -> run(agentId, agentKey, task));
        } catch (RejectedExecutionException e) {
            return new ProbeResult(false, "探针队列已满，请稍后重试", 0);
        }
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
        String effectiveParams;
        // 2026-12-18 复审二轮：先校验 host/connectParams（白名单），再做口令解密/连接
        try {
            DbCollector.normalizeParams(task.connectParams());
            if (!DbCollector.validHost(task.host()) || task.port() < 1 || task.port() > 65535) {
                throw new IllegalArgumentException("invalid host or port");
            }
            // W1.6：探针显式带 connectTimeout/socketTimeout（未显式给出时按本次 timeoutMs 注入），
            // 避免慢连接把探针线程长期占住；仍会被 DbCollector.openTestConnection 再次白名单校验。
            effectiveParams = withProbeTimeouts(task.connectParams(), task.timeoutMs());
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
            // R2.3：移除全局 DriverManager.setLoginTimeout；超时由 withProbeTimeouts 注入的 URL 参数提供。
            try (Connection c = DbCollector.openTestConnection(task.host(), task.port(), task.username(), password,
                effectiveParams); Statement st = c.createStatement()) {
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

    /** 参数名是否已存在（忽略大小写）。 */
    private static boolean hasKey(String params, String key) {
        if (params == null || params.isEmpty()) {
            return false;
        }
        for (String pair : params.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).trim().equalsIgnoreCase(key)) {
                return true;
            }
        }
        return false;
    }

    /** 在已规范化的 connectParams 上补齐本次探针的 connectTimeout/socketTimeout（毫秒）。 */
    static String withProbeTimeouts(String raw, int timeoutMs) {
        String p = DbCollector.normalizeParams(raw);
        int ms = Math.max(500, Math.min(3_600_000, timeoutMs > 0 ? timeoutMs : 5000));
        if (!hasKey(p, "connectTimeout")) {
            p = p.isEmpty() ? ("connectTimeout=" + ms) : (p + "&connectTimeout=" + ms);
        }
        if (!hasKey(p, "socketTimeout")) {
            p = p.isEmpty() ? ("socketTimeout=" + ms) : (p + "&socketTimeout=" + ms);
        }
        return p;
    }

    /** 停止探针线程池（Agent 关闭时调用）；不无限等待被 JDBC 卡住的 daemon 线程。 */
    public void close() {
        pool.shutdownNow();
        try {
            pool.awaitTermination(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
