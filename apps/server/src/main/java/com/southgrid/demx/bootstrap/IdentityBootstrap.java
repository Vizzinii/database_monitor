package com.southgrid.demx.bootstrap;

import com.southgrid.demx.common.TimeService;
import com.southgrid.demx.config.DemxProperties;
import com.southgrid.demx.service.AuditService;
import com.southgrid.demx.service.PasswordHasher;
import com.southgrid.demx.store.IdentityStore;
import com.southgrid.demx.store.IdentityStore.RoleRow;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * W1.1 引导管理员（仅空库一次性创建）。
 *
 * <p>规则（contract §3）：启动时仅当 USER_ACCOUNT 为空，才用 DEMX_AUTH_USER / DEMX_AUTH_PASSWORD
 * 创建管理员：BCrypt 哈希（不存明文）、MUST_CHANGE_PASSWORD=1、赋 ADMIN 角色；此后登录只查库。
 * 空库且未给引导口令时抛出异常拒绝启动——绝不使用固定默认口令。DEMX_AUTH_USER 默认 admin，
 * DEMX_AUTH_PASSWORD 默认空（因此新空库必须显式提供口令）。</p>
 *
 * <p>引导口令允许弱于常规策略（contract 允许“可先弱”），但首次登录强制改密；仍禁止为空或超过
 * 128 字符。引导账号的显示名为用户名。</p>
 */
@Component
public class IdentityBootstrap implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(IdentityBootstrap.class);

    private final IdentityStore store;
    private final PasswordHasher hasher;
    private final DemxProperties props;
    private final AuditService audit;
    private final TimeService times;
    private final TransactionTemplate tx;

    public IdentityBootstrap(IdentityStore store, PasswordHasher hasher, DemxProperties props, AuditService audit,
                             TimeService times, TransactionTemplate tx) {
        this.store = store;
        this.hasher = hasher;
        this.props = props;
        this.audit = audit;
        this.times = times;
        this.tx = tx;
    }

    @Override
    public void run(ApplicationArguments args) {
        bootstrapIfNeeded();
    }

    /**
     * 空库时创建引导管理员；返回新创建的用户数（0 或 1）。
     *
     * @throws IllegalStateException 空库且缺引导口令（拒绝启动）
     */
    public int bootstrapIfNeeded() {
        if (store.countUsers() > 0) {
            return 0;
        }
        String username = props.getAuth().getUsername();
        String password = props.getAuth().getPassword();
        if (username == null || username.isBlank()) {
            throw new IllegalStateException(
                "USER_ACCOUNT 为空且未配置引导管理员用户名（DEMX_AUTH_USER）：拒绝启动，绝不使用固定默认口令");
        }
        String name = username.trim();
        validateBootstrapUsername(name);
        if (password == null || password.isEmpty()) {
            throw new IllegalStateException(
                "USER_ACCOUNT 为空且未提供引导管理员口令（DEMX_AUTH_PASSWORD）：拒绝启动，绝不使用固定默认口令");
        }
        try {
            PasswordHasher.validateBootstrapPassword(password);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("引导管理员口令不合法：" + e.getMessage(), e);
        }
        RoleRow adminRole = store.findRoleByCode("ADMIN");
        if (adminRole == null) {
            throw new IllegalStateException("内置 ADMIN 角色不存在（迁移 V004 未执行？）：无法创建引导管理员");
        }
        LocalDateTime now = times.now().truncatedTo(ChronoUnit.MILLIS);
        String hash = hasher.hash(password);
        String lower = name.toLowerCase(Locale.ROOT);
        long[] createdId = {-1L};
        try {
            tx.executeWithoutResult(status -> {
                if (store.countUsers() > 0) {
                    return;
                }
                long id = store.nextId();
                store.insertUser(id, name, lower, name, hash, "ACTIVE", true, now);
                store.replaceUserRoles(id, List.of(adminRole.id()), now);
                createdId[0] = id;
            });
        } catch (RuntimeException e) {
            // 多实例同时启动并发引导：唯一索引冲突时若已有账号则视为已由其他实例创建
            if (store.countUsers() > 0) {
                log.warn("bootstrap admin was created concurrently by another instance; continuing");
                return 0;
            }
            throw new IllegalStateException("创建引导管理员失败：" + e.getMessage(), e);
        }
        if (createdId[0] < 0) {
            return 0;
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("username", name);
        detail.put("mustChangePassword", true);
        detail.put("roles", List.of("ADMIN"));
        // 仅在创建成功（事务提交）后写审计；审计详情绝不含口令/哈希
        audit.record(name, createdId[0], "identity.bootstrap", "SUCCESS", "USER", createdId[0], detail);
        boolean meetsPolicy;
        try {
            PasswordHasher.validatePolicy(password, name);
            meetsPolicy = true;
        } catch (IllegalArgumentException e) {
            meetsPolicy = false;
        }
        log.info("bootstrap admin created username={} mustChangePassword=true meetsPasswordPolicy={}",
            name, meetsPolicy);
        return 1;
    }

    private static void validateBootstrapUsername(String name) {
        if (name.length() > 64) {
            throw new IllegalStateException("引导管理员用户名不能超过 64 字符");
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (Character.isWhitespace(c) || c < 0x20 || c == 0x7f) {
                throw new IllegalStateException("引导管理员用户名不能包含空白或控制字符");
            }
        }
    }
}
