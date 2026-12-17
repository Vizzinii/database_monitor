package com.southgrid.demx.bootstrap;

import com.southgrid.demx.common.SqlScript;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 版本化 SQL 迁移执行器（启动时自动执行；重复执行/重启幂等）。
 * 迁移脚本唯一来源：deploy/db/migrations（打包进 classpath:db/migrations）；
 * 已执行版本记录在 SCHEMA_VERSION；不使用 Flyway 等额外组件（DM8 兼容可控）。
 */
@Component
public class SchemaMigrator implements InitializingBean {
    private static final Logger log = LoggerFactory.getLogger(SchemaMigrator.class);
    private static final Pattern VERSION_PATTERN = Pattern.compile("^V([0-9][0-9A-Za-z_.-]*)__.*\\.sql$");

    private final JdbcTemplate jdbc;

    public SchemaMigrator(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void afterPropertiesSet() throws Exception {
        ensureHistoryTable();
        Set<String> applied = new HashSet<>(jdbc.queryForList("SELECT VERSION FROM SCHEMA_VERSION", String.class));
        Resource[] resources = new PathMatchingResourcePatternResolver().getResources("classpath*:db/migrations/V*.sql");
        List<Resource> ordered = new ArrayList<>(List.of(resources));
        ordered.sort(Comparator.comparing(r -> r.getFilename() == null ? "" : r.getFilename()));
        int executed = 0;
        for (Resource resource : ordered) {
            String filename = resource.getFilename();
            if (filename == null) {
                continue;
            }
            Matcher matcher = VERSION_PATTERN.matcher(filename);
            if (!matcher.matches()) {
                continue;
            }
            String version = matcher.group(1);
            if (applied.contains(version)) {
                continue;
            }
            String sql = new String(resource.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            List<String> statements = SqlScript.split(sql);
            for (int i = 0; i < statements.size(); i++) {
                String stmt = statements.get(i);
                try {
                    jdbc.execute(stmt);
                } catch (RuntimeException e) {
                    throw new IllegalStateException("迁移 V" + version + " 第 " + (i + 1) + " 条语句失败（"
                        + SqlScript.firstLine(stmt) + "）：" + e.getMessage(), e);
                }
            }
            jdbc.update("INSERT INTO SCHEMA_VERSION (VERSION, DESCRIPTION, CHECKSUM, APPLIED_AT) VALUES (?, ?, ?, ?)",
                version, filename, "sha256:" + com.southgrid.demx.config.CryptoService.sha256Hex(sql),
                Timestamp.valueOf(java.time.LocalDateTime.now()));
            applied.add(version);
            executed++;
            log.info("Applied migration {} ({} statements)", filename, statements.size());
        }
        log.info("Schema migration check complete: {} migrations already applied, {} newly applied", applied.size() - executed, executed);
        Integer tables = jdbc.queryForObject(
            "SELECT COUNT(*) FROM USER_TABLES WHERE TABLE_NAME NOT LIKE 'OLD_DEMX_%'", Integer.class);
        log.info("DEMX schema tables (excluding OLD_DEMX_*): {}", tables);
    }

    private void ensureHistoryTable() {
        Integer exists = jdbc.queryForObject(
            "SELECT COUNT(*) FROM USER_TABLES WHERE TABLE_NAME = 'SCHEMA_VERSION'", Integer.class);
        if (exists == null || exists == 0) {
            jdbc.execute("CREATE TABLE SCHEMA_VERSION ("
                + "VERSION VARCHAR(64) PRIMARY KEY, "
                + "DESCRIPTION VARCHAR(500), "
                + "CHECKSUM VARCHAR(80), "
                + "APPLIED_AT TIMESTAMP NOT NULL)");
            log.info("Created SCHEMA_VERSION history table");
        }
    }
}
