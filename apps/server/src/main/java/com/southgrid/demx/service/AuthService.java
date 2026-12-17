package com.southgrid.demx.service;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.config.CryptoService;
import com.southgrid.demx.config.DemxProperties;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

/**
 * W0-B 最小会话登录（单管理员）：账号/口令来自平台环境变量（DEMX_AUTH_USER / DEMX_AUTH_PASSWORD），
 * 由 demx.auth.enabled（DEMX_AUTH_ENABLED）开关控制；会话保存在平台内存，Cookie 为 HttpOnly + SameSite=Strict。
 * RBAC/多用户/持久会话留 W1。
 */
@Service
public class AuthService {
    public static final String COOKIE = "DEMX_SESSION";
    private static final long TTL_SECONDS = 8 * 3600L;

    private final DemxProperties props;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    public AuthService(DemxProperties props) {
        this.props = props;
    }

    private record Session(String username, long expiresAtEpochSec) {
    }

    public boolean enabled() {
        return props.getAuth().isEnabled();
    }

    public String login(String username, String password) {
        if (!enabled()) {
            return null;
        }
        String expectedUser = props.getAuth().getUsername();
        String expectedPass = props.getAuth().getPassword();
        boolean okUser = CryptoService.constantTimeEquals(username == null ? "" : username.trim(), expectedUser);
        boolean okPass = CryptoService.constantTimeEquals(password == null ? "" : password, expectedPass);
        if (!okUser || !okPass || expectedPass == null || expectedPass.isEmpty()) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "BAD_CREDENTIALS", "账号或密码错误");
        }
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        sessions.put(token, new Session(expectedUser, Instant.now().getEpochSecond() + TTL_SECONDS));
        cleanup();
        return token;
    }

    /** 返回会话用户名；无效/过期返回 null。有效会话滑动续期。 */
    public String validate(String token) {
        if (token == null || token.isEmpty()) {
            return null;
        }
        Session s = sessions.get(token);
        if (s == null) {
            return null;
        }
        long now = Instant.now().getEpochSecond();
        if (s.expiresAtEpochSec() <= now) {
            sessions.remove(token);
            return null;
        }
        sessions.put(token, new Session(s.username(), now + TTL_SECONDS));
        return s.username();
    }

    public void logout(String token) {
        if (token != null) {
            sessions.remove(token);
        }
    }

    private void cleanup() {
        long now = Instant.now().getEpochSecond();
        sessions.entrySet().removeIf(e -> e.getValue().expiresAtEpochSec() <= now);
    }
}
