package com.southgrid.demx.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** W1.6 探针优先/超时单测：探针 connectParams 显式补齐 connectTimeout/socketTimeout，非法参数仍拒绝。 */
class ProbeExecutorTest {
    @Test
    void probeParamsGetConnectAndSocketTimeouts() {
        String p = ProbeExecutor.withProbeTimeouts("", 3000);
        assertTrue(p.contains("connectTimeout=3000"), p);
        assertTrue(p.contains("socketTimeout=3000"), p);
        // 已显式给出的值不被覆盖
        String explicit = ProbeExecutor.withProbeTimeouts("connectTimeout=8000&socketTimeout=9000&loginEncrypt=false", 3000);
        assertTrue(explicit.contains("connectTimeout=8000"), explicit);
        assertTrue(explicit.contains("socketTimeout=9000"), explicit);
        assertTrue(explicit.contains("loginEncrypt=false"), explicit);
        // 仅缺一个时只补缺的那个
        String partial = ProbeExecutor.withProbeTimeouts("socketTimeout=9000", 3000);
        assertTrue(partial.contains("connectTimeout=3000"), partial);
        assertTrue(partial.contains("socketTimeout=9000"), partial);
        // 下限 500ms，上限 3600000ms
        assertTrue(ProbeExecutor.withProbeTimeouts("", 1).contains("connectTimeout=500"));
        assertTrue(ProbeExecutor.withProbeTimeouts("", 9_999_999).contains("connectTimeout=3600000"));
    }

    @Test
    void invalidProbeConnectParamsAreStillRejected() {
        assertThrows(IllegalArgumentException.class, () -> ProbeExecutor.withProbeTimeouts("logDir=/tmp/x", 3000));
        assertThrows(IllegalArgumentException.class, () -> ProbeExecutor.withProbeTimeouts("connectTimeout=abc", 3000));
    }

    @Test
    void invalidHostProbeReturnsFailureAndExecutorCanClose() {
        ProbeExecutor executor = new ProbeExecutor();
        try {
            ProbeExecutor.ProbeTaskSpec bad = new ProbeExecutor.ProbeTaskSpec("p1", 1, "127.0.0.1?logDir=/tmp/x", 5238,
                "SYSDBA", "", "", "EXAM", "", 1000, "");
            ProbeExecutor.ProbeResult res = executor.execute("agent-1", "0123456789abcdef0123456789abcdef", bad);
            assertFalse(res.success());
            assertTrue(res.message() != null && !res.message().isBlank());
        } finally {
            executor.close(); // 可重复关闭且不阻塞
            executor.close();
        }
    }
}
