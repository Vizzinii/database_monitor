package com.southgrid.demx.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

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
        this.baseUrl = baseUrl;
        this.http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .version(HttpClient.Version.HTTP_1_1)
            .build();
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
