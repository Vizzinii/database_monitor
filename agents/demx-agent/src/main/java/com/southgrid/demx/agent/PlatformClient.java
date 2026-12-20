package com.southgrid.demx.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.io.FileInputStream;
import java.security.KeyStore;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/** 平台 HTTP 客户端：全部为主动出站请求；不监听任何端口。 */
public final class PlatformClient {
    public record Resp(int status, JsonNode body) {
        public boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    public static final class UnavailableException extends RuntimeException {
        public UnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final String baseUrl;
    private final HttpClient http;
    private final ObjectMapper mapper = new ObjectMapper();

    public PlatformClient(String baseUrl) {
        this(baseUrl, "", "", "PKCS12");
    }

    /**
     * W1.2：HTTPS 默认使用 JVM 默认信任库校验证书与主机名（不信任全部证书）；测试环境可在
     * agent.properties 显式给出 tls.truststore/tls.truststore.password/tls.truststore.type，
     * 仅信任该 trustStore 中的 CA/自签证书。
     */
    public PlatformClient(String baseUrl, String trustStorePath, String trustStorePassword, String trustStoreType) {
        this.baseUrl = baseUrl;
        HttpClient.Builder builder = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .version(HttpClient.Version.HTTP_1_1);
        if (trustStorePath != null && !trustStorePath.isBlank()) {
            try {
                KeyStore ts = KeyStore.getInstance(trustStoreType == null || trustStoreType.isBlank()
                    ? "PKCS12" : trustStoreType);
                try (FileInputStream in = new FileInputStream(trustStorePath)) {
                    ts.load(in, trustStorePassword == null ? new char[0] : trustStorePassword.toCharArray());
                }
                TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
                tmf.init(ts);
                SSLContext ctx = SSLContext.getInstance("TLS");
                ctx.init(null, tmf.getTrustManagers(), null);
                builder.sslContext(ctx);
            } catch (Exception e) {
                throw new IllegalStateException("Agent TLS trustStore 加载失败: " + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : " " + e.getMessage()), e);
            }
        }
        this.http = builder.build();
    }

    public Resp register(String agentId, String agentKey, String enrollKey, Map<String, Object> body) {
        HttpRequest.Builder b = request("/agent/register", 15000).header("X-Agent-Key", agentKey)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json(body), StandardCharsets.UTF_8));
        if (agentId != null && !agentId.isBlank()) {
            b.header("X-Agent-Id", agentId);
        }
        if (enrollKey != null && !enrollKey.isBlank()) {
            b.header("X-Agent-Enroll-Key", enrollKey);
        }
        return send(b.build());
    }

    public Resp heartbeat(String agentId, String agentKey, Map<String, Object> body) {
        return jsonPost("/agent/heartbeat", agentId, agentKey, body, 10000);
    }

    public Resp report(String agentId, String agentKey, Map<String, Object> body) {
        return jsonPost("/agent/report", agentId, agentKey, body, 20000);
    }

    public Resp config(String agentId, String agentKey, Long version) {
        String path = "/agent/config" + (version == null || version < 0 ? "" : "?version=" + version);
        HttpRequest req = request(path, 10000).header("X-Agent-Id", agentId).header("X-Agent-Key", agentKey)
            .GET().build();
        return send(req);
    }

    public Resp probes(String agentId, String agentKey) {
        HttpRequest req = request("/agent/probes", 5000).header("X-Agent-Id", agentId)
            .header("X-Agent-Key", agentKey).GET().build();
        return send(req);
    }

    public Resp probeResult(String agentId, String agentKey, Map<String, Object> body) {
        return jsonPost("/agent/probes/result", agentId, agentKey, body, 10000);
    }

    /** W3.3：上报自定义监控结果（monitorId/version/executionId 幂等）。 */
    public Resp customResults(String agentId, String agentKey, Map<String, Object> body) {
        return jsonPost("/agent/custom-results", agentId, agentKey, body, 10000);
    }

    /** W2.7：上报数据库深度结构化快照（SQL/INI/日志/备份/作业）。 */
    public Resp deepSnapshots(String agentId, String agentKey, Map<String, Object> body) {
        return jsonPost("/agent/deep-snapshots", agentId, agentKey, body, 20000);
    }

    /** 协议 v1.2：原子领取一条本 Agent 的命令（可空 requestBody 也可带 capabilities 数组）。 */
    public Resp claimCommands(String agentId, String agentKey, Map<String, Object> body) {
        return jsonPost("/agent/commands/claim", agentId, agentKey, body == null ? Map.of() : body, 10000);
    }

    /** 协议 v1.2：回传命令结果（幂等；同一 commandId/attempt 重试安全）。 */
    public Resp commandResult(String agentId, String agentKey, String commandId, Map<String, Object> body) {
        String encoded;
        try {
            encoded = URLEncoder.encode(commandId == null ? "" : commandId, StandardCharsets.UTF_8)
                .replace("+", "%20");
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("invalid commandId", e);
        }
        return jsonPost("/agent/commands/" + encoded + "/result", agentId, agentKey, body, 10000);
    }

    // ---------------------------------------------------------------- W4.3 Agent 升级（主动出站）
    /** GET /agent/upgrades/pending：本 Agent 的 PENDING 升级任务列表。 */
    public Resp pendingUpgrades(String agentId, String agentKey) {
        HttpRequest req = request("/agent/upgrades/pending", 10000).header("X-Agent-Id", agentId)
            .header("X-Agent-Key", agentKey).GET().build();
        return send(req);
    }

    /** POST /agent/upgrades/{id}/claim：原子领取（PENDING→CLAIMED）。 */
    public Resp claimUpgrade(String agentId, String agentKey, String upgradeId) {
        return jsonPost("/agent/upgrades/" + encodePathSegment(upgradeId) + "/claim", agentId, agentKey, Map.of(), 15000);
    }

    /** POST /agent/upgrades/{id}/result：回传 SUCCEEDED/FAILED/ROLLED_BACK（重复回执幂等）。 */
    public Resp upgradeResult(String agentId, String agentKey, String upgradeId, Map<String, Object> body) {
        return jsonPost("/agent/upgrades/" + encodePathSegment(upgradeId) + "/result", agentId, agentKey, body, 15000);
    }

    /** GET 流式下载升级包到 dest；返回 HTTP 状态（2xx 成功）。调用方负责校验 sha256 后才使用。 */
    public int downloadUpgrade(String agentId, String agentKey, String upgradeId, java.nio.file.Path dest) {
        HttpRequest req = request("/agent/upgrades/" + encodePathSegment(upgradeId) + "/download", 300000)
            .header("X-Agent-Id", agentId).header("X-Agent-Key", agentKey).GET().build();
        try {
            HttpResponse<java.nio.file.Path> resp = http.send(req, HttpResponse.BodyHandlers.ofFile(dest));
            return resp.statusCode();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UnavailableException("下载被中断", e);
        } catch (Exception e) {
            throw new UnavailableException("升级包下载失败: " + e.getClass().getSimpleName(), e);
        }
    }

    private static String encodePathSegment(String s) {
        return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** W4.2：租约续期（body.attempt 必须为当前尝试）。 */
    public Resp commandLease(String agentId, String agentKey, String commandId, Map<String, Object> body) {
        return jsonPost("/agent/commands/" + encodeCommandId(commandId) + "/lease", agentId, agentKey, body, 5000);
    }

    /** W4.2：查询本 Agent 已领取且尚未确认的 CANCELLED 命令（取消下发）。 */
    public Resp cancelledCommands(String agentId, String agentKey) {
        HttpRequest req = request("/agent/commands/cancelled", 5000).header("X-Agent-Id", agentId)
            .header("X-Agent-Key", agentKey).GET().build();
        return send(req);
    }

    private static String encodeCommandId(String commandId) {
        try {
            return URLEncoder.encode(commandId == null ? "" : commandId, StandardCharsets.UTF_8)
                .replace("+", "%20");
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("invalid commandId", e);
        }
    }

    private Resp jsonPost(String path, String agentId, String agentKey, Map<String, Object> body, int timeoutMs) {
        HttpRequest req = request(path, timeoutMs)
            .header("X-Agent-Id", agentId)
            .header("X-Agent-Key", agentKey)
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json(body), StandardCharsets.UTF_8))
            .build();
        return send(req);
    }

    private HttpRequest.Builder request(String path, int timeoutMs) {
        return HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofMillis(timeoutMs));
    }

    private String json(Object body) {
        try {
            return mapper.writeValueAsString(body);
        } catch (Exception e) {
            throw new IllegalArgumentException("无法序列化请求体", e);
        }
    }

    private Resp send(HttpRequest req) {
        try {
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            JsonNode node;
            try {
                node = resp.body() == null || resp.body().isBlank() ? mapper.nullNode() : mapper.readTree(resp.body());
            } catch (Exception e) {
                node = mapper.createObjectNode().put("raw", resp.body() == null ? "" : resp.body());
            }
            return new Resp(resp.statusCode(), node);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UnavailableException("请求被中断", e);
        } catch (Exception e) {
            throw new UnavailableException("平台不可达: " + e.getClass().getSimpleName()
                + (e.getMessage() == null ? "" : " " + e.getMessage()), e);
        }
    }

    public JsonNode mapperTree(Object value) {
        return mapper.valueToTree(value);
    }

    public ObjectMapper mapper() {
        return mapper;
    }
}
