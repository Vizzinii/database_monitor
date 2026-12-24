package com.southgrid.demx.service;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.InetAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.SSLParameters;
import org.springframework.stereotype.Component;

/**
 * W2.3 发送器：不引入第三方邮件库（离线构建优先），SMTP 实现最小 ESMTP/AUTH LOGIN/STARTTLS；Webhook 用 JDK HttpClient。
 * 该发送器只做网络发送，渠道配置的校验/加密/权限在 NotificationService。
 */
@Component
public class NotificationSender {
    public record SendResult(boolean ok, String error, long durationMs) {
    }

    /** 复用的 HttpClient（避免每次 Webhook 发送创建新线程池）；每次请求仍受 request timeout 约束。 */
    private final HttpClient sharedClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10)).build();

    public SendResult send(String type, Map<String, Object> cfg, String payloadJson) {
        long start = System.currentTimeMillis();
        try {
            if ("SMTP".equalsIgnoreCase(type)) {
                sendSmtp(cfg, payloadJson);
            } else if ("WEBHOOK".equalsIgnoreCase(type)) {
                sendWebhook(cfg, payloadJson);
            } else {
                throw new IllegalArgumentException("不支持的通道类型: " + type);
            }
            return new SendResult(true, null, System.currentTimeMillis() - start);
        } catch (Exception e) {
            String msg = e.getClass().getSimpleName() + ": " + (e.getMessage() == null ? "发送失败" : e.getMessage());
            msg = NotificationService.sanitizeError(msg);
            return new SendResult(false, msg.length() > 1900 ? msg.substring(0, 1900) : msg,
                System.currentTimeMillis() - start);
        }
    }

    // ------------------------------------------------------------------ SMTP

    private void sendSmtp(Map<String, Object> cfg, String payloadJson) throws Exception {
        String host = str(cfg.get("host"), "");
        int port = integer(cfg.get("port"), 25);
        assertHostAllowed(host, bool(cfg.get("allowPrivate")));
        if (host.isBlank() || port < 1 || port > 65535) {
            throw new IllegalArgumentException("SMTP host/port 配置无效");
        }
        String tls = str(cfg.get("tls"), "NONE").trim().toUpperCase(Locale.ROOT);
        String username = str(cfg.get("username"), "");
        String password = str(cfg.get("password"), "");
        String from = str(cfg.get("from"), username);
        if (from.isBlank() || !validMailbox(from)) {
            throw new IllegalArgumentException("SMTP from 必填");
        }
        List<String> recipients = stringList(cfg.get("recipients"));
        if (recipients.isEmpty()) {
            throw new IllegalArgumentException("SMTP recipients 至少一个");
        }
        for (String rcpt : recipients) {
            if (!validMailbox(rcpt)) {
                throw new IllegalArgumentException("SMTP 收件人格式非法");
            }
        }
        int timeoutMs = Math.max(1, Math.min(60, integer(cfg.get("timeoutSec"), 10))) * 1000;
        Socket socket = openSocket(host, port, timeoutMs, "SSL".equals(tls));
        try {
            SmtpIo io = new SmtpIo(socket);
            expect(io.read(), 220);
            expect(io.command("EHLO demx.local"), 250);
            if ("STARTTLS".equals(tls)) {
                expect(io.command("STARTTLS"), 220);
                SSLSocket ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
                    .createSocket(socket, host, port, true);
                verifyHostname(ssl);
                ssl.startHandshake();
                socket = ssl;
                io = new SmtpIo(socket);
                expect(io.command("EHLO demx.local"), 250);
            }
            if (!username.isBlank()) {
                expect(io.command("AUTH LOGIN"), 334);
                expect(io.command(Base64.getEncoder().encodeToString(username.getBytes(StandardCharsets.UTF_8))), 334);
                expect(io.command(Base64.getEncoder().encodeToString(password.getBytes(StandardCharsets.UTF_8))), 235);
            }
            expect(io.command("MAIL FROM:<" + from + ">"), 250);
            for (String rcpt : recipients) {
                expect(io.command("RCPT TO:<" + rcpt + ">"), 250, 251);
            }
            expect(io.command("DATA"), 354);
            String subject = "=?UTF-8?B?" + Base64.getEncoder().encodeToString(
                ("南网数据库监控平台软件 告警通知 " + str(cfg.get("subjectPrefix"), "")).trim().getBytes(StandardCharsets.UTF_8))
                + "?=";
            StringBuilder data = new StringBuilder();
            data.append("From: <").append(from).append(">\r\n");
            data.append("To: ").append(String.join(", ", recipients)).append("\r\n");
            data.append("Subject: ").append(subject).append("\r\n");
            data.append("MIME-Version: 1.0\r\n");
            data.append("Content-Type: text/plain; charset=UTF-8\r\n");
            data.append("Content-Transfer-Encoding: 8bit\r\n\r\n");
            data.append(payloadJson).append("\r\n");
            // DATA 的透明性：以 "." 开头的行需要双写；正常结束为 CRLF . CRLF
            for (String line : data.toString().replace("\r\n", "\n").split("\n", -1)) {
                if (line.startsWith(".")) {
                    io.out.write(".");
                }
                io.out.write(line);
                io.out.write("\r\n");
            }
            io.out.write(".\r\n");
            io.out.flush();
            expect(io.read(), 250);
            try {
                io.command("QUIT");
            } catch (RuntimeException ignored) {
                // 服务已接受 DATA；QUIT 失败不影响成功判定
            }
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static Socket openSocket(String host, int port, int timeoutMs, boolean ssl) throws IOException {
        if (ssl) {
            Socket s = SSLSocketFactory.getDefault().createSocket();
            s.connect(new InetSocketAddress(host, port), timeoutMs);
            s.setSoTimeout(timeoutMs);
            verifyHostname((SSLSocket) s);
            ((SSLSocket) s).startHandshake();
            return s;
        }
        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), timeoutMs);
        s.setSoTimeout(timeoutMs);
        return s;
    }

    /** W2 审批整改 P0-4：SMTP TLS（SSL/STARTTLS）使用 HTTPS 的端点识别算法校验证书主机名。 */
    private static void verifyHostname(SSLSocket ssl) {
        SSLParameters params = ssl.getSSLParameters();
        params.setEndpointIdentificationAlgorithm("HTTPS");
        ssl.setSSLParameters(params);
    }

    /** 严格邮箱地址：单行、不含空白/尖括号/控制字符，长度 ≤ 320；用于 MAIL FROM/RCPT TO/头字段。 */
    static boolean validMailbox(String s) {
        if (s == null || s.length() > 320) {
            return false;
        }
        if (s.indexOf('\r') >= 0 || s.indexOf('\n') >= 0 || s.indexOf('<') >= 0 || s.indexOf('>') >= 0) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c == 0x7f) {
                return false;
            }
        }
        return s.matches("[A-Za-z0-9.!#$%&'*+/=?^_`{|}~-]+@[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"
            + "(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)+");
    }

    /**
     * W2 审批整改 P0-4：SSRF 目标校验（保存时 + 每次发送前都调用，防 DNS Rebinding）。
     * allowPrivate=false 时拒绝 loopback/私网/link-local/CGNAT/ULA/组播/未指定地址。
     */
    public static void assertHostAllowed(String host, boolean allowPrivate) {
        if (allowPrivate) {
            return;
        }
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("通知目标主机为空");
        }
        try {
            for (InetAddress a : InetAddress.getAllByName(host)) {
                if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress()
                    || a.isSiteLocalAddress() || a.isMulticastAddress() || isUniqueLocal(a) || isCgnat(a)
                    || isReservedForSsrf(a)) {
                    throw new IllegalArgumentException("SSRF_GUARD: 目标主机属于本机/内网地址；如确认为受信任内网通知目标，"
                        + "请在渠道配置显式开启 allowPrivate");
                }
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalArgumentException("无法解析通知目标主机: " + host);
        }
    }

    private static boolean isUniqueLocal(InetAddress a) {
        byte[] b = a.getAddress();
        return b.length == 16 && (b[0] & 0xfe) == 0xfc;
    }

    private static boolean isCgnat(InetAddress a) {
        byte[] b = a.getAddress();
        return b.length == 4 && (b[0] & 0xff) == 100 && (b[1] & 0xc0) == 64;
    }

    /**
     * R3.4 / P1-11：补齐 SSRF 保留网段（按字节位运算判断）：0.0.0.0/8、198.18.0.0/15、240.0.0.0/4、
     * IPv4-compatible ::/96、IPv4-translated ::ffff:0:0:0/96、NAT64 64:ff9b::/96。
     */
    static boolean isReservedForSsrf(InetAddress a) {
        byte[] b = a.getAddress();
        if (b.length == 4) {
            int b0 = b[0] & 0xff;
            int b1 = b[1] & 0xff;
            if (b0 == 0) {
                return true; // 0.0.0.0/8（isAnyLocalAddress 只覆盖 0.0.0.0）
            }
            if (b0 == 198 && (b1 & 0xfe) == 18) {
                return true; // 198.18.0.0/15 基准测试网段
            }
            if ((b0 & 0xf0) == 240) {
                return true; // 240.0.0.0/4 保留 + 广播
            }
            return false;
        }
        if (b.length != 16) {
            return false;
        }
        boolean first12Zero = true;
        for (int i = 0; i < 12; i++) {
            if (b[i] != 0) {
                first12Zero = false;
                break;
            }
        }
        if (first12Zero) {
            return true; // IPv4-compatible ::/96（:: 与 ::1 已由 isAnyLocalAddress/isLoopbackAddress 覆盖）
        }
        if (b[0] == 0 && b[1] == 0 && b[2] == 0 && b[3] == 0 && b[4] == 0 && b[5] == 0 && b[6] == 0
            && b[7] == 0 && (b[8] & 0xff) == 0xff && (b[9] & 0xff) == 0xff && b[10] == 0 && b[11] == 0) {
            return true; // IPv4-translated ::ffff:0:0:0/96（IPv4-mapped 由 JDK 归一化为 Inet4Address）
        }
        // NAT64 64:ff9b::/96
        if ((b[0] & 0xff) == 0x00 && (b[1] & 0xff) == 0x64 && (b[2] & 0xff) == 0xff && (b[3] & 0xff) == 0x9b) {
            boolean restZero = true;
            for (int i = 4; i < 12; i++) {
                if (b[i] != 0) {
                    restZero = false;
                    break;
                }
            }
            if (restZero) {
                return true;
            }
        }
        return false;
    }

    private static boolean bool(Object v) {
        return v instanceof Boolean b ? b : (v != null && "true".equalsIgnoreCase(String.valueOf(v)));
    }

    private static final class SmtpIo {
        final BufferedReader in;
        final BufferedWriter out;
        SmtpIo(Socket socket) throws IOException {
            in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));
            out = new BufferedWriter(new OutputStreamWriter(socket.getOutputStream(), StandardCharsets.UTF_8));
        }
        String read() throws IOException {
            StringBuilder sb = new StringBuilder();
            String line;
            while ((line = in.readLine()) != null) {
                sb.append(line).append('\n');
                if (line.length() < 4 || line.charAt(3) != '-') {
                    break;
                }
            }
            if (line == null) {
                throw new IOException("SMTP 连接在响应前关闭");
            }
            return sb.toString();
        }
        String command(String cmd) throws IOException {
            out.write(cmd);
            out.write("\r\n");
            out.flush();
            return read();
        }
    }

    private static void expect(String response, int... codes) {
        if (response == null || response.length() < 3) {
            throw new IllegalStateException("SMTP 响应为空");
        }
        int code;
        try {
            code = Integer.parseInt(response.substring(0, 3));
        } catch (NumberFormatException e) {
            throw new IllegalStateException("SMTP 响应格式异常");
        }
        for (int c : codes) {
            if (c == code) {
                return;
            }
        }
        throw new IllegalStateException("SMTP 响应 " + code + "（期望 " + codes[0] + "）: "
            + response.replace('\n', ' ').trim());
    }

    // ------------------------------------------------------------------ Webhook

    private void sendWebhook(Map<String, Object> cfg, String payloadJson) throws Exception {
        String url = str(cfg.get("url"), "");
        URI uri = URI.create(url);
        assertHostAllowed(uri.getHost(), bool(cfg.get("allowPrivate")));
        if (uri.getScheme() == null || !(uri.getScheme().equalsIgnoreCase("http")
            || uri.getScheme().equalsIgnoreCase("https"))) {
            throw new IllegalArgumentException("Webhook URL 必须为 http 或 https");
        }
        String method = str(cfg.get("method"), "POST").trim().toUpperCase(Locale.ROOT);
        if (!List.of("POST", "PUT", "PATCH").contains(method)) {
            throw new IllegalArgumentException("Webhook method 必须为 POST/PUT/PATCH");
        }
        int timeoutSec = Math.max(1, Math.min(60, integer(cfg.get("timeoutSec"), 10)));
        HttpClient client = sharedClient;
        HttpRequest.Builder b = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(timeoutSec));
        boolean hasCt = false;
        Object h = cfg.get("headers");
        if (h instanceof Map<?, ?> hm) {
            for (Map.Entry<?, ?> e : hm.entrySet()) {
                String k = String.valueOf(e.getKey());
                String lower = k.toLowerCase(Locale.ROOT);
                if (lower.equals("host") || lower.equals("content-length") || lower.equals("connection")
                    || lower.equals("transfer-encoding") || lower.equals("upgrade")) {
                    continue;
                }
                if (lower.equals("content-type")) {
                    hasCt = true;
                }
                b.header(k, String.valueOf(e.getValue()));
            }
        }
        if (!hasCt) {
            b.header("Content-Type", "application/json");
        }
        String secret = str(cfg.get("secret"), "");
        if (!secret.isBlank()) {
            b.header("X-DEMX-Signature", "sha256=" + hmacSha256Hex(secret, payloadJson));
        }
        b.method(method, HttpRequest.BodyPublishers.ofString(payloadJson == null ? "" : payloadJson,
            StandardCharsets.UTF_8));
        // R3.4 / P1-11：不再把任意大小的响应体整段读进堆（原 ofString 无上限）。最多读 8192 字节即关闭流。
        HttpResponse<InputStream> resp = client.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        int status = resp.statusCode();
        String body = "";
        try (InputStream in = resp.body()) {
            if (in != null) {
                byte[] buf = in.readNBytes(8192);
                if (status < 200 || status >= 300) {
                    body = new String(buf, StandardCharsets.UTF_8);
                    if (body.length() > 200) {
                        body = body.substring(0, 200);
                    }
                }
            }
        }
        if (status < 200 || status >= 300) {
            throw new IllegalStateException("Webhook 返回 HTTP " + status + " " + body);
        }
    }

    private static String hmacSha256Hex(String secret, String body) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] out = mac.doFinal((body == null ? "" : body).getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(out.length * 2);
            for (byte x : out) {
                sb.append(Character.forDigit((x >> 4) & 0xf, 16)).append(Character.forDigit(x & 0xf, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("Webhook 签名失败", e);
        }
    }

    // ------------------------------------------------------------------ config helpers

    private static String str(Object v, String fallback) {
        return v == null ? fallback : String.valueOf(v).trim();
    }

    private static int integer(Object v, int fallback) {
        if (v instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (Exception e) {
            return fallback;
        }
    }

    private static List<String> stringList(Object v) {
        List<String> out = new ArrayList<>();
        if (v instanceof Iterable<?> it) {
            for (Object x : it) {
                if (x != null && !String.valueOf(x).isBlank()) {
                    out.add(String.valueOf(x).trim());
                }
            }
        } else if (v != null) {
            for (String s : String.valueOf(v).split("[,;\n]")) {
                if (!s.isBlank()) {
                    out.add(s.trim());
                }
            }
        }
        return out;
    }
}