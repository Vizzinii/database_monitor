package com.southgrid.demx.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.southgrid.demx.common.ApiException;
import org.junit.jupiter.api.Test;

/** W3 静态逻辑单元测试：只读 SQL 门禁、CSV 注入转义、SHA-256 一致性、权限目录。 */
class W3LogicTest {

    @Test
    void readOnlySqlGateAcceptsSelectAndRejectsWrites() {
        assertNotNull(DirectQueryExecutor.requireReadOnlySql("SELECT 1 FROM DUAL", "sql"));
        assertNotNull(DirectQueryExecutor.requireReadOnlySql("  with x as (select 1 from dual) select * from x", "sql"));
        // 只允许单条：分号拼接的批量写入必须拒绝
        assertThrows(ApiException.class,
            () -> DirectQueryExecutor.requireReadOnlySql("SELECT 1 FROM DUAL; DROP TABLE HOST", "sql"));
        assertThrows(ApiException.class,
            () -> DirectQueryExecutor.requireReadOnlySql("DELETE FROM HOST", "sql"));
        assertThrows(ApiException.class,
            () -> DirectQueryExecutor.requireReadOnlySql("UPDATE HOST SET NAME='x'", "sql"));
        assertThrows(ApiException.class,
            () -> DirectQueryExecutor.requireReadOnlySql("CREATE TABLE T(ID INT)", "sql"));
        assertThrows(ApiException.class,
            () -> DirectQueryExecutor.requireReadOnlySql("", "sql"));
        assertThrows(ApiException.class,
            () -> DirectQueryExecutor.requireReadOnlySql(null, "sql"));
        // 前导注释不改变只读判定；注释后的写语句仍拒绝
        assertNotNull(DirectQueryExecutor.requireReadOnlySql("-- check\nSELECT COUNT(*) FROM V$SESSIONS", "sql"));
        assertThrows(ApiException.class,
            () -> DirectQueryExecutor.requireReadOnlySql("-- comment\nDELETE FROM HOST", "sql"));
    }

    @Test
    void csvCellEscapesFormulaInjectionAndQuotes() {
        assertEquals("\"=1+1\"".replace("=", "'="), ExportService.csvCell("=1+1"));
        assertTrue(ExportService.csvCell("=SUM(A1)").startsWith("\"'"));
        assertTrue(ExportService.csvCell("+cmd").startsWith("\"'"));
        assertTrue(ExportService.csvCell("-cmd").startsWith("\"'"));
        assertTrue(ExportService.csvCell("@cmd").startsWith("\"'"));
        assertEquals("\"a\"\"b\"", ExportService.csvCell("a\"b"));
        assertEquals("\"line1\nline2\"", ExportService.csvCell("line1\nline2"));
        assertEquals("\"normal\"", ExportService.csvCell("normal"));
        assertEquals("\"\"", ExportService.csvCell(null));
    }

    @Test
    void sha256HexMatchesKnownDigest() {
        assertEquals("2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
            InspectionService.sha256Hex("hello".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        assertFalse(InspectionService.sha256Hex("a".getBytes()).equals(InspectionService.sha256Hex("b".getBytes())));
    }

    @Test
    void permissionCatalogContainsW3Points() {
        for (String code : new String[] {"inspect.view", "inspect.manage", "custom.view", "custom.manage",
            "batch.view", "batch.manage", "package.view", "package.manage"}) {
            assertTrue(PermissionCatalog.exists(code), code);
        }
        assertTrue(PermissionCatalog.builtinPermissions("VIEWER").contains("inspect.view"));
        assertFalse(PermissionCatalog.builtinPermissions("VIEWER").contains("inspect.manage"));
        assertTrue(PermissionCatalog.builtinPermissions("ADMIN").contains("batch.manage"));
    }
}
