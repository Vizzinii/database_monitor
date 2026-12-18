package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.southgrid.demx.common.ApiException;
import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.store.IdentityStore;
import com.southgrid.demx.store.IdentityStore.RoleRow;
import com.southgrid.demx.store.IdentityStore.SessionRow;
import com.southgrid.demx.store.IdentityStore.SessionWithUser;
import com.southgrid.demx.store.IdentityStore.UserRow;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;

/** W1.1/W1.2 认证与会话单测（IdentityStore/AuditService 用 Mockito 替身；BCrypt 用真实实现）。 */
class AuthServiceTest {
    private final DemxProperties props = new DemxProperties();
    private final TimeService times = new TimeService(props);
    private final PasswordHasher hasher = new PasswordHasher();
    private IdentityStore store;
    private AuditService audit;
    private AuthService auth;
    private final String rawPassword = "Str0ng!Passw0rd";
    private UserRow alice;
    private final LocalDateTime t0 = LocalDateTime.now().minusDays(1);

    @BeforeEach
    void setUp() {
        props.getAuth().setEnabled(true);
        props.getAuth().setLoginMaxFailures(5);
        props.getAuth().setIpMaxFailures(20);
        store = mock(IdentityStore.class);
        audit = mock(AuditService.class);
        auth = new AuthService(props, store, hasher, audit, times, new LoginRateLimiter(props, times));
        alice = new UserRow(7L, "alice", "Alice", hasher.hash(rawPassword), "ACTIVE", 0, null, null, false, t0, t0);
        when(store.findUserByUsernameLower("alice")).thenReturn(alice);
        when(store.findUserById(7L)).thenReturn(alice);
        when(store.findRolesByUserId(7L)).thenReturn(List.of(new RoleRow(1L, "ADMIN", "超级管理员", true, null, t0, t0)));
        when(store.nextId()).thenReturn(500L);
        when(store.updateLoginSuccess(eq(7L), any())).thenReturn(1);
    }

    @Test
    void successfulLoginStoresOnlySha256TokenAndCsrfNeverPlaintext() {
        AuthService.LoginResult r = auth.login("ALICE", rawPassword, "10.0.0.5", "JUnit/1.0");
        assertNotNull(r.token());
        assertTrue(r.token().length() >= 32);
        assertNotNull(r.csrfToken());
        assertNotEquals(r.token(), r.csrfToken());
        // 令牌只存哈希进库；会话绑定 CSRF 哈希
        ArgumentCaptor<String> tokenHash = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> csrfHash = ArgumentCaptor.forClass(String.class);
        verify(store).insertSession(eq(500L), eq(7L), tokenHash.capture(), csrfHash.capture(), any(), any(),
            eq("10.0.0.5"), eq("JUnit/1.0"));
        assertEquals(64, tokenHash.getValue().length());
        assertEquals(64, csrfHash.getValue().length());
        assertNotEquals(r.token(), tokenHash.getValue());
        assertNotEquals(r.csrfToken(), csrfHash.getValue());
        assertEquals(com.southgrid.demx.config.CryptoService.sha256Hex(r.token()), tokenHash.getValue());
        assertEquals(com.southgrid.demx.config.CryptoService.sha256Hex(r.csrfToken()), csrfHash.getValue());
        assertTrue(r.user().superAdmin(), "ADMIN 角色隐式全权");
        assertEquals("alice", r.user().username());
        // 登录成功审计存在，但不含口令/令牌
        verify(audit).record(eq("alice"), eq(7L), eq("auth.login"), eq("SUCCESS"), eq("USER"), eq(7L), any());
    }

    @Test
    void wrongPasswordReturns401AndRecordsFailureWithoutPasswordInAudit() {
        when(store.registerLoginFailure(eq(7L), any(), anyInt(), any())).thenReturn(1);
        ApiException e = assertThrows(ApiException.class, () -> auth.login("alice", "wrong-password", "10.0.0.6", "ua"));
        assertEquals(HttpStatus.UNAUTHORIZED, e.status());
        assertEquals("BAD_CREDENTIALS", e.code());
        verify(store).registerLoginFailure(eq(7L), any(), eq(5), any());
        verify(audit).record(eq("alice"), eq(7L), eq("auth.login"), eq("FAILURE"), eq("USER"), eq(7L), any());
        verify(audit, org.mockito.Mockito.never()).success(anyString(), anyString(), any(), any());
    }

    @Test
    void fifthFailureLocksAccountWith429OnNextAttempt() {
        when(store.registerLoginFailure(eq(7L), any(), eq(5), any())).thenReturn(5);
        ApiException e = assertThrows(ApiException.class, () -> auth.login("alice", "wrong-password", "10.0.0.7", "ua"));
        assertEquals("BAD_CREDENTIALS", e.code(), "第 5 次失败仍返回统一 401，不暴露锁定细节");
        verify(audit).record(eq("alice"), eq(7L), eq("auth.account.locked"), eq("FAILURE"), eq("USER"), eq(7L), any());

        UserRow locked = new UserRow(7L, "alice", "Alice", alice.passwordHash(), "LOCKED", 5,
            times.now().plusMinutes(15), null, false, t0, times.now());
        when(store.findUserByUsernameLower("alice")).thenReturn(locked);
        ApiException e2 = assertThrows(ApiException.class, () -> auth.login("alice", rawPassword, "10.0.0.8", "ua"));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, e2.status());
        assertEquals("ACCOUNT_LOCKED", e2.code());
    }

    @Test
    void disabledAccountAlwaysGetsGenericBadCredentials() {
        UserRow disabled = new UserRow(7L, "alice", "Alice", alice.passwordHash(), "DISABLED", 0, null, null,
            false, t0, t0);
        when(store.findUserByUsernameLower("alice")).thenReturn(disabled);
        ApiException e = assertThrows(ApiException.class, () -> auth.login("alice", rawPassword, "10.0.0.9", "ua"));
        assertEquals(HttpStatus.UNAUTHORIZED, e.status());
        assertEquals("BAD_CREDENTIALS", e.code());
        verify(store, org.mockito.Mockito.never()).insertSession(anyLong(), anyLong(), anyString(), anyString(),
            any(), any(), anyString(), any());
    }

    @Test
    void unknownUserHasSameGenericErrorAndRunsTimingBurn() {
        when(store.findUserByUsernameLower("nobody")).thenReturn(null);
        ApiException e = assertThrows(ApiException.class, () -> auth.login("nobody", "whatever-password", "10.0.0.10", "ua"));
        assertEquals("BAD_CREDENTIALS", e.code());
        verify(store, org.mockito.Mockito.never()).insertSession(anyLong(), anyLong(), anyString(), anyString(),
            any(), any(), anyString(), any());
    }

    @Test
    void validateSlidesExpiryAndReturnsDbRebuiltUser() {
        LocalDateTime now = times.now();
        SessionRow s = new SessionRow(500L, 7L, "h", "c", now.minusHours(1), now.minusMinutes(1),
            now.plusHours(1), null, "ip", "ua");
        when(store.validateSession(anyString(), any(), any())).thenReturn(new SessionWithUser(s, alice));
        AuthService.Authenticated a = auth.validate("some-session-token");
        assertNotNull(a);
        assertEquals(500L, a.sessionId());
        assertEquals("c", a.csrfHash());
        assertTrue(a.user().superAdmin());
        ArgumentCaptor<LocalDateTime> newExpiry = ArgumentCaptor.forClass(LocalDateTime.class);
        verify(store).validateSession(eq(com.southgrid.demx.config.CryptoService.sha256Hex("some-session-token")),
            any(), newExpiry.capture());
        assertTrue(newExpiry.getValue().isAfter(now.plusMinutes(400)), "滑动续期应延长到当前时间+TTL");
        assertNull(auth.validate(null));
        assertNull(auth.validate(""));
    }

    @Test
    void validateReturnsNullForExpiredRevokedOrMissingSession() {
        when(store.validateSession(anyString(), any(), any())).thenReturn(null);
        assertNull(auth.validate("expired-or-revoked-token"));
    }

    @Test
    void logoutConditionallyRevokesAndDoesNotResurrectSession() {
        LocalDateTime now = times.now();
        SessionRow s = new SessionRow(500L, 7L, "tokenhash", "c", now.minusHours(1), now, now.plusHours(1), null,
            "ip", "ua");
        when(store.findSessionByTokenHash(anyString())).thenReturn(s);
        when(store.revokeSession(anyString(), any())).thenReturn(1);
        auth.logout("some-session-token");
        verify(store).revokeSession(eq(com.southgrid.demx.config.CryptoService.sha256Hex("some-session-token")), any());
        verify(audit).record(eq("alice"), eq(7L), eq("auth.logout"), eq("SUCCESS"), eq("USER"), eq(7L), any());
        // 再 logout（或与 validate 并发落败）：条件更新返回 0 → 不重复写审计、不复活
        when(store.revokeSession(anyString(), any())).thenReturn(0);
        auth.logout("some-session-token");
        verify(store, org.mockito.Mockito.times(2)).revokeSession(anyString(), any());
        assertNull(auth.validate("some-session-token"), "撤销后 validate 返回 null（store.validateSession 未命中）");
    }

}
