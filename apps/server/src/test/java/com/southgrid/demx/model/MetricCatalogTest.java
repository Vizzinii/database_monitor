package com.southgrid.demx.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

class MetricCatalogTest {
    @Test
    void everyMetricBelongsToExactlyItsFamily() {
        Set<String> all = MetricCatalog.allMetrics();
        assertEquals(all.size(), all.stream().distinct().count());
        for (String family : MetricCatalog.families()) {
            for (String metric : MetricCatalog.metricsOf(family)) {
                assertEquals(family, MetricCatalog.familyOf(metric), metric);
            }
        }
    }

    @Test
    void coreMetricsArePresent() {
        assertNotNull(MetricCatalog.familyOf("host.cpu.usage_percent"));
        assertNotNull(MetricCatalog.familyOf("host.memory.usage_percent"));
        assertNotNull(MetricCatalog.familyOf("host.disk.usage_percent"));
        assertNotNull(MetricCatalog.familyOf("host.load.1m"));
        assertNotNull(MetricCatalog.familyOf("host.net.rx_kbps"));
        assertNotNull(MetricCatalog.familyOf("host.net.tx_kbps"));
        assertNotNull(MetricCatalog.familyOf("db.instance.open"));
        assertNotNull(MetricCatalog.familyOf("db.sessions.total"));
        assertNotNull(MetricCatalog.familyOf("db.sessions.active"));
        assertNotNull(MetricCatalog.familyOf("db.tps"));
        assertNotNull(MetricCatalog.familyOf("db.qps"));
        assertNotNull(MetricCatalog.familyOf("db.locks.total"));
        assertNotNull(MetricCatalog.familyOf("db.trx.wait_count"));
        assertNotNull(MetricCatalog.familyOf("db.tablespace.usage_percent"));
        assertNotNull(MetricCatalog.familyOf("db.archive.mode"));
        assertTrue(MetricCatalog.families().contains("host.stat"));
        assertTrue(MetricCatalog.families().contains("db.arch"));
    }

    @Test
    void w1MetricFamiliesAreRegistered() {
        assertEquals("host.stat", MetricCatalog.familyOf("host.disk.read_wait_ms_per_op"));
        assertEquals("host.stat", MetricCatalog.familyOf("host.disk.write_wait_ms_per_op"));
        for (String fam : Set.of("db.memory", "db.redo", "db.trx")) {
            assertTrue(MetricCatalog.families().contains(fam), fam);
            assertTrue(MetricCatalog.metricsOf(fam).size() > 0, fam);
        }
        assertEquals("db.memory", MetricCatalog.familyOf("db.memory.buffer_pool_hit_percent"));
        assertEquals("db.redo", MetricCatalog.familyOf("db.redo.usage_percent"));
        assertEquals("db.trx", MetricCatalog.familyOf("db.trx.deadlock_count"));
        assertEquals("db.trx", MetricCatalog.familyOf("db.trx.active_count"));
        // 新指标都需要展示标签与单位
        for (var m : MetricCatalog.describeAll()) {
            if (String.valueOf(m.get("metric")).startsWith("db.memory.") || String.valueOf(m.get("metric")).startsWith("db.redo.")
                || String.valueOf(m.get("metric")).startsWith("db.trx.") || String.valueOf(m.get("metric")).contains("_wait_ms_per_op")) {
                assertTrue(m.get("label") != null && !String.valueOf(m.get("label")).isBlank(), String.valueOf(m.get("metric")));
                assertTrue(m.get("unit") != null && !String.valueOf(m.get("unit")).isBlank(), String.valueOf(m.get("metric")));
            }
        }
    }
}
