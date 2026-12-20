package com.southgrid.demx.agent;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** W4.4：Windows 上 AgentMain 的采集器选择、script.run 明确不支持、AgentConfig UTF-8。其它 OS skip。 */
class WindowsAdapterTest {
    private static AgentMain newMain(Path home) throws Exception {
        Files.createDirectories(home.resolve("conf"));
        Files.writeString(home.resolve("conf").resolve("agent.properties"), String.join("\n",
            "server.url=http://127.0.0.1:1",
            "agent.key=0123456789abcdef0123456789abcdef",
            "agent.enroll.key=enroll-key-12345678",
            "agent.version=0.2.0-test",
            "state.file=data/state.properties"));
        AgentConfig config = AgentConfig.load(home);
        Constructor<AgentMain> c = AgentMain.class.getDeclaredConstructor(AgentConfig.class);
        c.setAccessible(true);
        return c.newInstance(config);
    }

    private static Object field(AgentMain main, String name) throws Exception {
        Field f = AgentMain.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(main);
    }

    @Test
    void agentMainSelectsOshiCollectorsOnWindows() throws Exception {
        assumeTrue(HostFacts.isWindows(), "Windows-only");
        Path home = Files.createTempDirectory("demx-win-adapter-");
        try {
            AgentMain main = newMain(home);
            assertTrue(field(main, "hostCollector") instanceof WindowsHostCollector);
            assertTrue(field(main, "processCollector") instanceof WindowsProcessCollector);
            // Windows 上没有 /proc：Linux ProcessCollector 的默认构造器不得被调用；选中的实现无需 /proc。
        } finally {
            deleteTree(home);
        }
    }

    private static void deleteTree(Path dir) throws Exception {
        if (dir == null || !Files.exists(dir)) {
            return;
        }
        try (java.util.stream.Stream<Path> s = Files.walk(dir)) {
            s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (Exception ignored) { }
            });
        }
    }

    @Test
    void scriptRunReturnsExplicitUnsupportedCodeOnWindows() throws Exception {
        assumeTrue(HostFacts.isWindows(), "Windows-only");
        AgentCommandHandler.Actions noop = new AgentCommandHandler.Actions() {
            @Override
            public Map<String, Object> ping() {
                return Map.of();
            }

            @Override
            public Map<String, Object> syncConfig() {
                return Map.of();
            }

            @Override
            public Map<String, Object> collectNow(String target) {
                return Map.of();
            }
        };
        AgentCommandHandler handler = new AgentCommandHandler(null, () -> "agent-test", () -> "key", noop, () -> true);
        try {
            Method execute = AgentCommandHandler.class.getDeclaredMethod("execute", String.class, JsonNode.class);
            execute.setAccessible(true);
            ObjectMapper mapper = new ObjectMapper();
            String script = "echo 42";
            JsonNode params = mapper.readTree("{\"script\":\"echo 42\",\"sha256\":\""
                + AgentCommandHandler.sha256Hex(script) + "\",\"interpreter\":\"sh\"}");
            Object out = execute.invoke(handler, "script.run", params);
            AgentCommandHandler.Outcome outcome = (AgentCommandHandler.Outcome) out;
            assertEquals("FAILED", outcome.status());
            assertEquals("SCRIPT_UNSUPPORTED_ON_WINDOWS", outcome.resultCode());
            assertNull(outcome.result(), "未执行脚本，不应有输出");
            assertNotNull(outcome.message());
        } finally {
            handler.close();
        }
    }

    @Test
    void customMonitorExecuteScriptIsUnsupportedOnWindows() {
        assumeTrue(HostFacts.isWindows(), "Windows-only");
        CustomMonitorExecutor.Execution ex = CustomMonitorExecutor.executeScript("echo 42", 1000,
            System.currentTimeMillis());
        assertEquals("FAILED", ex.status());
        assertNotNull(ex.errorText());
        assertTrue(ex.errorText().contains("SCRIPT_UNSUPPORTED_ON_WINDOWS"), "error=" + ex.errorText());
        assertNull(ex.value());
    }

    @Test
    void agentConfigLoadsUtf8ChineseValues(@org.junit.jupiter.api.io.TempDir Path home) throws Exception {
        Files.createDirectories(home.resolve("conf"));
        Files.writeString(home.resolve("conf").resolve("agent.properties"),
            "# 中文注释：UTF-8 配置\n"
                + "server.url=http://127.0.0.1:18080\n"
                + "agent.key=0123456789abcdef0123456789abcdef\n"
                + "agent.enroll.key=enroll-key-12345678\n"
                + "agent.version=0.2.0-测试\n",
            java.nio.charset.StandardCharsets.UTF_8);
        AgentConfig config = AgentConfig.load(home);
        assertEquals("0.2.0-测试", config.version, "UTF-8 中文值不能被 ISO-8859-1 读乱");
        assertEquals("http://127.0.0.1:18080", config.serverUrl);
    }
}
