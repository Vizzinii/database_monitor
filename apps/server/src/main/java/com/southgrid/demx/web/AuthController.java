package com.southgrid.demx.web;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.model.IdentityDtos.ChangePasswordRequest;
import com.southgrid.demx.model.IdentityDtos.LoginRequest;
import com.southgrid.demx.service.AuditService;
import com.southgrid.demx.service.AuthContext;
import com.southgrid.demx.service.AuthService;
import com.southgrid.demx.service.PermissionCatalog;
import com.southgrid.demx.service.PermissionService;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * W1 认证会话端点（/api/auth/*）。
 *
 * <p>登录成功同时下发 HttpOnly 的 DEMX_SESSION 与非 HttpOnly 的 DEMX_CSRF（供前端读取后放入
 * X-CSRF-Token 头）；响应体返回当前用户字段、权限点、角色与 csrfToken。任何响应都不含口令/哈希。
 * 登录失败、锁定/节流、退出、改密由 {@link AuthService}/{@link AuditService} 审计。</p>
 */
@RestController
@RequestMapping("/api/auth")
public class AuthController {
    private final AuthService auth;
    private final AuditService audit;

    public AuthController(AuthService auth, AuditService audit) {
        this.auth = auth;
        this.audit = audit;
    }

    public static String tokenFrom(HttpServletRequest request) {
        return AuthFilter.cookieValue(request, AuthService.COOKIE);
    }

    private static boolean secure(HttpServletRequest request) {
        if (request.isSecure()) {
            return true;
        }
        String fwd = request.getHeader("X-Forwarded-Proto");
        return fwd != null && "https".equalsIgnoreCase(fwd.trim());
    }

    private static ResponseCookie cookie(String name, String value, boolean httpOnly, boolean secure, long maxAgeSec) {
        return ResponseCookie.from(name, value).httpOnly(httpOnly).secure(secure).sameSite("Strict").path("/")
            .maxAge(Duration.ofSeconds(Math.max(0, maxAgeSec))).build();
    }

    private Map<String, Object> userFields(PermissionService.CurrentUser u, String csrfToken) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("authenticated", true);
        resp.put("authEnabled", true);
        resp.put("userId", u.id());
        resp.put("username", u.username());
        resp.put("displayName", u.displayName());
        resp.put("roles", u.roles());
        resp.put("roleRefs", auth.roleRefs(u));
        resp.put("permissions", u.permissions());
        resp.put("superAdmin", u.superAdmin());
        resp.put("mustChangePassword", u.mustChangePassword());
        resp.put("csrfToken", csrfToken);
        return resp;
    }

    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> login(@RequestBody(required = false) LoginRequest body,
                                                     HttpServletRequest request) {
        if (!auth.enabled()) {
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("authenticated", true);
            resp.put("authEnabled", false);
            resp.put("userId", 0);
            resp.put("username", "admin");
            resp.put("displayName", "管理员");
            resp.put("roles", List.of(PermissionCatalog.ROLE_ADMIN));
            resp.put("permissions", PermissionCatalog.allCodes());
            resp.put("superAdmin", true);
            resp.put("mustChangePassword", false);
            resp.put("csrfToken", null);
            return ResponseEntity.ok(resp);
        }
        String username = body == null ? null : body.username();
        String password = body == null ? null : body.password();
        AuthService.LoginResult result = auth.login(username, password, clientIp(request), request.getHeader("User-Agent"));
        boolean sec = secure(request);
        long maxAge = auth.sessionTtlMinutes() * 60L;
        ResponseCookie session = cookie(AuthService.COOKIE, result.token(), true, sec, maxAge);
        ResponseCookie csrf = cookie(AuthService.CSRF_COOKIE, result.csrfToken(), false, sec, maxAge);
        Map<String, Object> resp = userFields(result.user(), result.csrfToken());
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, session.toString())
            .header(HttpHeaders.SET_COOKIE, csrf.toString()).body(resp);
    }

    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logout(HttpServletRequest request) {
        auth.logout(tokenFrom(request));
        boolean sec = secure(request);
        ResponseCookie session = cookie(AuthService.COOKIE, "", true, sec, 0);
        ResponseCookie csrf = cookie(AuthService.CSRF_COOKIE, "", false, sec, 0);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("ok", true);
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, session.toString())
            .header(HttpHeaders.SET_COOKIE, csrf.toString()).body(resp);
    }

    @GetMapping("/me")
    public ResponseEntity<Map<String, Object>> me(HttpServletRequest request) {
        Map<String, Object> resp = new LinkedHashMap<>();
        boolean enabled = auth.enabled();
        resp.put("authEnabled", enabled);
        if (!enabled) {
            resp.put("authenticated", true);
            resp.put("userId", 0);
            resp.put("username", "admin");
            resp.put("displayName", "管理员");
            resp.put("roles", List.of(PermissionCatalog.ROLE_ADMIN));
            resp.put("permissions", PermissionCatalog.allCodes());
            resp.put("superAdmin", true);
            resp.put("mustChangePassword", false);
            resp.put("csrfToken", null);
            return ResponseEntity.ok(resp);
        }
        AuthContext.Session ctx = AuthContext.get();
        if (ctx == null || ctx.user() == null) {
            resp.put("authenticated", false);
            return ResponseEntity.ok(resp);
        }
        // 以 Cookie 中的 CSRF 为准；若缺失/不匹配会话绑定值则轮换新值并下发新的 Cookie。
        String cookieCsrf = AuthFilter.cookieValue(request, AuthService.CSRF_COOKIE);
        String effective = auth.ensureCsrf(ctx.sessionId(), ctx.csrfHash(), cookieCsrf);
        if (effective == null) {
            resp.put("authenticated", false);
            return ResponseEntity.ok(resp);
        }
        Map<String, Object> fields = userFields(ctx.user(), effective);
        ResponseEntity.BodyBuilder builder = ResponseEntity.ok();
        if (!effective.equals(cookieCsrf)) {
            builder.header(HttpHeaders.SET_COOKIE, cookie(AuthService.CSRF_COOKIE, effective, false, secure(request),
                auth.sessionTtlMinutes() * 60L).toString());
        }
        return builder.body(fields);
    }

    @PostMapping("/change-password")
    public ResponseEntity<Map<String, Object>> changePassword(@RequestBody(required = false) ChangePasswordRequest body,
                                                               HttpServletRequest request) {
        if (!auth.enabled()) {
            throw ApiException.badRequest("AUTH_DISABLED", "认证已显式关闭，无需修改密码");
        }
        AuthContext.Session ctx = AuthContext.get();
        if (ctx == null || ctx.user() == null) {
            throw ApiException.unauthorized("未登录或会话已过期，请重新登录");
        }
        auth.changePassword(ctx.user().id(), body == null ? null : body.currentPassword(),
            body == null ? null : body.newPassword());
        boolean sec = secure(request);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("changed", true);
        resp.put("reloginRequired", true);
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie(AuthService.COOKIE, "", true, sec, 0).toString())
            .header(HttpHeaders.SET_COOKIE, cookie(AuthService.CSRF_COOKIE, "", false, sec, 0).toString()).body(resp);
    }

    private static String clientIp(HttpServletRequest request) {
        String fwd = request.getHeader("X-Forwarded-For");
        if (fwd != null && !fwd.isBlank()) {
            int comma = fwd.indexOf(',');
            String first = (comma > 0 ? fwd.substring(0, comma) : fwd).trim();
            if (first.length() <= 64 && first.matches("[0-9A-Fa-f:.]+")) {
                return first;
            }
        }
        return request.getRemoteAddr();
    }
}
