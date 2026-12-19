package com.southgrid.demx.agent;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** W3 整改：Agent 侧 SQL 只读门禁与平台对齐（去注释/单语句/禁 FOR UPDATE / INTO）。 */
class AgentSqlGateTest {
    @Test
    void commentCannotBypassReadOnlyGate() {
        assertNotNull(CustomMonitorExecutor.readOnlyGate("-- comment\nDELETE FROM HOST"));
        assertNotNull(CustomMonitorExecutor.readOnlyGate("/* x */ DELETE FROM HOST"));
        assertNull(CustomMonitorExecutor.readOnlyGate("-- comment\nSELECT 1 FROM DUAL"));
        assertNull(CustomMonitorExecutor.readOnlyGate("/* x */ SELECT 1 FROM DUAL"));
    }

    @Test
    void multipleStatementsAndForUpdateAndIntoAreRejected() {
        assertNotNull(CustomMonitorExecutor.readOnlyGate("SELECT 1 FROM DUAL; DROP TABLE HOST"));
        assertNotNull(CustomMonitorExecutor.readOnlyGate("SELECT * FROM HOST FOR UPDATE"));
        assertNotNull(CustomMonitorExecutor.readOnlyGate("SELECT NAME INTO X FROM HOST"));
        assertNull(CustomMonitorExecutor.readOnlyGate("SELECT ';' FROM DUAL"));
        assertNull(CustomMonitorExecutor.readOnlyGate("SELECT 1 FROM DUAL;"));
        assertTrue(CustomMonitorExecutor.hasMultipleStatements("SELECT 1; DELETE FROM HOST"));
        assertFalse(CustomMonitorExecutor.hasMultipleStatements("SELECT ';' FROM DUAL"));
    }
}
