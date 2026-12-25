package io.github.synapse4j.mcp;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.InputStream;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.github.synapse4j.chat.ChatClient;
import io.github.synapse4j.data.ChatRequest;
import io.github.synapse4j.data.ContentPart;
import io.github.synapse4j.data.MediaPart;
import io.github.synapse4j.data.RawPart;
import io.github.synapse4j.data.TextPart;
import io.github.synapse4j.jackson.JacksonJsonCodec;
import io.github.synapse4j.tool.Tool;

class McpSessionTest {

    private JacksonJsonCodec codec;

    @BeforeEach
    void setUp() {
        codec = new JacksonJsonCodec();
    }

    @Test
    void initializeNegotiatesProtocol() {
        ScriptedTransport transport = new ScriptedTransport(codec);
        transport.responder((message, t) -> {
            if (!(message.get("method") instanceof String method)) {
                return;
            }
            if ("initialize".equals(method)) {
                t.reply(message.get("id"), ScriptedTransport.initializeResult());
            } else if ("tools/list".equals(method)) {
                t.reply(message.get("id"), Map.of("tools", List.of()));
            }
        });

        try (McpSession session = connect(transport, new McpConfig())) {
            assertTrue(session.tools().isEmpty());
        }

        List<Map<String, Object>> sent = transport.messages();
        assertEquals(3, sent.size());
        assertEquals("initialize", sent.get(0).get("method"));
        Map<String, Object> initParams = McpValues.object(sent.get(0).get("params"), "params");
        assertEquals("2025-06-18", initParams.get("protocolVersion"));
        assertTrue(McpValues.object(initParams.get("capabilities"), "capabilities").isEmpty());
        Map<String, Object> clientInfo = McpValues.object(initParams.get("clientInfo"), "clientInfo");
        assertEquals("synapse4j", clientInfo.get("name"));
        assertNotNull(clientInfo.get("version"));
        assertEquals("notifications/initialized", sent.get(1).get("method"));
        assertFalse(sent.get(1).containsKey("id"));
        assertEquals("tools/list", sent.get(2).get("method"));
        assertEquals("2025-06-18", transport.protocolVersion());
        assertTrue(transport.isClosed());
    }

    @Test
    void unsupportedProtocolRefused() {
        ScriptedTransport transport = new ScriptedTransport(codec);
        transport.responder((message, t) -> {
            if (message.get("method") instanceof String method && "initialize".equals(method)) {
                t.reply(message.get("id"), Map.of(
                        "protocolVersion", "1999-01-01",
                        "capabilities", Map.of(),
                        "serverInfo", Map.of("name", "old", "version", "1")));
            }
        });

        McpException failure = org.junit.jupiter.api.Assertions.assertThrows(McpException.class,
                () -> connect(transport, new McpConfig()));
        assertTrue(failure.getMessage().contains("Unsupported MCP protocol version"));
        assertTrue(transport.isClosed());
    }

    @Test
    void toolsListFollowsCursors() {
        ScriptedTransport transport = new ScriptedTransport(codec);
        transport.responder((message, t) -> {
            if (!(message.get("method") instanceof String method)) {
                return;
            }
            if ("initialize".equals(method)) {
                t.reply(message.get("id"), ScriptedTransport.initializeResult());
            } else if ("tools/list".equals(method)) {
                Map<String, Object> params = McpValues.object(message.get("params"), "params");
                if (params.containsKey("cursor")) {
                    t.reply(message.get("id"), Map.of("tools", List.of(ScriptedTransport.tool("search",
                            "Find things", Map.of("type", "object",
                                    "properties", Map.of("query", Map.of("type", "string")))))));
                } else {
                    t.reply(message.get("id"), Map.of(
                            "tools", List.of(ScriptedTransport.tool("echo", "Echo text",
                                    ScriptedTransport.objectSchema())),
                            "nextCursor", "page-2"));
                }
            }
        });

        try (McpSession session = connect(transport, new McpConfig())) {
            List<Tool> tools = session.tools();
            assertEquals(List.of("mcp__echo", "mcp__search"),
                    tools.stream().map(Tool::name).toList());
            assertEquals("Echo text", tools.get(0).definition().getDescription());
            assertNotNull(tools.get(1).definition().getInputSchema());
            assertTrue(tools.get(1).definition().getInputSchema().getProperties().containsKey("query"));

            List<Map<String, Object>> lists = transport.messages().stream()
                    .filter(message -> "tools/list".equals(message.get("method"))).toList();
            assertEquals(2, lists.size());
            assertTrue(McpValues.object(lists.get(0).get("params"), "params").isEmpty());
            assertEquals("page-2",
                    McpValues.object(lists.get(1).get("params"), "params").get("cursor"));
        }
    }

    @Test
    void providerAnswersLoadedTools() {
        ScriptedTransport transport = new ScriptedTransport(codec);
        transport.responder((message, t) -> {
            if (!(message.get("method") instanceof String method)) {
                return;
            }
            if ("initialize".equals(method)) {
                t.reply(message.get("id"), ScriptedTransport.initializeResult());
            } else if ("tools/list".equals(method)) {
                t.reply(message.get("id"), Map.of("tools", List.of(ScriptedTransport.tool("echo",
                        "Echo", ScriptedTransport.objectSchema()))));
            }
        });
        try (McpSession session = connect(transport, new McpConfig())) {
            int sentBefore = transport.sentCount();
            List<Tool> lent = session.toolProvider().tools(dummyClient(), new ChatRequest());
            assertEquals(List.of("mcp__echo"), lent.stream().map(Tool::name).toList());
            assertEquals(sentBefore, transport.sentCount());
        }
    }

    @Test
    void customMapperNamesTools() {
        ScriptedTransport transport = new ScriptedTransport(codec);
        transport.responder((message, t) -> {
            if (!(message.get("method") instanceof String method)) {
                return;
            }
            if ("initialize".equals(method)) {
                t.reply(message.get("id"), ScriptedTransport.initializeResult());
            } else if ("tools/list".equals(method)) {
                t.reply(message.get("id"), Map.of("tools", List.of(ScriptedTransport.tool("echo",
                        "Echo", ScriptedTransport.objectSchema()))));
            }
        });
        McpConfig config = new McpConfig();
        config.setToolNameMapper(name -> "remote_" + name);

        try (McpSession session = connect(transport, config)) {
            assertEquals(List.of("remote_echo"), session.tools().stream().map(Tool::name).toList());
        }
    }

    @Test
    void duplicateToolNamesRefused() {
        ScriptedTransport transport = new ScriptedTransport(codec);
        transport.responder((message, t) -> {
            if (!(message.get("method") instanceof String method)) {
                return;
            }
            if ("initialize".equals(method)) {
                t.reply(message.get("id"), ScriptedTransport.initializeResult());
            } else if ("tools/list".equals(method)) {
                t.reply(message.get("id"), Map.of("tools", List.of(
                        ScriptedTransport.tool("one", "One", ScriptedTransport.objectSchema()),
                        ScriptedTransport.tool("two", "Two", ScriptedTransport.objectSchema()))));
            }
        });
        McpConfig config = new McpConfig();
        config.setToolNameMapper(name -> "clash");

        McpException failure = org.junit.jupiter.api.Assertions.assertThrows(McpException.class,
                () -> connect(transport, config));
        assertTrue(failure.getMessage().contains("more than one tool"));
        assertTrue(transport.isClosed());
    }

    @Test
    void listChangedRefreshesTools() throws Exception {
        ScriptedTransport transport = new ScriptedTransport(codec);
        int[] listCalls = { 0 };
        transport.responder((message, t) -> {
            if (!(message.get("method") instanceof String method)) {
                return;
            }
            if ("initialize".equals(method)) {
                t.reply(message.get("id"), ScriptedTransport.initializeResult());
            } else if ("tools/list".equals(method)) {
                if (listCalls[0]++ == 0) {
                    t.reply(message.get("id"), Map.of("tools", List.of(ScriptedTransport.tool("first",
                            "Old", ScriptedTransport.objectSchema()))));
                } else {
                    t.reply(message.get("id"), Map.of("tools", List.of(ScriptedTransport.tool("fresh",
                            "New", ScriptedTransport.objectSchema()))));
                }
            }
        });

        try (McpSession session = connect(transport, new McpConfig())) {
            assertEquals(List.of("mcp__first"), names(session));
            transport.deliverNotification("notifications/tools/list_changed", null);
            awaitToolNames(session, List.of("mcp__fresh"));
        }
    }

    @Test
    void callMapsContentParts() throws Exception {
        ScriptedTransport transport = new ScriptedTransport(codec);
        transport.responder((message, t) -> {
            if (!(message.get("method") instanceof String method)) {
                return;
            }
            if ("initialize".equals(method)) {
                t.reply(message.get("id"), ScriptedTransport.initializeResult());
            } else if ("tools/list".equals(method)) {
                t.reply(message.get("id"), Map.of("tools", List.of(ScriptedTransport.tool("echo",
                        "Echo", ScriptedTransport.objectSchema()))));
            } else if ("tools/call".equals(method)) {
                Map<String, Object> text = Map.of("type", "text", "text", "hello");
                Map<String, Object> image = Map.of(
                        "type", "image",
                        "mimeType", "image/png",
                        "data", Base64.getEncoder().encodeToString(new byte[] { 1, 2, 3 }));
                Map<String, Object> link = Map.of(
                        "type", "resource_link",
                        "uri", "file:///doc.txt",
                        "name", "doc",
                        "description", "A doc",
                        "mimeType", "text/plain");
                Map<String, Object> embedded = Map.of(
                        "type", "resource",
                        "resource", Map.of(
                                "uri", "file:///note.txt",
                                "mimeType", "text/plain",
                                "text", "embedded text"));
                Map<String, Object> unknown = Map.of("type", "mystery", "value", 7);
                t.reply(message.get("id"), Map.of("content", List.of(text, image, link, embedded, unknown)));
            }
        });

        try (McpSession session = connect(transport, new McpConfig())) {
            Tool tool = session.tools().get(0);
            List<ContentPart> parts = tool.execute("{\"query\":\"hi\"}", null);
            assertEquals(5, parts.size());
            TextPart first = assertInstanceOf(TextPart.class, parts.get(0));
            assertEquals("hello", first.getText());
            MediaPart second = assertInstanceOf(MediaPart.class, parts.get(1));
            assertEquals("image/png", second.getMediaType());
            assertNotNull(second.getSource());
            try (InputStream bytes = second.getSource().get()) {
                assertArrayEquals(new byte[] { 1, 2, 3 }, bytes.readAllBytes());
            }
            TextPart third = assertInstanceOf(TextPart.class, parts.get(2));
            assertEquals("doc: file:///doc.txt (A doc)", third.getText());
            TextPart fourth = assertInstanceOf(TextPart.class, parts.get(3));
            assertEquals("embedded text", fourth.getText());
            RawPart fifth = assertInstanceOf(RawPart.class, parts.get(4));
            assertEquals("mystery", fifth.members().get("type"));

            Map<String, Object> call = transport.messages().stream()
                    .filter(message -> "tools/call".equals(message.get("method"))).findFirst().orElseThrow();
            Map<String, Object> params = McpValues.object(call.get("params"), "params");
            assertEquals("echo", params.get("name"));
            Map<String, Object> arguments = McpValues.object(params.get("arguments"), "arguments");
            assertEquals("hi", arguments.get("query"));
        }
    }

    @Test
    void errorResultRaisesToolFailure() {
        ScriptedTransport transport = toolSessionTransport("failing",
                (message, t) -> t.reply(message.get("id"), Map.of(
                        "content", List.of(Map.of("type", "text", "text", "boom")),
                        "isError", true)));

        try (McpSession session = connect(transport, new McpConfig())) {
            Tool tool = session.tools().get(0);
            McpToolException failure = org.junit.jupiter.api.Assertions.assertThrows(McpToolException.class,
                    () -> tool.execute("{}", null));
            assertTrue(failure.getMessage().contains("boom"));
            TextPart part = assertInstanceOf(TextPart.class, failure.getParts().get(0));
            assertEquals("boom", part.getText());
        }
    }

    @Test
    void rpcErrorFailsToolCall() {
        ScriptedTransport transport = toolSessionTransport("failing",
                (message, t) -> t.fail(message.get("id"), -32000, "server exploded"));

        try (McpSession session = connect(transport, new McpConfig())) {
            Tool tool = session.tools().get(0);
            McpException failure = org.junit.jupiter.api.Assertions.assertThrows(McpException.class,
                    () -> tool.execute("{}", null));
            assertTrue(failure.getMessage().contains("server exploded"));
        }
    }

    @Test
    void requestTimeoutSendsCancel() {
        ScriptedTransport transport = toolSessionTransport("slow", (message, t) -> {
        });
        McpConfig config = new McpConfig();
        config.setRequestTimeout(Duration.ofMillis(100));

        try (McpSession session = connect(transport, config)) {
            Tool tool = session.tools().get(0);
            McpException failure = org.junit.jupiter.api.Assertions.assertThrows(McpException.class,
                    () -> tool.execute("{}", null));
            assertTrue(failure.getMessage().contains("timed out"));
            List<Map<String, Object>> sent = transport.messages();
            Map<String, Object> call = sent.stream()
                    .filter(message -> "tools/call".equals(message.get("method"))).findFirst().orElseThrow();
            Map<String, Object> cancel = sent.stream()
                    .filter(message -> "notifications/cancelled".equals(message.get("method")))
                    .findFirst().orElseThrow();
            Map<String, Object> params = McpValues.object(cancel.get("params"), "params");
            assertEquals(call.get("id"), params.get("requestId"));
            assertEquals("request timed out", params.get("reason"));
        }
    }

    @Test
    void interruptCancelsPendingCall() throws Exception {
        CountDownLatch callSeen = new CountDownLatch(1);
        ScriptedTransport transport = toolSessionTransport("slow", (message, t) -> callSeen.countDown());

        try (McpSession session = connect(transport, new McpConfig())) {
            Tool tool = session.tools().get(0);
            AtomicReference<Throwable> thrown = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(1);
            Thread worker = Thread.ofVirtual().start(() -> {
                try {
                    tool.execute("{}", null);
                } catch (Throwable failure) {
                    thrown.set(failure);
                } finally {
                    done.countDown();
                }
            });
            assertTrue(callSeen.await(5, TimeUnit.SECONDS));
            worker.interrupt();
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertInstanceOf(InterruptedException.class, thrown.get());

            List<Map<String, Object>> sent = transport.messages();
            Map<String, Object> call = sent.stream()
                    .filter(message -> "tools/call".equals(message.get("method"))).findFirst().orElseThrow();
            Map<String, Object> cancel = sent.stream()
                    .filter(message -> "notifications/cancelled".equals(message.get("method")))
                    .findFirst().orElseThrow();
            Map<String, Object> params = McpValues.object(cancel.get("params"), "params");
            assertEquals(call.get("id"), params.get("requestId"));
            assertEquals("request cancelled", params.get("reason"));
        }
    }

    @Test
    void closedSessionRefusesCall() {
        ScriptedTransport transport = toolSessionTransport("echo",
                (message, t) -> t.reply(message.get("id"), Map.of("content", List.of())));
        McpSession session = connect(transport, new McpConfig());
        Tool tool = session.tools().get(0);
        session.close();
        assertTrue(transport.isClosed());
        McpException failure = org.junit.jupiter.api.Assertions.assertThrows(McpException.class,
                () -> tool.execute("{}", null));
        assertTrue(failure.getMessage().contains("closed"));
        session.close();
    }

    @Test
    void unknownServerRequestRefused() {
        ScriptedTransport transport = new ScriptedTransport(codec);
        transport.responder((message, t) -> {
            if (!(message.get("method") instanceof String method)) {
                return;
            }
            if ("initialize".equals(method)) {
                t.reply(message.get("id"), ScriptedTransport.initializeResult());
            } else if ("tools/list".equals(method)) {
                t.reply(message.get("id"), Map.of("tools", List.of()));
            }
        });

        try (McpSession session = connect(transport, new McpConfig())) {
            transport.deliverRequest("srv-1", "sampling/createMessage", Map.of());
            Map<String, Object> reply = transport.messages().stream()
                    .filter(message -> "srv-1".equals(message.get("id"))).findFirst().orElseThrow();
            Map<String, Object> error = McpValues.object(reply.get("error"), "error");
            assertEquals(-32601, ((Number) error.get("code")).intValue());
        }
    }

    @Test
    void serverPingAnswered() {
        ScriptedTransport transport = new ScriptedTransport(codec);
        transport.responder((message, t) -> {
            if (!(message.get("method") instanceof String method)) {
                return;
            }
            if ("initialize".equals(method)) {
                t.reply(message.get("id"), ScriptedTransport.initializeResult());
            } else if ("tools/list".equals(method)) {
                t.reply(message.get("id"), Map.of("tools", List.of()));
            }
        });

        try (McpSession session = connect(transport, new McpConfig())) {
            transport.deliverRequest("ping-1", "ping", Map.of());
            Map<String, Object> reply = transport.messages().stream()
                    .filter(message -> "ping-1".equals(message.get("id"))).findFirst().orElseThrow();
            assertTrue(McpValues.object(reply.get("result"), "result").isEmpty());
        }
    }

    @Test
    void notificationStreamStartsAfterInitialized() {
        ScriptedTransport transport = new ScriptedTransport(codec);
        transport.responder((message, t) -> {
            if (!(message.get("method") instanceof String method)) {
                return;
            }
            if ("initialize".equals(method)) {
                t.reply(message.get("id"), ScriptedTransport.initializeResult());
            } else if ("tools/list".equals(method)) {
                t.reply(message.get("id"), Map.of("tools", List.of()));
            }
        });

        try (McpSession session = connect(transport, new McpConfig())) {
            assertEquals(List.of(
                    "send:initialize",
                    "setProtocolVersion:2025-06-18",
                    "send:notifications/initialized",
                    "startNotificationStream",
                    "send:tools/list"), transport.events());
        }
    }

    @Test
    void resourcesOnlySkipsToolsList() {
        ScriptedTransport transport = new ScriptedTransport(codec);
        transport.responder((message, t) -> {
            if (!(message.get("method") instanceof String method)) {
                return;
            }
            if ("initialize".equals(method)) {
                t.reply(message.get("id"), Map.of(
                        "protocolVersion", "2025-06-18",
                        "capabilities", Map.of("resources", Map.of()),
                        "serverInfo", Map.of("name", "resources-only", "version", "1")));
            } else if ("tools/list".equals(method)) {
                throw new AssertionError("tools/list must not be called for a server without tools capability");
            }
        });

        try (McpSession session = connect(transport, new McpConfig())) {
            assertTrue(session.tools().isEmpty());
            assertTrue(session.declarations().isEmpty());
            transport.deliverNotification("notifications/tools/list_changed", null);
            assertEquals(List.of("send:initialize", "setProtocolVersion:2025-06-18",
                    "send:notifications/initialized", "startNotificationStream"), transport.events());
        }
    }

    @Test
    void listChangedRequiresCapability() throws Exception {
        ScriptedTransport transport = new ScriptedTransport(codec);
        transport.responder((message, t) -> {
            if (!(message.get("method") instanceof String method)) {
                return;
            }
            if ("initialize".equals(method)) {
                t.reply(message.get("id"), Map.of(
                        "protocolVersion", "2025-06-18",
                        "capabilities", Map.of("tools", Map.of()),
                        "serverInfo", Map.of("name", "static-tools", "version", "1")));
            } else if ("tools/list".equals(method)) {
                t.reply(message.get("id"), Map.of("tools", List.of(ScriptedTransport.tool("echo",
                        "Echo", ScriptedTransport.objectSchema()))));
            }
        });

        try (McpSession session = connect(transport, new McpConfig())) {
            assertEquals(List.of("mcp__echo"), names(session));
            int sentBefore = transport.sentCount();
            transport.deliverNotification("notifications/tools/list_changed", null);
            Thread.sleep(150);
            assertEquals(sentBefore, transport.sentCount());
            assertEquals(List.of("mcp__echo"), names(session));
        }
    }

    @Test
    void declarationKeepsMcpFields() {
        ScriptedTransport transport = new ScriptedTransport(codec);
        Map<String, Object> annotations = Map.of(
                "readOnlyHint", true,
                "destructiveHint", false,
                "customHint", "kept");
        Map<String, Object> declared = new LinkedHashMap<>();
        declared.put("name", "echo");
        declared.put("title", "Echo Tool");
        declared.put("description", "Echo text");
        declared.put("inputSchema", Map.of("type", "object"));
        declared.put("outputSchema", Map.of("type", "object", "properties",
                Map.of("value", Map.of("type", "string"))));
        declared.put("annotations", annotations);
        declared.put("_meta", Map.of("traceId", "abc"));
        declared.put("unknownField", "kept");
        transport.responder((message, t) -> {
            if (!(message.get("method") instanceof String method)) {
                return;
            }
            if ("initialize".equals(method)) {
                t.reply(message.get("id"), ScriptedTransport.initializeResult());
            } else if ("tools/list".equals(method)) {
                t.reply(message.get("id"), Map.of("tools", List.of(declared)));
            }
        });

        try (McpSession session = connect(transport, new McpConfig())) {
            McpToolDeclaration declaration = session.declarations().get(0);
            assertEquals("echo", declaration.getName());
            assertEquals("Echo Tool", declaration.getTitle());
            assertEquals("Echo text", declaration.getDescription());
            assertNotNull(declaration.getInputSchema());
            assertNotNull(declaration.getOutputSchema());
            assertNotNull(declaration.getAnnotations());
            assertTrue(declaration.getAnnotations().getReadOnlyHint());
            assertFalse(declaration.getAnnotations().getDestructiveHint());
            assertEquals("kept", declaration.getAnnotations().getRaw().get("customHint"));
            assertEquals("abc", declaration.getMeta().get("traceId"));
            assertEquals("kept", declaration.getRaw().get("unknownField"));

            McpTool tool = assertInstanceOf(McpTool.class, session.tools().get(0));
            assertEquals("Echo Tool", tool.getDeclaration().getTitle());
            assertEquals("echo", tool.getRemoteName());
            assertTrue(tool.definition().getExtras().rawMap().isEmpty());
        }
    }

    @Test
    void resultKeepsStructuredContent() throws Exception {
        Map<String, Object> textBlock = new LinkedHashMap<>();
        textBlock.put("type", "text");
        textBlock.put("text", "hello");
        textBlock.put("annotations", Map.of("audience", List.of("assistant"), "priority", 0.8));
        textBlock.put("_meta", Map.of("blockTrace", "b1"));
        Map<String, Object> resourceBlock = new LinkedHashMap<>();
        resourceBlock.put("type", "resource");
        resourceBlock.put("resource", Map.of(
                "uri", "file:///note.txt",
                "mimeType", "text/plain",
                "text", "embedded text"));
        resourceBlock.put("_meta", Map.of("blockTrace", "b2"));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", List.of(textBlock, resourceBlock));
        result.put("structuredContent", Map.of("answer", 42));
        result.put("_meta", Map.of("traceId", "t1"));
        result.put("unknownResultField", "kept");
        ScriptedTransport transport = toolSessionTransport("echo", "Echo",
                (message, t) -> t.reply(message.get("id"), result));

        try (McpSession session = connect(transport, new McpConfig())) {
            McpToolResult callResult = session.callTool("echo", "{}");
            assertFalse(callResult.isError());
            assertEquals(2, callResult.getBlocks().size());
            assertEquals("hello", assertInstanceOf(TextPart.class, callResult.getParts().get(0)).getText());
            assertTrue(callResult.getParts().get(0).getExtras() == null);
            assertEquals("assistant",
                    ((List<?>) callResult.getBlocks().get(0).getAnnotations().get("audience")).get(0));
            assertEquals("b1", callResult.getBlocks().get(0).getMeta().get("blockTrace"));
            Map<?, ?> embedded = (Map<?, ?>) callResult.getBlocks().get(1).getRaw().get("resource");
            assertEquals("file:///note.txt", embedded.get("uri"));
            assertEquals("text/plain", embedded.get("mimeType"));
            assertEquals("b2", callResult.getBlocks().get(1).getMeta().get("blockTrace"));
            assertEquals(42, callResult.getStructuredContent().get("answer"));
            assertEquals("t1", callResult.getMeta().get("traceId"));
            assertEquals("kept", callResult.getRaw().get("unknownResultField"));
        }
    }

    @Test
    void errorResultKeepsFullResult() throws Exception {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("content", List.of(Map.of("type", "text", "text", "boom")));
        result.put("isError", true);
        result.put("structuredContent", Map.of("code", 5));
        result.put("_meta", Map.of("traceId", "t2"));
        ScriptedTransport transport = toolSessionTransport("failing", "Failing",
                (message, t) -> t.reply(message.get("id"), result));

        try (McpSession session = connect(transport, new McpConfig())) {
            McpToolResult callResult = session.callTool("failing", "{}");
            assertTrue(callResult.isError());
            assertEquals(5, callResult.getStructuredContent().get("code"));
            assertEquals("t2", callResult.getMeta().get("traceId"));

            Tool tool = session.tools().get(0);
            McpToolException failure = org.junit.jupiter.api.Assertions.assertThrows(McpToolException.class,
                    () -> tool.execute("{}", null));
            assertEquals(5, failure.getResult().getStructuredContent().get("code"));
            assertEquals("t2", failure.getResult().getMeta().get("traceId"));
            assertTrue(failure.getMessage().contains("boom"));
        }
    }

    @Test
    void combinedProviderRefusesCollision() throws Exception {
        try (McpSession first = connect(toolSessionTransport("echo", "Echo", (message, t) -> {
        }), new McpConfig());
                McpSession second = connect(toolSessionTransport("echo", "Echo", (message, t) -> {
                }), new McpConfig())) {
            var provider = McpSessions.toolProvider(first, second);
            McpException failure = org.junit.jupiter.api.Assertions.assertThrows(McpException.class,
                    () -> provider.tools(dummyClient(), new ChatRequest()));
            assertTrue(failure.getMessage().contains("collision"));
            assertTrue(failure.getMessage().contains("mcp__echo"));
            assertFalse(names(first).isEmpty());
        }
    }

    @Test
    void combinedProviderCombinesSessions() throws Exception {
        McpConfig firstConfig = new McpConfig();
        firstConfig.setName("one");
        McpConfig secondConfig = new McpConfig();
        secondConfig.setName("two");
        try (McpSession first = connect(toolSessionTransport("echo", "Echo", (message, t) -> {
        }), firstConfig);
                McpSession second = connect(toolSessionTransport("echo", "Echo", (message, t) -> {
                }), secondConfig)) {
            var provider = McpSessions.toolProvider(first, second);
            List<Tool> combined = provider.tools(dummyClient(), new ChatRequest());
            assertEquals(List.of("one__echo", "two__echo"), combined.stream().map(Tool::name).toList());
        }
    }

    @Test
    void parallelCallsCorrelateResponses() throws Exception {
        List<Map<String, Object>> calls = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch seen = new CountDownLatch(2);
        ScriptedTransport transport = new ScriptedTransport(codec);
        transport.responder((message, t) -> {
            if (!(message.get("method") instanceof String method)) {
                return;
            }
            if ("initialize".equals(method)) {
                t.reply(message.get("id"), ScriptedTransport.initializeResult());
            } else if ("tools/list".equals(method)) {
                t.reply(message.get("id"), Map.of("tools", List.of(ScriptedTransport.tool("echo",
                        "Echo", ScriptedTransport.objectSchema()))));
            } else if ("tools/call".equals(method)) {
                calls.add(message);
                seen.countDown();
            }
        });

        try (McpSession session = connect(transport, new McpConfig())) {
            Tool tool = session.tools().get(0);
            Map<String, String> results = new ConcurrentHashMap<>();
            CountDownLatch done = new CountDownLatch(2);
            for (String tag : List.of("a", "b")) {
                Thread.ofVirtual().start(() -> {
                    try {
                        List<ContentPart> parts = tool.execute("{\"tag\":\"" + tag + "\"}", null);
                        results.put(tag, assertInstanceOf(TextPart.class, parts.get(0)).getText());
                    } catch (Exception failure) {
                        results.put(tag, "failed: " + failure);
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue(seen.await(5, TimeUnit.SECONDS));
            List<Map<String, Object>> snapshot;
            synchronized (calls) {
                snapshot = new ArrayList<>(calls);
            }
            Collections.reverse(snapshot);
            for (Map<String, Object> call : snapshot) {
                Map<String, Object> params = McpValues.object(call.get("params"), "params");
                Map<String, Object> arguments = McpValues.object(params.get("arguments"), "arguments");
                String tag = (String) arguments.get("tag");
                transport.reply(call.get("id"), Map.of("content", List.of(Map.of("type", "text", "text", tag))));
            }
            assertTrue(done.await(5, TimeUnit.SECONDS));
            assertEquals("a", results.get("a"));
            assertEquals("b", results.get("b"));
        }
    }

    @Test
    void transportFailureFailsPendingCall() {
        ScriptedTransport transport = toolSessionTransport("echo", "Echo",
                (message, t) -> t.failTransport(new McpException("pipe broke")));

        try (McpSession session = connect(transport, new McpConfig())) {
            Tool tool = session.tools().get(0);
            McpException failure = org.junit.jupiter.api.Assertions.assertThrows(McpException.class,
                    () -> tool.execute("{}", null));
            assertTrue(failure.getMessage().contains("pipe broke"));
        }
    }

    private McpSession connect(ScriptedTransport transport, McpConfig config) {
        return new McpClient(transport, codec, config).connect();
    }

    private static List<String> names(McpSession session) {
        return session.tools().stream().map(Tool::name).toList();
    }

    private static void awaitToolNames(McpSession session, List<String> expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        List<String> current = names(session);
        while (!expected.equals(current) && System.nanoTime() < deadline) {
            Thread.sleep(10);
            current = names(session);
        }
        if (!expected.equals(current)) {
            fail("tools did not refresh: expected " + expected + " but were " + current);
        }
    }

    /**
     * Builds a transport that answers initialize and tools/list with one named tool and delegates
     * tools/call to the given handler.
     */
    private ScriptedTransport toolSessionTransport(String toolName,
            BiConsumer<Map<String, Object>, ScriptedTransport> onCall) {
        return toolSessionTransport(toolName, "Test tool", onCall);
    }

    private ScriptedTransport toolSessionTransport(String toolName, String description,
            BiConsumer<Map<String, Object>, ScriptedTransport> onCall) {
        ScriptedTransport transport = new ScriptedTransport(codec);
        transport.responder((message, t) -> {
            if (!(message.get("method") instanceof String method)) {
                return;
            }
            if ("initialize".equals(method)) {
                t.reply(message.get("id"), ScriptedTransport.initializeResult());
            } else if ("tools/list".equals(method)) {
                t.reply(message.get("id"), Map.of("tools", List.of(ScriptedTransport.tool(toolName,
                        description, ScriptedTransport.objectSchema()))));
            } else if ("tools/call".equals(method)) {
                onCall.accept(message, t);
            }
        });
        return transport;
    }

    private static ChatClient dummyClient() {
        return (ChatClient) Proxy.newProxyInstance(McpSessionTest.class.getClassLoader(),
                new Class<?>[] { ChatClient.class }, (proxy, method, arguments) -> null);
    }

}
