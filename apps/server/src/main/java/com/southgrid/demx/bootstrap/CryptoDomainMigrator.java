package com.southgrid.demx.bootstrap;

import com.southgrid.demx.config.CryptoService;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 2026-12-18 复审二轮：把主密钥加密的三类密文从“无 AAD 的旧格式”迁移为带用途 AAD 的
 * {@code enc:p1:} 格式：AGENT_NODE.AGENT_KEY_ENC（agent-key）、DB_CREDENTIAL.PASSWORD_ENC
 * （db-credential）、PROBE_TASK.PASSWORD_ENC（probe-task）。已是新格式的行做一次可解密自检。
 *
 * <p>启动时执行；任一行迁移/自检失败抛异常拒绝启动（不静默带着可互换的旧密文运行）。
 * 不打印任何明文/密文。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class CryptoDomainMigrator implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(CryptoDomainMigrator.class);

    private final JdbcTemplate jdbc;
    private final CryptoService crypto;

    public CryptoDomainMigrator(JdbcTemplate jdbc, CryptoService crypto) {
        this.jdbc = jdbc;
        this.crypto = crypto;
    }

    @Override
    public void run(ApplicationArguments args) {
        migrate("AGENT_NODE", "ID", "AGENT_KEY_ENC", CryptoService.PURPOSE_AGENT_KEY);
        migrate("DB_CREDENTIAL", "ID", "PASSWORD_ENC", CryptoService.PURPOSE_DB_CREDENTIAL);
        migrate("PROBE_TASK", "PROBE_ID", "PASSWORD_ENC", CryptoService.PURPOSE_PROBE_TASK);
        migrate("NOTIFY_CHANNEL", "ID", "CONFIG_ENC", CryptoService.PURPOSE_NOTIFY_CHANNEL);
    }

    private void migrate(String table, String idColumn, String valueColumn, String purpose) {
        List<Map<String, Object>> rows = jdbc.queryForList(
            "SELECT " + idColumn + " AS RID, " + valueColumn + " AS VAL FROM " + table);
        int migrated = 0;
        for (Map<String, Object> row : rows) {
            Object val = row.get("VAL");
            if (!(val instanceof String) || ((String) val).isBlank()) {
                continue;
            }
            String stored = (String) val;
            String sealed;
            if (CryptoService.hasPurposeFormat(stored)) {
                // 自检：用对应用途 AAD 能解开，证明不是被别的表/用途替换过来的密文
                crypto.decryptPurpose(purpose, stored);
                continue;
            }
            try {
                String plain = crypto.decryptMaster(stored);
                sealed = crypto.encryptPurpose(purpose, plain);
            } catch (RuntimeException e) {
                throw new IllegalStateException(table + " 行 " + row.get("RID") + " 密文迁移失败（未知格式或密钥不匹配）", e);
            }
            int n = jdbc.update("UPDATE " + table + " SET " + valueColumn + "=? WHERE " + idColumn + "=?",
                sealed, row.get("RID"));
            if (n != 1) {
                throw new IllegalStateException(table + " 行 " + row.get("RID") + " 迁移更新行数异常: " + n);
            }
            migrated++;
        }
        log.info("Crypto domain migration: table={} purpose={} rowsChecked={} migrated={}",
            table, purpose, rows.size(), migrated);
    }
}
