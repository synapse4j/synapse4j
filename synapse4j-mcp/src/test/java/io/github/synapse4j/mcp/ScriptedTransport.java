package io.github.synapse4j.mcp;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.jspecify.annotations.Nullable;

import io.github.synapse4j.json.JsonCodec;
import io.github.synapse4j.json.JsonReader;

/** A transport driven by the test instead of a server: records what was sent and scripts replies. */
final class ScriptedTransport implements McpTransport {

    /** Answers one received message, synchronously or later through the transport. */
    @FunctionalInterface
    interface Responder {

        /**
         * @param message   the message the session sent
         * @param transport the transport to deliver a reply through
         */
        void receive(Map<String, Object> message, ScriptedTransport transport);
    }

    private final JsonCodec codec;

    private final List<String> sent = Collections.synchronizedList(new ArrayList<>());

    private final List<String> events = Collections.synchronizedList(new ArrayList<>());

    private volatile @Nullable Handler handler;

    private volatile @Nullable Responder responder;

    private volatile boolean closed;

    private volatile @Nullable String protocolVersion;

    ScriptedTransport(JsonCodec codec) {
        this.codec = codec;
    }

    void responder(Responder responder) {
        this.responder = responder;
    }

    @Override
    public void start(Handler handler) {
        this.handler = handler;
    }

    @Override
    public CompletableFuture<Void> send(String message, @Nullable String requestId) {
        if (closed) {
            throw new McpException("The MCP transport is closed");
        }
        sent.add(message);
        Map<String, Object> parsed = parse(codec, message);
        Object method = parsed.get("method");
        events.add("send:" + (method == null ? "<response>" : method));
        Responder current = responder;
        if (current != null) {
            current.receive(parsed, this);
        }
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public void cancel(String requestId) {
        events.add("cancel:" + requestId);
    }

    @Override
    public void setProtocolVersion(String protocolVersion) {
        this.protocolVersion = protocolVersion;
        events.add("setProtocolVersion:" + protocolVersion);
    }

    @Override
    public void startNotificationStream() {
        events.add("startNotificationStream");
    }

    @Override
    public void close() {
        closed = true;
    }

    void failTransport(Throwable failure) {
        Handler current = handler;
        if (current != null) {
            current.onFailure(failure);
        }
    }

    boolean isClosed() {
        return closed;
    }

    @Nullable
    String protocolVersion() {
        return protocolVersion;
    }

    int sentCount() {
        return sent.size();
    }

    List<String> rawSent() {
        synchronized (sent) {
            return List.copyOf(sent);
        }
    }

    List<String> events() {
        synchronized (events) {
            return List.copyOf(events);
        }
    }

    List<Map<String, Object>> messages() {
        List<Map<String, Object>> messages = new ArrayList<>();
        for (String raw : rawSent()) {
            messages.add(parse(codec, raw));
        }
        return messages;
    }

    Map<String, Object> reply(Object id, Map<String, Object> result) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("id", id);
        message.put("result", result);
        deliver(message);
        return message;
    }

    void fail(Object id, int code, String errorMessage) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", errorMessage);
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("id", id);
        message.put("error", error);
        deliver(message);
    }

    void deliverNotification(String method, @Nullable Map<String, Object> params) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("method", method);
        if (params != null) {
            message.put("params", params);
        }
        deliver(message);
    }

    void deliverRequest(Object id, String method, Map<String, Object> params) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("id", id);
        message.put("method", method);
        message.put("params", params);
        deliver(message);
    }

    void deliver(Map<String, Object> message) {
        Handler current = handler;
        if (current != null) {
            current.onMessage(codec.encode(message));
        }
    }

    static Map<String, Object> initializeResult() {
        return Map.of(
                "protocolVersion", "2025-06-18",
                "capabilities", Map.of("tools", Map.of("listChanged", true)),
                "serverInfo", Map.of("name", "test-server", "version", "1.0"));
    }

    static Map<String, Object> tool(String name, @Nullable String description,
            Map<String, Object> inputSchema) {
        Map<String, Object> tool = new LinkedHashMap<>();
        tool.put("name", name);
        if (description != null) {
            tool.put("description", description);
        }
        tool.put("inputSchema", inputSchema);
        return tool;
    }

    static Map<String, Object> objectSchema() {
        return Map.of("type", "object");
    }

    static Map<String, Object> parse(JsonCodec codec, String json) {
        try (JsonReader reader = codec.reader(new ByteArrayInputStream(json.getBytes(UTF_8)))) {
            if (reader.nextToken() == JsonReader.Token.END_DOCUMENT) {
                throw new IllegalArgumentException("empty JSON message");
            }
            return McpValues.object(reader.captureValue(), "test message");
        }
    }

}
