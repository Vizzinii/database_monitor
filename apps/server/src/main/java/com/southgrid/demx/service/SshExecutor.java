package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.HostValidator;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.model.Models.Host;
import com.southgrid.demx.store.AgentStore;
import com.southgrid.demx.store.OpsStore;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.Key;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LongSummaryStatistics;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.channel.ChannelExec;
import org.apache.sshd.client.channel.ClientChannelEvent;
import org.apache.sshd.client.session.ClientSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * W3.4 SSH 批量执行（中心直连主机）。
 *
 * <p>使用 Apache MINA SSHD 客户端（ADR-007）；口令密文仅以 CryptoService PURPOSE_SSH_CREDENTIAL
 * 用途 AAD 保存，执行时在内存中解密，不写日志/审计/结果。首次连接以 TOFU 记录主机公钥 SHA-256
 * 指纹，后续重连必须与首次一致（防止中间人替换）；指纹不一致直接拒绝。stdout/stderr 有上限与超时。
 * 平台直连目标地址使用 HOST.INNER_IP（无则 OUTER_IP），主机名/地址经 HostValidator 校验。</p>
 */
@Service
public class SshExecutor {
    private static final Logger log = LoggerFactory.getLogger(SshExecutor.class);
    public static final int MAX_OUTPUT_CHARS = 4000;
    private static final int MAX_RAW_BYTES = 64 * 1024;

    private final AgentStore hosts;
    private final OpsStore ops;
    private final CryptoService crypto;
    private final TimeService times;

    public SshExecutor(AgentStore hosts, OpsStore ops, CryptoService crypto, TimeService times) {
        this.hosts = hosts;
        this.ops = ops;
        this.crypto = crypto;
        this.times = times;
    }

    public record SshResult(boolean ok, Integer exitCode, String stdout, String stderr, String error,
                            boolean timedOut, long elapsedMs) {
    }

    public Map<String, Object> saveCredential(long hostId, Integer port, String username, String password) {
        Host host = hosts.findHostById(hostId);
        if (host == null) {
            throw ApiException.notFound("主机不存在: " + hostId);
        }
        int p = port == null ? 22 : port;
        if (p < 1 || p > 65535) {
            throw ApiException.badRequest("SSH 端口必须在 1-65535");
        }
        if (username == null || username.isBlank() || username.length() > 128 || !username.matches("[A-Za-z0-9._\\-]+")) {
            throw ApiException.badRequest("SSH 用户名不合法");
        }
        if (password == null || password.isEmpty() || password.length() > 256) {
            throw ApiException.badRequest("SSH 口令必填且 <= 256 字符");
        }
        ops.saveHostSsh(hostId, p, username.trim(), crypto.encryptPurpose(CryptoService.PURPOSE_SSH_CREDENTIAL, password),
            times.now().withNano(0));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hostId", hostId);
        out.put("port", p);
        out.put("username", username.trim());
        out.put("hasCredential", true);
        return out;
    }

    public Map<String, Object> credentialView(long hostId) {
        Map<String, Object> c = ops.findHostSsh(hostId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hostId", hostId);
        if (c == null) {
            out.put("configured", false);
            return out;
        }
        out.put("configured", true);
        out.put("port", c.get("port"));
        out.put("username", c.get("username"));
        out.put("hostKeyFingerprint", c.get("hostKeyFingerprint"));
        out.put("updatedAt", times.iso((LocalDateTime) c.get("updatedAt")));
        return out;
    }

    public void deleteCredential(long hostId) {
        ops.deleteHostSsh(hostId);
    }

    public SshResult execute(long hostId, String command, int timeoutMs) {
        Host host = hosts.findHostById(hostId);
        if (host == null) {
            throw ApiException.notFound("主机不存在: " + hostId);
        }
        Map<String, Object> cred = ops.findHostSsh(hostId);
        if (cred == null) {
            return new SshResult(false, null, null, null, "该主机未配置 SSH 凭据", false, 0);
        }
        String address = host.innerIp() != null && !host.innerIp().isBlank() ? host.innerIp() : host.outerIp();
        if (address == null || address.isBlank()) {
            return new SshResult(false, null, null, null, "主机没有可用的内/外网 IP", false, 0);
        }
        try {
            HostValidator.require(address, "host");
        } catch (RuntimeException e) {
            return new SshResult(false, null, null, null, "主机地址不合法", false, 0);
        }
        int port = ((Number) cred.get("port")).intValue();
        String username = String.valueOf(cred.get("username"));
        String password = crypto.decryptPurpose(CryptoService.PURPOSE_SSH_CREDENTIAL, String.valueOf(cred.get("passwordEnc")));
        String expectedFp = cred.get("hostKeyFingerprint") == null ? null : String.valueOf(cred.get("hostKeyFingerprint"));
        long t0 = System.currentTimeMillis();
        SshClient client = SshClient.setUpDefaultClient();
        AtomicReference<String> seenFingerprint = new AtomicReference<>();
        client.setServerKeyVerifier((session, remoteAddress, serverKey) -> {
            String fp = fingerprint(serverKey);
            seenFingerprint.set(fp);
            return expectedFp == null || expectedFp.equalsIgnoreCase(fp);
        });
        client.start();
        try {
            long timeout = Math.max(1000, Math.min(timeoutMs, 120000));
            try (ClientSession session = client.connect(username, address, port)
                .verify(timeout, TimeUnit.MILLISECONDS).getSession()) {
                // capture fingerprint via ServerKeyVerifier is not exposed; compute from stored public key via session
                session.addPasswordIdentity(password);
                session.auth().verify(timeout, TimeUnit.MILLISECONDS);
                if (expectedFp == null && seenFingerprint.get() != null) {
                    try {
                        ops.setHostKeyFingerprint(hostId, seenFingerprint.get());
                    } catch (RuntimeException ignored) {
                    }
                }
                try (ChannelExec channel = session.createExecChannel(command)) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    ByteArrayOutputStream err = new ByteArrayOutputStream();
                    channel.setOut(out);
                    channel.setErr(err);
                    channel.open().verify(timeout, TimeUnit.MILLISECONDS);
                    var finished = channel.waitFor(EnumSet.of(ClientChannelEvent.CLOSED, ClientChannelEvent.TIMEOUT),
                        java.time.Duration.ofMillis(timeout));
                    long elapsed = System.currentTimeMillis() - t0;
                    boolean timedOut = !finished.contains(ClientChannelEvent.CLOSED);
                    Integer exit = channel.getExitStatus();
                    if (timedOut) {
                        try {
                            channel.close(true);
                        } catch (RuntimeException ignored) {
                        }
                        return new SshResult(false, exit, truncate(out), truncate(err), "SSH 命令执行超时（" + timeoutMs + "ms）",
                            true, elapsed);
                    }
                    String so = truncate(out);
                    String se = truncate(err);
                    boolean ok = exit != null && exit == 0;
                    return new SshResult(ok, exit, so, se, ok ? null : ("SSH 退出码 " + exit), false, elapsed);
                }
            }
        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - t0;
            String msg = e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
            if (msg.length() > 500) {
                msg = msg.substring(0, 500);
            }
            log.info("SSH batch hostId={} failed elapsedMs={} error={}", hostId, elapsed, msg);
            return new SshResult(false, null, null, null, "SSH 执行失败：" + msg, false, elapsed);
        } finally {
            try {
                client.stop();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static String fingerprint(PublicKey key) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(md.digest(key.getEncoded()));
        } catch (Exception e) {
            return "unavailable";
        }
    }

    private static String truncate(ByteArrayOutputStream out) {
        String s = out.toString(StandardCharsets.UTF_8);
        return s.length() <= MAX_OUTPUT_CHARS ? s : s.substring(0, MAX_OUTPUT_CHARS) + "…[truncated]";
    }
}
