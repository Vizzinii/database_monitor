package com.southgrid.demx.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * R1.2：Agent 侧 SQL 只读词法门禁向量（与 server SqlReadOnlyGateTest 同一组用例）。
 * 注释替换成一个空格、字面量/标识符遮蔽、未闭合拒绝、单条 SELECT/WITH、禁 FOR UPDATE 与 SELECT INTO。
 */
class AgentSqlGateTest {
    private static void accepted(String sql) {
        assertNull(CustomMonitorExecutor.readOnlyGate(sql), "应放行: " + sql);
    }

    private static void rejected(String sql, String reasonFragment) {
        String error = CustomMonitorExecutor.readOnlyGate(sql);
        assertNotNull(error, "应拒绝: " + sql);
        assertTrue(error.contains(reasonFragment), "拒绝原因应含 '" + reasonFragment + "'，实际: " + error);
    }

    @Test
    void commentCannotBypassReadOnlyGate() {
        rejected("-- comment\nDELETE FROM HOST", "SELECT/WITH");
        rejected("/* x */ DELETE FROM HOST", "SELECT/WITH");
        rejected("SELECT * FROM T FOR /*x*/ UPDATE", "FOR UPDATE");
        rejected("SELECT * FROM T FOR/**/UPDATE", "FOR UPDATE");
        rejected("SELECT * FROM T FOR --x\n UPDATE", "FOR UPDATE");
        rejected("SEL/*x*/ECT 1 FROM DUAL", "SELECT/WITH");
        accepted("-- comment\nSELECT 1 FROM DUAL");
        accepted("/* x */ SELECT 1 FROM DUAL");
        accepted("WITH/*x*/x AS (SELECT 1 FROM DUAL) SELECT * FROM x");
    }

    @Test
    void multipleStatementsAndForUpdateAndIntoAreRejected() {
        rejected("SELECT 1 FROM DUAL; DROP TABLE HOST", "单条");
        rejected("SELECT 1 FROM DUAL; SELECT 2 FROM DUAL", "单条");
        rejected("SELECT * FROM HOST FOR UPDATE", "FOR UPDATE");
        rejected("SELECT NAME INTO X FROM HOST", "INTO");
        accepted("SELECT ';' FROM DUAL");
        accepted("SELECT 1 FROM DUAL;");
        assertTrue(CustomMonitorExecutor.hasMultipleStatements("SELECT 1; DELETE FROM HOST"));
        assertFalse(CustomMonitorExecutor.hasMultipleStatements("SELECT ';' FROM DUAL"));
    }

    @Test
    void literalsOrQuotedIdentifiersContainingIntoOrForUpdateAreAccepted() {
        accepted("SELECT 'insert into x values(1)' AS note FROM DUAL");
        accepted("SELECT * FROM V$SQL WHERE SQL_TEXT LIKE '%insert into%'");
        accepted("SELECT 'for update' AS \"into\" FROM DUAL");
        accepted("SELECT NAME AS \"for update\" FROM HOST");
        accepted("SELECT 'it''s;fine' AS \"a\"\"b\" FROM DUAL");
        accepted("  with x as (select 1 from dual) select * from x");
    }

    @Test
    void unclosedCommentStringOrIdentifierIsRejected() {
        rejected("SELECT 1 FROM DUAL /* oops", "未闭合");
        rejected("SELECT 'abc FROM DUAL", "未闭合");
        rejected("SELECT 1 AS \"foo FROM DUAL", "未闭合");
        rejected("-- only a comment", "不能为空");
        rejected(null, "不能为空");
        rejected("", "不能为空");
    }

    @Test
    void executeSqlRejectsBypassBeforeOpeningConnection() {
        // executeSql 的门禁入口拒绝在 JDBC 连接前返回 FAILED（无 DM 驱动时也能验证）
        CustomMonitorExecutor.Execution e = CustomMonitorExecutor.executeSql(null,
            "SELECT * FROM T FOR /*x*/ UPDATE", 1000, System.currentTimeMillis());
        assertEquals("FAILED", e.status());
        assertTrue(e.errorText().contains("FOR UPDATE"));
        CustomMonitorExecutor.Execution multi = CustomMonitorExecutor.executeSql(null,
            "SELECT 1 FROM DUAL; DELETE FROM HOST", 1000, System.currentTimeMillis());
        assertEquals("FAILED", multi.status());
        assertTrue(multi.errorText().contains("单条"));
    }
}
