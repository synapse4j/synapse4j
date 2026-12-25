package io.github.synapse4j.mcp.http;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.github.synapse4j.data.ContentPart;
import io.github.synapse4j.data.TextPart;
import io.github.synapse4j.http.DefaultHttpResponse;
import io.github.synapse4j.http.HttpBody;
import io.github.synapse4j.http.HttpClient;
import io.github.synapse4j.http.HttpOptions;
import io.github.synapse4j.http.HttpRequest;
import io.github.synapse4j.http.HttpResponse;
import io.github.synapse4j.jackson.JacksonJsonCodec;
import io.github.synapse4j.mcp.McpClient;
import io.github.synapse4j.mcp.McpConfig;
import io.github.synapse4j.mcp.McpException;
import io.github.synapse4j.mcp.McpSession;
import io.github.synapse4j.mcp.McpSessionExpiredException;
import io.github.synapse4j.tool.Tool;

class StreamableHttpTransportTest {

    /** One request the stub saw, with its body already read as text. */
    record RecordedRequest(String method, String url, Map<String, List<String>> headers, String body) {
    }

    /** What the stub answers for one request. */
    @FunctionalInterface
    interface Responder {
        DefaultHttpResponse answer(String method, HttpRequest request, @Nullable Map<String, Object> message);
    }

    /** An HttpClient that records requests and answers from a responder. */
    static final class StubHttpClient implements HttpClient {

        private final JacksonJsonCodec codec;

        private final Responder responder;

        private final List<RecordedRequest> requests = Collections.synchronizedList(new ArrayList<>());

        private final CountDownLatch getSeen = new CountDownLatch(1);

        private final CountDownLatch deleteSeen = new CountDownLatch(1);

        StubHttpClient(JacksonJsonCodec codec, Responder responder) {
            this.codec = codec;
            this.responder = responder;
        }

        @Override
        public HttpResponse send(HttpRequest request) {
            String body = readBody(request);
            Map<String, Object> message = body == null || body.isBlank() ? null : parse(codec, body);
            Map<String, List<String>> headers = new LinkedHashMap<>();
            request.getHeaders().forEach((name, values) -> headers.put(name, List.copyOf(values)));
            requests.add(new RecordedRequest(request.getMethod(), request.getUrl(), headers, body));
            if ("GET".equals(request.getMethod())) {
                getSeen.countDown();
            }
            if ("DELETE".equals(request.getMethod())) {
                deleteSeen.countDown();
            }
            DefaultHttpResponse response = responder.answer(request.getMethod(), request, message);
            response.setOptions(HttpOptions.effective(request.getOptions(), HttpOptions.defaults()));
            return response;
        }

        List<RecordedRequest> requests() {
            synchronized (requests) {
                return List.copyOf(requests);
            }
        }

        RecordedRequest awaitBodyContaining(String fragment) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                for (RecordedRequest request : requests()) {
                    if (request.body() != null && request.body().contains(fragment)) {
                        return request;
                    }
                }
                Thread.sleep(10);
            }
            fail("no request body contained " + fragment);
            return null;
        }

        private static String readBody(HttpRequest request) {
            HttpBody body = request.getBody();
            if (body == null) {
                return null;
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try {
                body.writeTo(out);
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
            return new String(out.toByteArray(), UTF_8);
        }
    }

    /** A body that blocks until closed, standing in for a stalled response. */
    static final class BlockingInputStream extends InputStream {

        private final CountDownLatch closed = new CountDownLatch(1);

        private volatile boolean closeCalled;

        @Override
        public int read() throws IOException {
            try {
                closed.await();
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("interrupted while waiting on stalled body");
            }
            return -1;
        }

        @Override
        public void close() {
            closeCalled = true;
            closed.countDown();
        }

        boolean wasClosed() {
            return closeCalled;
        }
    }

    private JacksonJsonCodec codec;

    @BeforeEach
    void setUp() {
        codec = new JacksonJsonCodec();
    }

    @Test
    void httpSessionCarriesHeaders() throws Exception {
        StubHttpClient http = new StubHttpClient(codec, (method, request, message) -> {
            if ("GET".equals(method)) {
                return response(405, null, "");
            }
            if ("DELETE".equals(method)) {
                return response(200, null, "");
            }
            String rpcMethod = (String) Objects.requireNonNull(message).get("method");
            if ("initialize".equals(rpcMethod)) {
                DefaultHttpResponse response = response(200, "application/json; charset=utf-8",
                        codec.encode(Map.of(
                                "jsonrpc", "2.0",
                                "id", message.get("id"),
                                "result", Map.of(
                                        "protocolVersion", "2025-06-18",
                                        "capabilities", Map.of("tools", Map.of()),
                                        "serverInfo", Map.of("name", "test", "version", "1")))));
                response.getHeaders().put("mcp-session-id", List.of("sess-1"));
                return response;
            }
            if ("notifications/initialized".equals(rpcMethod)) {
                return response(202, null, "");
            }
            if ("tools/list".equals(rpcMethod)) {
                String payload = codec.encode(Map.of(
                        "jsonrpc", "2.0",
                        "id", message.get("id"),
                        "result", Map.of("tools", List.of(Map.of(
                                "name", "echo",
                                "description", "Echo",
                                "inputSchema", Map.of("type", "object"))))));
                return response(200, "text/event-stream", "event: message\ndata: " + payload + "\n\n");
            }
            throw new AssertionError("unexpected message: " + message);
        });
        McpConfig config = new McpConfig();
        config.setName("srv");
        config.setUrl("https://mcp.test/mcp");
        config.getHeaders().put("Authorization", "Bearer token");

        McpSession session = McpClient.http(http, codec, config).connect();
        try {
            assertEquals(1, session.tools().size());
            assertEquals("srv__echo", session.tools().get(0).name());
            assertTrue(http.getSeen.await(5, TimeUnit.SECONDS));
        } finally {
            session.close();
        }
        assertTrue(http.deleteSeen.await(5, TimeUnit.SECONDS));

        List<RecordedRequest> requests = http.requests();
        RecordedRequest init = requests.stream()
                .filter(request -> request.body() != null && request.body().contains("\"initialize\""))
                .findFirst().orElseThrow();
        assertEquals("POST", init.method());
        assertEquals("https://mcp.test/mcp", init.url());
        assertEquals(List.of("application/json"), init.headers().get("Content-Type"));
        assertEquals(List.of("application/json, text/event-stream"), init.headers().get("Accept"));
        assertEquals(List.of("Bearer token"), init.headers().get("Authorization"));
        assertFalse(init.headers().containsKey("Mcp-Session-Id"));
        assertFalse(init.headers().containsKey("MCP-Protocol-Version"));

        RecordedRequest initialized = requests.stream()
                .filter(request -> request.body() != null
                        && request.body().contains("\"notifications/initialized\""))
                .findFirst().orElseThrow();
        assertEquals(List.of("sess-1"), initialized.headers().get("Mcp-Session-Id"));
        assertEquals(List.of("2025-06-18"), initialized.headers().get("MCP-Protocol-Version"));

        RecordedRequest list = requests.stream()
                .filter(request -> request.body() != null && request.body().contains("\"tools/list\""))
                .findFirst().orElseThrow();
        assertEquals(List.of("sess-1"), list.headers().get("Mcp-Session-Id"));
        assertEquals(List.of("2025-06-18"), list.headers().get("MCP-Protocol-Version"));

        int initializedIndex = requests.indexOf(initialized);
        int getIndex = -1;
        RecordedRequest get = null;
        for (int index = 0; index < requests.size(); index++) {
            if ("GET".equals(requests.get(index).method())) {
                get = requests.get(index);
                getIndex = index;
                break;
            }
        }
        if (get == null) {
            fail("GET notification stream request was not recorded");
        }
        assertTrue(initializedIndex < getIndex);
        assertEquals(List.of("text/event-stream"), get.headers().get("Accept"));
        assertEquals(List.of("sess-1"), get.headers().get("Mcp-Session-Id"));
        assertEquals(List.of("2025-06-18"), get.headers().get("MCP-Protocol-Version"));

        RecordedRequest delete = requests.stream()
                .filter(request -> "DELETE".equals(request.method())).findFirst().orElseThrow();
        assertEquals(List.of("sess-1"), delete.headers().get("Mcp-Session-Id"));
        assertEquals(List.of("2025-06-18"), delete.headers().get("MCP-Protocol-Version"));
    }

    @Test
    void httpErrorStatusFailsConnect() {
        StubHttpClient http = new StubHttpClient(codec,
                (method, request, message) -> response(500, "text/plain", "oops"));
        McpConfig config = new McpConfig();
        config.setUrl("https://mcp.test/mcp");

        McpException failure = assertThrows(McpException.class,
                () -> McpClient.http(http, codec, config).connect());

        assertTrue(failure.getMessage().contains("500"));
        assertTrue(failure.getMessage().contains("oops"));
        assertEquals(1, http.requests().size());
    }

    @Test
    void missingUrlRefused() {
        StubHttpClient http = new StubHttpClient(codec,
                (method, request, message) -> response(200, "application/json", "{}"));

        assertThrows(IllegalArgumentException.class,
                () -> McpClient.http(http, codec, new McpConfig()));
    }

    @Test
    void stalledJsonTimeoutCancels() throws Exception {
        assertStalledResponseCancelled("application/json");
    }

    @Test
    void stalledSseTimeoutCancels() throws Exception {
        assertStalledResponseCancelled("text/event-stream");
    }

    private void assertStalledResponseCancelled(String contentType) throws Exception {
        BlockingInputStream blocking = new BlockingInputStream();
        StubHttpClient http = new StubHttpClient(codec, (method, request, message) -> {
            if ("GET".equals(method)) {
                return response(405, null, "");
            }
            if ("DELETE".equals(method)) {
                return response(200, null, "");
            }
            String rpcMethod = (String) Objects.requireNonNull(message).get("method");
            if ("initialize".equals(rpcMethod)) {
                DefaultHttpResponse response = response(200, "application/json", initializeResponse(message));
                response.getHeaders().put("mcp-session-id", List.of("sess-1"));
                return response;
            }
            if ("notifications/initialized".equals(rpcMethod) || "notifications/cancelled".equals(rpcMethod)) {
                return response(202, null, "");
            }
            if ("tools/list".equals(rpcMethod)) {
                return response(200, "application/json", toolsResponse(message, "echo"));
            }
            if ("tools/call".equals(rpcMethod)) {
                return response(200, contentType, blocking);
            }
            throw new AssertionError("unexpected message: " + message);
        });
        McpConfig config = new McpConfig();
        config.setUrl("https://mcp.test/mcp");
        config.setRequestTimeout(Duration.ofMillis(150));

        try (McpSession session = McpClient.http(http, codec, config).connect()) {
            Tool tool = session.tools().get(0);
            McpException failure = assertThrows(McpException.class, () -> tool.execute("{}", null));
            assertTrue(failure.getMessage().contains("timed out"));
            assertTrue(blocking.wasClosed());
            RecordedRequest call = http.awaitBodyContaining("\"tools/call\"");
            RecordedRequest cancelled = http.awaitBodyContaining("\"notifications/cancelled\"");
            Map<String, Object> callMessage = parse(codec, call.body());
            Map<String, Object> cancelMessage = parse(codec, cancelled.body());
            @SuppressWarnings("unchecked")
            Map<String, Object> params = (Map<String, Object>) cancelMessage.get("params");
            assertEquals(callMessage.get("id"), params.get("requestId"));
            assertEquals("request timed out", params.get("reason"));
        }
    }

    @Test
    void largeResultAcceptedByDefault() throws Exception {
        String text = "x".repeat(300 * 1024);
        StubHttpClient http = simpleToolServer("echo", block -> response(200, "text/event-stream",
                "event: message\ndata: " + codec.encode(Map.of(
                        "jsonrpc", "2.0",
                        "id", block,
                        "result", Map.of("content", List.of(Map.of("type", "text", "text", text))))) + "\n\n"));
        McpConfig config = new McpConfig();
        config.setUrl("https://mcp.test/mcp");

        try (McpSession session = McpClient.http(http, codec, config).connect()) {
            List<ContentPart> parts = session.tools().get(0).execute("{}", null);
            TextPart part = assertInstanceOf(TextPart.class, parts.get(0));
            assertEquals(text.length(), part.getText().length());
        }
    }

    @Test
    void oversizedJsonBodyRefused() {
        String text = "x".repeat(2000);
        StubHttpClient http = simpleToolServer("echo", block -> response(200, "application/json",
                codec.encode(Map.of("jsonrpc", "2.0", "id", block,
                        "result", Map.of("content", List.of(Map.of("type", "text", "text", text)))))));
        McpConfig config = new McpConfig();
        config.setUrl("https://mcp.test/mcp");
        config.setMaxMessageBytes(512);

        try (McpSession session = McpClient.http(http, codec, config).connect()) {
            McpException failure = assertThrows(McpException.class,
                    () -> session.tools().get(0).execute("{}", null));
            assertTrue(failure.getMessage().contains("exceeds 512 bytes"));
        }
    }

    @Test
    void oversizedSseFrameRefused() {
        String text = "x".repeat(2000);
        StubHttpClient http = simpleToolServer("echo", block -> response(200, "text/event-stream",
                "event: message\ndata: " + codec.encode(Map.of(
                        "jsonrpc", "2.0",
                        "id", block,
                        "result", Map.of("content", List.of(Map.of("type", "text", "text", text))))) + "\n\n"));
        McpConfig config = new McpConfig();
        config.setUrl("https://mcp.test/mcp");
        config.setMaxMessageBytes(512);

        try (McpSession session = McpClient.http(http, codec, config).connect()) {
            McpException failure = assertThrows(McpException.class,
                    () -> session.tools().get(0).execute("{}", null));
            assertTrue(failure.getMessage().contains("exceeded the 512 byte budget"));
        }
    }

    @Test
    void expiredSessionNotRetried() throws Exception {
        AtomicInteger initializations = new AtomicInteger();
        StubHttpClient http = new StubHttpClient(codec, (method, request, message) -> {
            if ("GET".equals(method)) {
                return response(405, null, "");
            }
            if ("DELETE".equals(method)) {
                return response(200, null, "");
            }
            String rpcMethod = (String) Objects.requireNonNull(message).get("method");
            if ("initialize".equals(rpcMethod)) {
                int session = initializations.incrementAndGet();
                DefaultHttpResponse response = response(200, "application/json",
                        initializeResponse(message));
                response.getHeaders().put("mcp-session-id", List.of("sess-" + session));
                return response;
            }
            if ("notifications/initialized".equals(rpcMethod) || "notifications/cancelled".equals(rpcMethod)) {
                return response(202, null, "");
            }
            if ("tools/list".equals(rpcMethod)) {
                return response(200, "application/json", toolsResponse(message, "echo"));
            }
            if ("tools/call".equals(rpcMethod)) {
                List<String> session = request.getHeaders().get("Mcp-Session-Id");
                if (List.of("sess-1").equals(session)) {
                    return response(404, "text/plain", "gone");
                }
                return response(200, "application/json", codec.encode(Map.of(
                        "jsonrpc", "2.0",
                        "id", message.get("id"),
                        "result", Map.of("content", List.of(Map.of("type", "text", "text", "ok"))))));
            }
            throw new AssertionError("unexpected message: " + message);
        });
        McpConfig config = new McpConfig();
        config.setUrl("https://mcp.test/mcp");
        McpClient client = McpClient.http(http, codec, config);

        McpSession first = client.connect();
        Tool firstTool = first.tools().get(0);
        assertThrows(McpSessionExpiredException.class, () -> firstTool.execute("{}", null));
        long toolCalls = http.requests().stream()
                .filter(request -> request.body() != null && request.body().contains("\"tools/call\"")).count();
        assertEquals(1, toolCalls);
        assertThrows(McpSessionExpiredException.class, () -> firstTool.execute("{}", null));
        toolCalls = http.requests().stream()
                .filter(request -> request.body() != null && request.body().contains("\"tools/call\"")).count();
        assertEquals(1, toolCalls);
        first.close();
        first.close();

        McpSession second = client.connect();
        try {
            List<ContentPart> parts = second.tools().get(0).execute("{}", null);
            assertEquals("ok", assertInstanceOf(TextPart.class, parts.get(0)).getText());
            assertTrue(http.requests().stream()
                    .anyMatch(request -> request.body() != null
                            && request.body().contains("\"tools/call\"")
                            && List.of("sess-2").equals(request.headers().get("Mcp-Session-Id"))));
        } finally {
            second.close();
        }
    }

    @Test
    void initial404IsHttpError() {
        StubHttpClient http = new StubHttpClient(codec,
                (method, request, message) -> response(404, "text/plain", "no such endpoint"));
        McpConfig config = new McpConfig();
        config.setUrl("https://mcp.test/mcp");

        McpException failure = assertThrows(McpException.class,
                () -> McpClient.http(http, codec, config).connect());

        assertFalse(failure instanceof McpSessionExpiredException);
        assertTrue(failure.getMessage().contains("404"));
        assertEquals(1, http.requests().size());
    }

    private StubHttpClient simpleToolServer(String toolName,
            java.util.function.Function<String, DefaultHttpResponse> call) {
        return new StubHttpClient(codec, (method, request, message) -> {
            if ("GET".equals(method)) {
                return response(405, null, "");
            }
            if ("DELETE".equals(method)) {
                return response(200, null, "");
            }
            String rpcMethod = (String) Objects.requireNonNull(message).get("method");
            if ("initialize".equals(rpcMethod)) {
                DefaultHttpResponse response = response(200, "application/json", initializeResponse(message));
                response.getHeaders().put("mcp-session-id", List.of("sess-1"));
                return response;
            }
            if ("notifications/initialized".equals(rpcMethod) || "notifications/cancelled".equals(rpcMethod)) {
                return response(202, null, "");
            }
            if ("tools/list".equals(rpcMethod)) {
                return response(200, "application/json", toolsResponse(message, toolName));
            }
            if ("tools/call".equals(rpcMethod)) {
                return call.apply((String) message.get("id"));
            }
            throw new AssertionError("unexpected message: " + message);
        });
    }

    private String initializeResponse(Map<String, Object> message) {
        return codec.encode(Map.of(
                "jsonrpc", "2.0",
                "id", message.get("id"),
                "result", Map.of(
                        "protocolVersion", "2025-06-18",
                        "capabilities", Map.of("tools", Map.of()),
                        "serverInfo", Map.of("name", "test", "version", "1"))));
    }

    private String toolsResponse(Map<String, Object> message, String toolName) {
        return codec.encode(Map.of(
                "jsonrpc", "2.0",
                "id", message.get("id"),
                "result", Map.of("tools", List.of(Map.of(
                        "name", toolName,
                        "description", "Echo",
                        "inputSchema", Map.of("type", "object"))))));
    }

    private static DefaultHttpResponse response(int status, @Nullable String contentType, String body) {
        return response(status, contentType, new ByteArrayInputStream(body.getBytes(UTF_8)));
    }

    private static DefaultHttpResponse response(int status, @Nullable String contentType, InputStream body) {
        DefaultHttpResponse response = new DefaultHttpResponse();
        response.setStatusCode(status);
        if (contentType != null) {
            response.getHeaders().put("content-type", List.of(contentType));
        }
        response.setBody(body);
        return response;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parse(JacksonJsonCodec codec, String json) {
        return (Map<String, Object>) Objects.requireNonNull(codec.decode(json, Map.class), "message");
    }

}
