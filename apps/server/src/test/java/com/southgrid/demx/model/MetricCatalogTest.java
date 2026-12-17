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
}
