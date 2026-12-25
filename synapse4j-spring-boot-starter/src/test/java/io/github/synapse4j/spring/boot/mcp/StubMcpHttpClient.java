package io.github.synapse4j.spring.boot.mcp;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.jspecify.annotations.Nullable;

import io.github.synapse4j.http.DefaultHttpResponse;
import io.github.synapse4j.http.HttpBody;
import io.github.synapse4j.http.HttpClient;
import io.github.synapse4j.http.HttpOptions;
import io.github.synapse4j.http.HttpRequest;
import io.github.synapse4j.http.HttpResponse;
import io.github.synapse4j.jackson.JacksonJsonCodec;
import io.github.synapse4j.json.JsonCodec;

/** A minimal MCP server over the core HttpClient seam, scripted by the starter tests. */
class StubMcpHttpClient implements HttpClient {

    /** Shared codec for parsing and writing the test protocol messages. */
    private static final JsonCodec CODEC = new JacksonJsonCodec();

    /** One request the stub saw, with its parsed JSON-RPC message when it carried a body. */
    record Recorded(String method, String url, Map<String, List<String>> headers, @Nullable String body,
            @Nullable Map<String, Object> message) {
    }

    /** The tools each URL lists, overridden per test. */
    private final Map<String, List<Map<String, Object>>> toolsByUrl = new ConcurrentHashMap<>();

    /** URLs whose initialize request answers 500. */
    private final Set<String> failingUrls = ConcurrentHashMap.newKeySet();

    /** Session ids whose tool calls answer HTTP 404. */
    private final Set<String> expiredSessions = ConcurrentHashMap.newKeySet();

    private final List<Recorded> requests = Collections.synchronizedList(new ArrayList<>());

    private final AtomicInteger initializeCount = new AtomicInteger();

    private final AtomicInteger toolCallCount = new AtomicInteger();

    private final CountDownLatch deleteSeen = new CountDownLatch(1);

    private volatile @Nullable CountDownLatch initializeStarted;

    private volatile @Nullable CountDownLatch releaseInitialize;

    @Override
    public HttpResponse send(HttpRequest request) {
        String body = readBody(request);
        Map<String, Object> message = body == null || body.isBlank() ? null : parse(body);
        Map<String, List<String>> headers = new LinkedHashMap<>();
        request.getHeaders().forEach((name, values) -> headers.put(name, List.copyOf(values)));
        Recorded recorded = new Recorded(request.getMethod(), request.getUrl(), headers, body, message);
        requests.add(recorded);
        DefaultHttpResponse response = switch (request.getMethod()) {
            case "GET" -> response(405, null, "");
            case "DELETE" -> {
                deleteSeen.countDown();
                yield response(200, null, "");
            }
            case "POST" -> handle(request.getUrl(), request.getHeaders(), message);
            default -> response(405, null, "");
        };
        response.setOptions(HttpOptions.effective(request.getOptions(), HttpOptions.defaults()));
        return response;
    }

    private DefaultHttpResponse handle(String url, Map<String, List<String>> headers,
            @Nullable Map<String, Object> message) {
        if (message == null || !(message.get("method") instanceof String rpcMethod)) {
            return response(400, "text/plain", "not a JSON-RPC request");
        }
        return switch (rpcMethod) {
            case "initialize" -> initialize(url, message);
            case "notifications/initialized", "notifications/cancelled" -> response(202, null, "");
            case "tools/list" -> response(200, "application/json", CODEC.encode(Map.of(
                    "jsonrpc", "2.0",
                    "id", message.get("id"),
                    "result", Map.of("tools", toolsFor(url)))));
            case "tools/call" -> toolCall(headers, message);
            default -> response(500, "text/plain", "unexpected method " + rpcMethod);
        };
    }

    private DefaultHttpResponse initialize(String url, Map<String, Object> message) {
        CountDownLatch started = initializeStarted;
        CountDownLatch release = releaseInitialize;
        initializeStarted = null;
        releaseInitialize = null;
        if (release != null) {
            if (started != null) {
                started.countDown();
            }
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("initialize release latch timed out");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new RuntimeException(interrupted);
            }
        }
        if (failingUrls.contains(url)) {
            return response(500, "text/plain", "initialize failed");
        }
        int number = initializeCount.incrementAndGet();
        DefaultHttpResponse response = response(200, "application/json; charset=utf-8", CODEC.encode(Map.of(
                "jsonrpc", "2.0",
                "id", message.get("id"),
                "result", Map.of(
                        "protocolVersion", "2025-06-18",
                        "capabilities", Map.of("tools", Map.of("listChanged", true)),
                        "serverInfo", Map.of("name", "stub", "version", "1")))));
        response.getHeaders().put("mcp-session-id", List.of("session-" + number));
        return response;
    }

    private DefaultHttpResponse toolCall(Map<String, List<String>> headers, Map<String, Object> message) {
        toolCallCount.incrementAndGet();
        String session = header(headers, "Mcp-Session-Id");
        if (session != null && expiredSessions.contains(session)) {
            return response(404, "text/plain", "session gone");
        }
        return response(200, "application/json", CODEC.encode(Map.of(
                "jsonrpc", "2.0",
                "id", message.get("id"),
                "result", Map.of("content", List.of(Map.of("type", "text", "text", "ok"))))));
    }

    void setTools(String url, List<Map<String, Object>> tools) {
        toolsByUrl.put(url, List.copyOf(tools));
    }

    void failUrl(String url) {
        failingUrls.add(url);
    }

    void expire(String sessionId) {
        expiredSessions.add(sessionId);
    }

    void blockNextInitialize(CountDownLatch started, CountDownLatch release) {
        initializeStarted = started;
        releaseInitialize = release;
    }

    List<Map<String, Object>> toolsFor(String url) {
        return toolsByUrl.getOrDefault(url, List.of(tool("echo", "Echo")));
    }

    List<Recorded> requests() {
        synchronized (requests) {
            return List.copyOf(requests);
        }
    }

    long postCount(String rpcMethod) {
        return requests().stream()
                .filter(request -> request.message() != null && rpcMethod.equals(request.message().get("method")))
                .count();
    }

    int initializeCount() {
        return initializeCount.get();
    }

    int toolCallCount() {
        return toolCallCount.get();
    }

    boolean awaitDelete() throws InterruptedException {
        return deleteSeen.await(5, TimeUnit.SECONDS);
    }

    static Map<String, Object> tool(String name, String description) {
        return Map.of("name", name, "description", description, "inputSchema", Map.of("type", "object"));
    }

    private static DefaultHttpResponse response(int status, @Nullable String contentType, String body) {
        DefaultHttpResponse response = new DefaultHttpResponse();
        response.setStatusCode(status);
        if (contentType != null) {
            response.getHeaders().put("content-type", List.of(contentType));
        }
        response.setBody(new ByteArrayInputStream(body.getBytes(UTF_8)));
        return response;
    }

    private static @Nullable String header(Map<String, List<String>> headers, String name) {
        for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(name) && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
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

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parse(String json) {
        return (Map<String, Object>) Objects.requireNonNull(CODEC.decode(json, Map.class), "message");
    }

}
