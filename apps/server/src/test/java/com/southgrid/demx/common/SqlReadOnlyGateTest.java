package com.southgrid.demx.common;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * R1.2 只读 SQL 门禁向量：服务端与 Agent 使用同一组用例（AgentSqlGateTest 镜像）。
 * 词法要点：注释替换成一个空格、单引号字符串与双引号标识符内容遮蔽、未闭合拒绝。
 */
class SqlReadOnlyGateTest {
    private static void accepted(String sql) {
        SqlReadOnlyGate.Result r = SqlReadOnlyGate.inspect(sql);
        assertTrue(r.ok(), "应放行: " + sql + " | " + r.error());
        assertNotNull(r.statement());
        assertFalse(r.statement().contains("/*"), "执行语句不应含块注释: " + r.statement());
    }

    private static void rejected(String sql, String reasonFragment) {
        SqlReadOnlyGate.Result r = SqlReadOnlyGate.inspect(sql);
        assertFalse(r.ok(), "应拒绝: " + sql);
        assertNotNull(r.error());
        assertTrue(r.error().contains(reasonFragment), "拒绝原因应含 '" + reasonFragment + "'，实际: " + r.error());
    }

    @Test
    void blockCommentBetweenForAndUpdateIsRejected() {
        rejected("SELECT * FROM T FOR /*x*/ UPDATE", "FOR UPDATE");
        rejected("SELECT * FROM T FOR/**/UPDATE", "FOR UPDATE");
    }

    @Test
    void lineCommentBetweenForAndUpdateIsRejected() {
        rejected("SELECT * FROM T FOR --x\n UPDATE", "FOR UPDATE");
        rejected("SELECT * FROM T FOR --x\r\n UPDATE", "FOR UPDATE");
    }

    @Test
    void selectIntoAndCommentBypassesAreRejected() {
        rejected("SELECT NAME INTO X FROM HOST", "INTO");
        rejected("SELECT * INTO NEW_TABLE FROM HOST", "INTO");
    }

    @Test
    void literalOrQuotedIdentifierContainingIntoOrForUpdateIsAccepted() {
        accepted("SELECT 'insert into x values(1)' AS note FROM DUAL");
        accepted("SELECT * FROM V$SQL WHERE SQL_TEXT LIKE '%insert into%'");
        accepted("SELECT 'for update' AS \"into\" FROM DUAL");
        accepted("SELECT NAME AS \"for update\" FROM HOST");
        accepted("SELECT 'it''s;fine' AS \"a\"\"b\" FROM DUAL");
    }

    @Test
    void withSelectIsAccepted() {
        accepted("WITH x AS (SELECT 1 FROM DUAL) SELECT * FROM x");
        accepted("  with x as (select 1 from dual) select * from x");
        accepted("-- check\nSELECT COUNT(*) FROM V$SESSIONS");
        accepted("/* header */ SELECT 1 FROM DUAL /* tail */");
    }

    @Test
    void multipleStatementsAreRejectedButSingleTrailingSemicolonIsAllowed() {
        rejected("SELECT 1 FROM DUAL; DROP TABLE HOST", "单条");
        rejected("SELECT 1 FROM DUAL; SELECT 2 FROM DUAL", "单条");
        rejected("SELECT 1 FROM DUAL/*x*/; DELETE FROM HOST", "单条");
        SqlReadOnlyGate.Result r = SqlReadOnlyGate.inspect("SELECT ';' FROM DUAL;");
        assertTrue(r.ok(), r.error());
        assertEquals("SELECT ';' FROM DUAL", r.statement());
    }

    @Test
    void unclosedCommentStringOrIdentifierIsRejected() {
        rejected("SELECT 1 FROM DUAL /* oops", "未闭合");
        rejected("SELECT 'abc FROM DUAL", "未闭合");
        rejected("SELECT 1 AS \"foo FROM DUAL", "未闭合");
        // 未闭合的 -- 行注释是合法到行尾的注释；整条只有注释则视为空
        rejected("-- only a comment", "不能为空");
    }

    @Test
    void commentCannotGlueIdentifiersTogether() {
        rejected("SEL/*x*/ECT 1 FROM DUAL", "SELECT/WITH");
        rejected("/*x*/DELETE FROM HOST", "SELECT/WITH");
        rejected("-- comment\nDELETE FROM HOST", "SELECT/WITH");
        rejected("SELECT 1 FROM DUAL FOR UPDATE -- tail", "FOR UPDATE");
        accepted("WITH/*x*/x AS (SELECT 1 FROM DUAL) SELECT * FROM x");
        accepted("SELECT/*x*/1 FROM DUAL");
    }

    @Test
    void returnedStatementHasCommentsReplacedBySpaceAndTrailingSemicolonRemoved() {
        SqlReadOnlyGate.Result r = SqlReadOnlyGate.inspect(
            "-- lead\nSELECT /* c */ 1 AS x FROM DUAL -- tail\n;  /* after */");
        assertTrue(r.ok(), r.error());
        String normalized = r.statement().replaceAll("\\s+", " ").trim();
        assertEquals("SELECT 1 AS x FROM DUAL", normalized);
        assertEquals("SELECT 1 FROM DUAL", SqlReadOnlyGate.inspect("/* c */SELECT 1 FROM DUAL;").statement());
    }

    @Test
    void lengthLimitAndBlankAreRejected() {
        rejected(null, "不能为空");
        rejected("   ", "不能为空");
        rejected("SELECT " + "1+".repeat(11000) + "1 FROM DUAL", "过长");
    }

    @Test
    void sqlScriptKeepsSpaceForCommentsAndQuotedSemicolons() {
        List<String> split = SqlScript.split("SELECT 1 FOR/**/UPDATE; SELECT ';' FROM DUAL; SELECT 2");
        assertEquals(3, split.size());
        assertEquals("SELECT 1 FOR UPDATE", split.get(0));
        assertTrue(split.get(1).contains("';'"));
        assertTrue(split.get(1).contains("FROM DUAL"));
        assertTrue(split.get(2).contains("SELECT 2"));
        // 双引号标识符中的 "" 转义与分号不切分
        List<String> quoted = SqlScript.split("SELECT \"a\"\"b;c\" FROM DUAL; SELECT 2");
        assertEquals(2, quoted.size());
        assertTrue(quoted.get(0).contains("\"a\"\"b;c\""));
        // 未闭合不影响块注释替换出的空格（不在脚本切分里做只读判断）
        assertFalse(SqlScript.split("SELECT 1 /*x*/ FROM DUAL").get(0).contains("/*"));
    }
}
