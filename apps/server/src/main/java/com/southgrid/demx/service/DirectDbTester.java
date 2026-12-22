package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.HostValidator;
import com.southgrid.demx.common.JdbcParams;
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
 *
 * <p>W1 补丁（审批 P0-1）：必须做服务端鉴权与对象范围校验，并写审计。
 * 带 dbInstanceId 时在读取已存凭据/解密之前先校验 {@code db.manage + DB 对象范围}；
 * ad-hoc（无 dbInstanceId）也必须具备 {@code db.manage}。成功/失败都写 {@code db.test.direct} 审计。</p>
 */
@Service
public class DirectDbTester {
    private static final Logger log = LoggerFactory.getLogger(DirectDbTester.class);

    private final ConfigStore configs;
    private final CryptoService crypto;
    private final TimeService times;
    private final PermissionService permissions;
    private final AuditService audit;

    public DirectDbTester(ConfigStore configs, CryptoService crypto, TimeService times) {
        this(configs, crypto, times, null, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DirectDbTester(ConfigStore configs, CryptoService crypto, TimeService times,
                          PermissionService permissions, AuditService audit) {
        this.configs = configs;
        this.crypto = crypto;
        this.times = times;
        this.permissions = permissions;
        this.audit = audit;
    }

    public Map<String, Object> test(DirectTestRequest req) {
        if (req == null) {
            throw ApiException.badRequest("请求体不能为空");
        }
        // 审批 P0-1：权限与对象范围必须在任何读库/解密/连接之前校验（越权 403 + DENIED 审计）。
        if (permissions != null) {
            if (req.dbInstanceId() != null) {
                permissions.require("db.manage", "DB", req.dbInstanceId());
            } else {
                permissions.require("db.manage");
            }
        }
        DbInstance stored = null;
        Credential cred = null;
        if (req.dbInstanceId() != null) {
            stored = configs.findDb(req.dbInstanceId());
            if (stored == null) {
                throw ApiException.notFound("数据库监控对象不存在: " + req.dbInstanceId());
            }
            cred = configs.findCredential(stored.id());
        }
        boolean explicitPassword = req.password() != null && !req.password().isEmpty();
        boolean usesStoredPassword = !explicitPassword && cred != null;
        if (usesStoredPassword) {
            // W0-B 返工：使用已保存凭据时，连接目标必须与已保存对象完全一致，禁止“拿已存口令去连任意主机”。
            // 需要临时测试其他地址/端口/参数时，必须显式填写本次口令（不使用已存凭据）。
            if (req.host() != null && !req.host().isBlank() && !req.host().trim().equals(stored.host())) {
                throw storedCredentialBound("host");
            }
            if (req.port() != null && req.port() != stored.port()) {
                throw storedCredentialBound("port");
            }
            if (req.username() != null && !req.username().isBlank() && !req.username().trim().equals(cred.username())) {
                throw storedCredentialBound("username");
            }
            if (req.connectParams() != null && !JdbcParams.equivalent(req.connectParams(), stored.connectParams())) {
                throw storedCredentialBound("connectParams");
            }
        }
        String host = req.host() == null || req.host().isBlank() ? (stored == null ? null : stored.host()) : req.host().trim();
        int port = req.port() == null ? (stored == null ? 0 : stored.port()) : req.port();
        String username = req.username() == null || req.username().isBlank()
            ? (cred == null ? null : cred.username()) : req.username().trim();
        String rawConnectParams = req.connectParams() != null ? req.connectParams()
            : (stored == null ? null : stored.connectParams());
        // 2026-12-18 复审：所有目标校验（host 元字符、port、白名单参数）都必须在解密已存口令之前完成。
        host = HostValidator.require(host, "host");
        String connectParams = JdbcParams.normalize(rawConnectParams);
        if (port < 1 || port > 65535) {
            throw ApiException.badRequest("port 必须在 1-65535 之间");
        }
        if (username == null || username.isEmpty() || (!explicitPassword && cred == null)) {
            throw ApiException.badRequest("username/password 必填（编辑已有实例时 password 留空表示使用已保存凭据）");
        }
        String password;
        if (explicitPassword) {
            password = req.password();
        } else {
            password = crypto.decryptPurpose(CryptoService.PURPOSE_DB_CREDENTIAL, cred.passwordEnc());
        }
        if (password == null || password.isEmpty()) {
            throw ApiException.badRequest("username/password 必填");
        }
        String url = jdbcUrl(host, port, connectParams);
        long start = System.nanoTime();
        try {
            Class.forName("dm.jdbc.driver.DmDriver");
            // R2.3：不再调用全局 DriverManager.setLoginTimeout（会互扰其它连接）；
            // 超时统一通过 jdbcUrl 中的 connectTimeout/socketTimeout 传入并封顶。
            try (Connection conn = DriverManager.getConnection(url, username, password)) {
                String version = serverVersion(conn);
                boolean valid = conn.isValid(3);
                long ms = (System.nanoTime() - start) / 1_000_000L;
                Map<String, Object> resp = base(host, port, username, ms);
                resp.put("success", valid);
                resp.put("message", valid ? "连接成功：" + version : "连接失败：连接已建立但校验无效");
                log.info("Direct db test host={}:{} user={} success={} latencyMs={}", host, port, username, valid, ms);
                auditTest(valid, req.dbInstanceId(), host, port, username, ms, null);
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
            auditTest(false, req.dbInstanceId(), host, port, username, ms, msg);
            return resp;
        } catch (RuntimeException e) {
            long ms = (System.nanoTime() - start) / 1_000_000L;
            String msg = safeMessage(e, password);
            Map<String, Object> resp = base(host, port, username, ms);
            resp.put("success", false);
            resp.put("message", "连接失败：" + msg);
            log.info("Direct db test host={}:{} user={} success=false latencyMs={} reason={}", host, port, username,
                ms, msg);
            auditTest(false, req.dbInstanceId(), host, port, username, ms, msg);
            return resp;
        }
    }

    private void auditTest(boolean success, Long dbInstanceId, String host, int port, String username, long ms,
                           String failureMessage) {
        if (audit == null) {
            return;
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("mode", dbInstanceId == null ? "direct-adhoc" : "direct-stored");
        detail.put("dbInstanceId", dbInstanceId);
        detail.put("host", host);
        detail.put("port", port);
        detail.put("username", username);
        detail.put("success", success);
        detail.put("latencyMs", ms);
        if (!success) {
            detail.put("message", failureMessage);
        }
        String action = "db.test.direct";
        Object resourceId = dbInstanceId != null ? dbInstanceId : (host + ":" + port);
        if (success) {
            audit.success(action, dbInstanceId != null ? "DB" : "HOST", resourceId, detail);
        } else {
            audit.failure(action, dbInstanceId != null ? "DB" : "HOST", resourceId, detail);
        }
    }

    /** 真实服务器版本（V$INSTANCE.SVR_VERSION）；查询失败时回退到 JDBC 元数据（元数据在 DM 驱动里是驱动版本号）。 */
    private static String serverVersion(Connection conn) {
        try (java.sql.Statement st = conn.createStatement()) {
            st.setQueryTimeout(5);
            try (java.sql.ResultSet rs = st.executeQuery("SELECT SVR_VERSION FROM V$INSTANCE")) {
            if (rs.next()) {
                String v = rs.getString(1);
                if (v != null && !v.isBlank()) {
                    return v.trim();
                }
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

    /** R2.3：连接超时上限 10s、读写超时上限 30s（入参再大也钳制）。 */
    static final int MAX_CONNECT_TIMEOUT_MS = 10_000;
    static final int MAX_SOCKET_TIMEOUT_MS = 30_000;

    public static String jdbcUrl(String host, int port, String connectParams) {
        String base = "jdbc:dm://" + host + ":" + port;
        String p = JdbcParams.normalize(connectParams);
        // R2.3：超时在 URL 中传（不再依赖全局 DriverManager.setLoginTimeout），
        // 未给时注入默认（connect 10s / socket 30s）；给了超大的值也要钳到上限。
        boolean hasConnect = hasKey(p, "connectTimeout");
        boolean hasSocket = hasKey(p, "socketTimeout");
        StringBuilder out = new StringBuilder();
        if (!p.isEmpty()) {
            for (String pair : p.split("&")) {
                int eq = pair.indexOf('=');
                String key = eq > 0 ? pair.substring(0, eq) : pair;
                String value = eq > 0 ? pair.substring(eq + 1) : "";
                if (key.equalsIgnoreCase("connectTimeout")) {
                    value = String.valueOf(capTimeout(value, MAX_CONNECT_TIMEOUT_MS));
                } else if (key.equalsIgnoreCase("socketTimeout")) {
                    value = String.valueOf(capTimeout(value, MAX_SOCKET_TIMEOUT_MS));
                }
                if (out.length() > 0) {
                    out.append('&');
                }
                out.append(key).append('=').append(value);
            }
        }
        if (!hasConnect) {
            if (out.length() > 0) {
                out.append('&');
            }
            out.append("connectTimeout=").append(MAX_CONNECT_TIMEOUT_MS);
        }
        if (!hasSocket) {
            if (out.length() > 0) {
                out.append('&');
            }
            out.append("socketTimeout=").append(MAX_SOCKET_TIMEOUT_MS);
        }
        return base + "?" + out;
    }

    private static int capTimeout(String raw, int maxMs) {
        try {
            long v = Long.parseLong(raw.trim());
            if (v < 1) {
                return maxMs;
            }
            return (int) Math.min(v, maxMs);
        } catch (RuntimeException e) {
            return maxMs;
        }
    }

    private static boolean hasKey(String params, String key) {
        for (String pair : params.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equalsIgnoreCase(key)) {
                return true;
            }
        }
        return false;
    }

    private static ApiException storedCredentialBound(String field) {
        return ApiException.badRequest("STORED_CREDENTIAL_BOUND",
            "使用已保存凭据时不能修改连接目标字段 " + field + "；请使用已保存的主机/端口/用户名/连接参数，或填写本次口令做临时测试");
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
