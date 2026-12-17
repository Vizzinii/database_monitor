package com.southgrid.demx.web;

import com.southgrid.demx.service.AuthService;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 最小登录会话端点（/api/auth/*，白名单）。 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final AuthService auth;

    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    public static String tokenFrom(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie c : cookies) {
                if (AuthService.COOKIE.equals(c.getName())) {
                    return c.getValue();
                }
            }
        }
        return null;
    }

    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> login(@RequestBody(required = false) Map<String, String> body,
                                                     HttpServletRequest request) {
        String username = body == null ? null : body.get("username");
        String password = body == null ? null : body.get("password");
        Map<String, Object> resp = new LinkedHashMap<>();
        if (!auth.enabled()) {
            resp.put("authenticated", true);
            resp.put("authEnabled", false);
            resp.put("username", "admin");
            return ResponseEntity.ok(resp);
        }
        String token = auth.login(username, password);
        ResponseCookie cookie = ResponseCookie.from(AuthService.COOKIE, token).httpOnly(true).secure(false)
            .sameSite("Strict").path("/").maxAge(Duration.ofHours(8)).build();
        resp.put("authenticated", true);
        resp.put("authEnabled", true);
        resp.put("username", username == null ? null : username.trim());
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie.toString()).body(resp);
    }

    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logout(HttpServletRequest request) {
        auth.logout(tokenFrom(request));
        ResponseCookie cookie = ResponseCookie.from(AuthService.COOKIE, "").httpOnly(true).secure(false)
            .sameSite("Strict").path("/").maxAge(0).build();
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie.toString()).body(resp);
    }

    @GetMapping("/me")
    public Map<String, Object> me(HttpServletRequest request) {
        Map<String, Object> resp = new LinkedHashMap<>();
        boolean enabled = auth.enabled();
        resp.put("authEnabled", enabled);
        if (!enabled) {
            resp.put("authenticated", true);
            resp.put("username", "admin");
        } else {
            String user = auth.validate(tokenFrom(request));
            resp.put("authenticated", user != null);
            resp.put("username", user);
        }
        return resp;
    }
}
