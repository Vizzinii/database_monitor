package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.model.Models.Credential;
import com.southgrid.demx.model.Models.DbInstance;
import com.southgrid.demx.model.Models.DirectTestRequest;
import com.southgrid.demx.store.ConfigStore;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 直连测试（执行计划 2.3）：由平台进程 JDBC 直接连目标库（用于添加/编辑表单“测试 → 直连测试”）。
 * 口令只用于本次连接，不写日志、不回显到错误消息；成功后立即关闭连接。
 */
@Service
public class DirectDbTester {
    private static final Logger log = LoggerFactory.getLogger(DirectDbTester.class);

    private final ConfigStore configs;
    private final CryptoService crypto;
    private final TimeService times;

    public DirectDbTester(ConfigStore configs, CryptoService crypto, TimeService times) {
        this.configs = configs;
        this.crypto = crypto;
        this.times = times;
    }

    public Map<String, Object> test(DirectTestRequest req) {
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        String host;
        int port;
        String username;
        String password;
        String connectParams;
        DbInstance stored = null;
        Credential cred = null;
        if (req.dbInstanceId() != null) {
            stored = configs.findDb(req.dbInstanceId());
            if (stored == null) {
                throw ApiException.notFound("数据库监控对象不存在: " + req.dbInstanceId());
            }
            cred = configs.findCredential(stored.id());
        }
        host = req.host() == null || req.host().isBlank() ? (stored == null ? null : stored.host()) : req.host().trim();
        port = req.port() == null ? (stored == null ? 0 : stored.port()) : req.port();
        username = req.username() == null || req.username().isBlank()
            ? (cred == null ? null : cred.username()) : req.username().trim();
        if (req.password() != null && !req.password().isEmpty()) {
            password = req.password();
        } else if (cred != null) {
            password = crypto.decryptMaster(cred.passwordEnc());
        } else {
            password = null;
        }
        connectParams = req.connectParams() != null ? req.connectParams().trim()
            : (stored == null ? null : stored.connectParams());
        if (host == null || host.isEmpty() || host.chars().anyMatch(Character::isWhitespace)) {
            throw ApiException.badRequest("host 必填");
        }
        if (port < 1 || port > 65535) {
            throw ApiException.badRequest("port 必须在 1-65535 之间");
        }
        if (username == null || username.isEmpty() || password == null || password.isEmpty()) {
            throw ApiException.badRequest("username/password 必填（编辑已有实例时 password 留空表示使用已保存凭据）");
        }
        String url = jdbcUrl(host, port, connectParams);
        long start = System.nanoTime();
        try {
            Class.forName("dm.jdbc.driver.DmDriver");
            DriverManager.setLoginTimeout(6);
            try (Connection conn = DriverManager.getConnection(url, username, password)) {
                String version = serverVersion(conn);
                boolean valid = conn.isValid(3);
                long ms = (System.nanoTime() - start) / 1_000_000L;
                Map<String, Object> resp = base(host, port, username, ms);
                resp.put("success", valid);
                resp.put("message", valid ? "连接成功：" + version : "连接失败：连接已建立但校验无效");
                log.info("Direct db test host={}:{} user={} success={} latencyMs={}", host, port, username, valid, ms);
                return resp;
            }
        } catch (SQLException | ClassNotFoundException e) {
            long ms = (System.nanoTime() - start) / 1_000_000L;
            String msg = safeMessage(e, password);
            Map<String, Object> resp = base(host, port, username, ms);
            resp.put("success", false);
            resp.put("message", "连接失败：" + msg);
            log.info("Direct db test host={}:{} user={} success=false latencyMs={} reason={}", host, port, username,
                ms, msg);
            return resp;
        } catch (RuntimeException e) {
            long ms = (System.nanoTime() - start) / 1_000_000L;
            String msg = safeMessage(e, password);
            Map<String, Object> resp = base(host, port, username, ms);
            resp.put("success", false);
            resp.put("message", "连接失败：" + msg);
            log.info("Direct db test host={}:{} user={} success=false latencyMs={} reason={}", host, port, username,
                ms, msg);
            return resp;
        }
    }

    /** 真实服务器版本（V$INSTANCE.SVR_VERSION）；查询失败时回退到 JDBC 元数据（元数据在 DM 驱动里是驱动版本号）。 */
    private static String serverVersion(Connection conn) {
        try (java.sql.Statement st = conn.createStatement();
             java.sql.ResultSet rs = st.executeQuery("SELECT SVR_VERSION FROM V$INSTANCE")) {
            if (rs.next()) {
                String v = rs.getString(1);
                if (v != null && !v.isBlank()) {
                    return v.trim();
                }
            }
        } catch (SQLException ignored) {
            // 账号无 V$INSTANCE 权限时仍算连接成功，仅消息回退
        }
        try {
            return String.valueOf(conn.getMetaData().getDatabaseProductName()) + " " + conn.getMetaData().getDatabaseProductVersion();
        } catch (SQLException e) {
            return "DM8";
        }
    }

    private Map<String, Object> base(String host, int port, String username, long ms) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("mode", "direct");
        resp.put("host", host);
        resp.put("port", port);
        resp.put("username", username);
        resp.put("latencyMs", ms);
        resp.put("serverTime", times.isoNow());
        return resp;
    }

    public static String jdbcUrl(String host, int port, String connectParams) {
        String base = "jdbc:dm://" + host + ":" + port;
        if (connectParams == null || connectParams.isBlank()) {
            return base;
        }
        String p = connectParams.trim();
        while (p.startsWith("?") || p.startsWith("&")) {
            p = p.substring(1);
        }
        return p.isEmpty() ? base : base + "?" + p;
    }

    private static String safeMessage(Throwable e, String password) {
        // 类似 Agent 的失败口径：合并 cause 链（如 Communication error | ConnectException: Connection refused），
        // 错误端口/不可达时给出可判断的根因，而不是只有一句 Communication error。
        StringBuilder sb = new StringBuilder();
        Throwable t = e;
        int depth = 0;
        while (t != null && depth < 6) {
            String m = t.getMessage();
            if (m == null || m.isBlank()) {
                m = t.getClass().getSimpleName();
            }
            String part = depth == 0 ? m : t.getClass().getSimpleName() + ": " + m;
            if (sb.indexOf(m) < 0) {
                if (sb.length() > 0) {
                    sb.append(" | ");
                }
                sb.append(part);
            }
            t = t.getCause();
            depth++;
        }
        String m = sb.length() == 0 ? e.getClass().getSimpleName() : sb.toString();
        if (password != null && !password.isEmpty()) {
            m = m.replace(password, "***");
        }
        m = m.replaceAll("(?i)(password|pwd|口令)\\s*[=:]\\s*\\S+", "$1=***");
        m = m.replaceAll("[\\r\\n]+", " ");
        return m.length() > 500 ? m.substring(0, 500) : m;
    }
}
