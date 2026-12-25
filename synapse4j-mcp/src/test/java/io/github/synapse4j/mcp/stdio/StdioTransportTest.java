package io.github.synapse4j.mcp.stdio;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import io.github.synapse4j.data.ContentPart;
import io.github.synapse4j.data.TextPart;
import io.github.synapse4j.jackson.JacksonJsonCodec;
import io.github.synapse4j.mcp.McpClient;
import io.github.synapse4j.mcp.McpConfig;
import io.github.synapse4j.mcp.McpException;
import io.github.synapse4j.mcp.McpSession;
import io.github.synapse4j.tool.Tool;

class StdioTransportTest {

    @Test
    void stdioSessionLoadsTools() throws Exception {
        JacksonJsonCodec codec = new JacksonJsonCodec();
        McpConfig config = new McpConfig();
        config.setCommand(javaExecutable());
        config.setArgs(List.of(
                "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                StdioTestServer.class.getName()));

        try (McpSession session = McpClient.stdio(codec, config).connect()) {
            assertEquals(3, session.tools().size());
            assertEquals(List.of("mcp__echo", "mcp__big", "mcp__slow"),
                    session.tools().stream().map(Tool::name).toList());
            List<ContentPart> parts = tool(session, "mcp__echo").execute("{\"text\":\"hi\"}", null);
            TextPart text = assertInstanceOf(TextPart.class, parts.get(0));
            assertEquals("echo:hi", text.getText());
        }
    }

    @Test
    void largeStdioLineAccepted() throws Exception {
        JacksonJsonCodec codec = new JacksonJsonCodec();
        McpConfig config = stdioConfig();
        try (McpSession session = McpClient.stdio(codec, config).connect()) {
            List<ContentPart> parts = tool(session, "mcp__big").execute("{}", null);
            TextPart text = assertInstanceOf(TextPart.class, parts.get(0));
            assertEquals(300 * 1024, text.getText().length());
        }
    }

    @Test
    void oversizedStdioLineRefused() {
        JacksonJsonCodec codec = new JacksonJsonCodec();
        McpConfig config = stdioConfig();
        config.setMaxMessageBytes(1024);
        try (McpSession session = McpClient.stdio(codec, config).connect()) {
            McpException failure = assertThrows(McpException.class,
                    () -> tool(session, "mcp__big").execute("{}", null));
            assertTrue(causeChainContains(failure, "exceeds 1024 bytes"));
        }
    }

    @Test
    void parallelStdioCallsCorrelateResponses() throws Exception {
        JacksonJsonCodec codec = new JacksonJsonCodec();
        try (McpSession session = McpClient.stdio(codec, stdioConfig()).connect()) {
            Tool echo = tool(session, "mcp__echo");
            Map<String, String> results = new ConcurrentHashMap<>();
            CountDownLatch done = new CountDownLatch(2);
            for (String tag : List.of("a", "b")) {
                Thread.ofVirtual().start(() -> {
                    try {
                        List<ContentPart> parts = echo.execute("{\"text\":\"" + tag + "\"}", null);
                        results.put(tag, assertInstanceOf(TextPart.class, parts.get(0)).getText());
                    } catch (Exception failure) {
                        results.put(tag, "failed: " + failure);
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertEquals("echo:a", results.get("a"));
            assertEquals("echo:b", results.get("b"));
        }
    }

    @Test
    void stdioTimeoutKeepsSessionUsable() throws Exception {
        JacksonJsonCodec codec = new JacksonJsonCodec();
        McpConfig config = stdioConfig();
        config.setRequestTimeout(Duration.ofSeconds(2));
        try (McpSession session = McpClient.stdio(codec, config).connect()) {
            McpException failure = assertThrows(McpException.class,
                    () -> tool(session, "mcp__slow").execute("{}", null));
            assertTrue(failure.getMessage().contains("timed out"));
            List<ContentPart> parts = tool(session, "mcp__echo").execute("{\"text\":\"after\"}", null);
            assertEquals("echo:after", assertInstanceOf(TextPart.class, parts.get(0)).getText());
        }
    }

    private static McpConfig stdioConfig() {
        McpConfig config = new McpConfig();
        config.setCommand(javaExecutable());
        config.setArgs(List.of(
                "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                StdioTestServer.class.getName()));
        return config;
    }

    private static Tool tool(McpSession session, String name) {
        return session.tools().stream().filter(candidate -> name.equals(candidate.name()))
                .findFirst().orElseThrow();
    }

    private static boolean causeChainContains(Throwable failure, String fragment) {
        Throwable current = failure;
        while (current != null) {
            if (current.getMessage() != null && current.getMessage().contains(fragment)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static String javaExecutable() {
        return ProcessHandle.current().info().command()
                .orElseGet(() -> Path.of(System.getProperty("java.home"), "bin", "java").toString());
    }

}
