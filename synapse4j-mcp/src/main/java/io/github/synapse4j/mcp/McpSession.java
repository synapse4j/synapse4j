package io.github.synapse4j.mcp;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayInputStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.logging.Level;

import org.jspecify.annotations.Nullable;

import io.github.synapse4j.json.JsonCodec;
import io.github.synapse4j.json.JsonReader;
import io.github.synapse4j.json.JsonSchema;
import io.github.synapse4j.tool.Tool;
import io.github.synapse4j.tool.ToolDefinition;
import io.github.synapse4j.tool.ToolProvider;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.java.Log;

/**
 * One connected MCP server session: the initialized JSON-RPC exchange, the server's tools as core
 * {@link Tool}s, and the lifecycle of both.
 *
 * <p>
 * An instance is obtained connected from {@link McpClient#connect()} and owns the transport
 * underneath; closing it releases the transport, ends the stdio process or HTTP session, and fails
 * everything still waiting for an answer. It is safe to call from several threads at once — one
 * session serves parallel tool calls — and asks nobody holding one to serialize their own use.
 * The session holds protocol connection state (the JSON-RPC ids in flight, the server's assigned
 * session id and its tool snapshot), not conversation state: it may be shared across conversations,
 * and the application owns its creation and closing, like an {@code HttpClient} or an executor.
 *
 * <p>
 * The tool list is a snapshot that the session replaces when the server announces
 * {@code notifications/tools/list_changed}; {@link #tools()}, {@link #declarations()} and
 * {@link #toolProvider()} answer the current snapshot without network I/O. A refresh is scheduled
 * only when the initialize result declared the {@code tools} capability with {@code listChanged}
 * set. A server that does not declare {@code tools} connects with an empty snapshot and is never
 * asked for {@code tools/list}.
 *
 * <p>
 * Only the server's {@code tools} capability is used: resources, prompts, sampling and elicitation
 * are not modelled here, and a server request for them is answered as an unsupported method. The
 * protocol version is {@code 2025-06-18}, and only that version is accepted in the initialize
 * answer. When the server reports an expired session (HTTP 404 for a request carrying the session
 * id), the session becomes spent and throws {@link McpSessionExpiredException}; the application
 * opens a fresh session through {@link McpClient#connect()} rather than replaying a tool call.
 */
@Log
public class McpSession implements AutoCloseable {

    /** The MCP protocol version this client speaks, sent in the initialize request. */
    private static final String PROTOCOL_VERSION = "2025-06-18";

    /** The client name reported to the server in its {@code clientInfo}. */
    private static final String CLIENT_NAME = "synapse4j";

    private final McpTransport transport;

    private final JsonCodec codec;

    /** The server alias, used when the default naming rule builds a presented tool name. */
    private final String serverName;

    /** The application's naming rule, or {@code null} for the default {@code serverName__remote}. */
    private final @Nullable Function<String, String> toolNameMapper;

    /** How long one request waits before it is cancelled and fails. */
    private final long requestTimeoutMillis;

    /** The requests sent and not answered yet, keyed by their JSON-RPC id. */
    private final ConcurrentHashMap<String, CompletableFuture<Map<String, Object>>> pending = new ConcurrentHashMap<>();

    /** The id the next request takes. */
    private final AtomicLong nextId = new AtomicLong();

    /** The current tools and their lossless declarations, replaced whole on every refresh. */
    private final AtomicReference<ToolSnapshot> snapshot = new AtomicReference<>(
            new ToolSnapshot(List.of(), List.of()));

    /** Set when closing starts, before any resource is released. */
    private final AtomicBoolean closing = new AtomicBoolean();

    /** The transport failure that ended the session early, when one happened. */
    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();

    /** The session-expired failure that ended the session, when one happened. */
    private final AtomicReference<@Nullable McpSessionExpiredException> expired = new AtomicReference<>();

    /** Whether the server declared the tools capability. */
    private volatile boolean toolsSupported;

    /** Whether the server declared that its tool list may change while the session lives. */
    private volatile boolean toolsListChanged;

    /** Runs list refreshes off the transport's delivery thread. */
    private final ExecutorService refreshes = Executors.newSingleThreadExecutor(runnable -> {
        Thread thread = new Thread(runnable, "mcp-tools-refresh");
        thread.setDaemon(true);
        return thread;
    });

    /**
     * Captures what the session needs from the configuration and prepares the exchange.
     *
     * @param transport the transport underneath; never {@code null}
     * @param codec     the codec for JSON-RPC messages and tool schemas; never {@code null}
     * @param config    the server configuration; never {@code null}
     * @throws IllegalArgumentException if the name is blank, or the request timeout or message
     *                                      budget is not positive
     */
    McpSession(@NonNull McpTransport transport, @NonNull JsonCodec codec, @NonNull McpConfig config) {
        Duration timeout = config.getRequestTimeout();
        if (timeout.isZero() || timeout.isNegative() || timeout.toMillis() <= 0) {
            throw new IllegalArgumentException("McpConfig.requestTimeout must be positive");
        }
        if (config.getMaxMessageBytes() <= 0) {
            throw new IllegalArgumentException("McpConfig.maxMessageBytes must be positive");
        }
        if (config.getName().isBlank()) {
            throw new IllegalArgumentException("McpConfig.name must not be blank");
        }
        this.transport = transport;
        this.codec = codec;
        this.serverName = config.getName();
        this.toolNameMapper = config.getToolNameMapper();
        this.requestTimeoutMillis = timeout.toMillis();
    }

    /**
     * Connects and initializes a session, closing the transport when any step fails.
     *
     * @param transport the transport to use; never {@code null}
     * @param codec     the codec for JSON-RPC messages and tool schemas; never {@code null}
     * @param config    the server configuration; never {@code null}
     * @return the connected session; never {@code null}
     */
    static McpSession open(@NonNull McpTransport transport, @NonNull JsonCodec codec, @NonNull McpConfig config) {
        McpSession session;
        try {
            session = new McpSession(transport, codec, config);
        } catch (RuntimeException | Error failure) {
            transport.close();
            throw failure;
        }
        try {
            session.start();
            return session;
        } catch (RuntimeException | Error failure) {
            session.close();
            throw failure;
        }
    }

    /**
     * The server's tools as of the last refresh, in the order the server listed them.
     *
     * @return the snapshot; never {@code null}, and unchanged by later refreshes
     */
    public List<Tool> tools() {
        return snapshot.get().tools;
    }

    /**
     * The server's declarations as of the last refresh, without the loss of fields the shared
     * model does not carry.
     *
     * @return the declarations; never {@code null}, and unchanged by later refreshes
     */
    public List<McpToolDeclaration> declarations() {
        return snapshot.get().declarations;
    }

    /**
     * A provider that lends this session's current tool snapshot to a chat client on every request
     * preparation. It answers from memory and does no network I/O; a refresh triggered by the
     * server replaces the snapshot for later calls.
     *
     * @return the provider; never {@code null}
     */
    public ToolProvider toolProvider() {
        return (client, request) -> snapshot.get().tools;
    }

    /**
     * Releases the session. Everything waiting for a response fails, refreshes stop, and the
     * transport is closed. Idempotent and safe to call from any thread.
     */
    @Override
    public void close() {
        if (!closing.compareAndSet(false, true)) {
            return;
        }
        McpException closed = new McpException("MCP session closed");
        failAllPending(closed);
        refreshes.shutdownNow();
        transport.close();
    }

    /**
     * Runs a tool the server declared and answers the complete MCP result.
     *
     * @param remoteName    the name the server knows the tool by; never {@code null}
     * @param argumentsJson the model's arguments as JSON text; blank or {@code null} means none
     * @return the complete result, whether or not the server marked it as an error; never
     *         {@code null}
     * @throws InterruptedException if the calling thread is interrupted while waiting — the
     *                                  request is cancelled and the interrupt propagates
     * @throws McpException         if the exchange or the server's answer failed, including
     *                                  {@link McpSessionExpiredException}
     */
    public McpToolResult callTool(@NonNull String remoteName, @Nullable String argumentsJson)
            throws InterruptedException {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", remoteName);
        params.put("arguments", arguments(argumentsJson));
        Map<String, Object> result = request("tools/call", params);
        List<McpContentBlock> blocks = McpContent.blocks(result.get("content"));
        boolean error = Boolean.TRUE.equals(result.get("isError"));
        Map<String, Object> structuredContent = null;
        Object structuredValue = result.get("structuredContent");
        if (structuredValue != null) {
            structuredContent = McpValues.object(structuredValue, "MCP tool result structuredContent");
        }
        Map<String, Object> meta = null;
        Object metaValue = result.get("_meta");
        if (metaValue != null) {
            meta = McpValues.object(metaValue, "MCP tool result _meta");
        }
        return new McpToolResult(blocks, error, structuredContent, meta, result);
    }

    /** Starts the transport, initializes the exchange and loads the first tool list. */
    private void start() {
        transport.start(new McpTransport.Handler() {

            @Override
            public void onMessage(String message) {
                handleMessage(message);
            }

            @Override
            public void onFailure(Throwable cause) {
                handleFailure(cause);
            }
        });
        initialize();
    }

    /** Performs the MCP initialize handshake and the first tools/list when tools are offered. */
    private void initialize() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("protocolVersion", PROTOCOL_VERSION);
        params.put("capabilities", new LinkedHashMap<String, Object>());
        Map<String, Object> clientInfo = new LinkedHashMap<>();
        clientInfo.put("name", CLIENT_NAME);
        clientInfo.put("version", clientVersion());
        params.put("clientInfo", clientInfo);
        Map<String, Object> result;
        try {
            result = request("initialize", params);
        } catch (InterruptedException interrupt) {
            Thread.currentThread().interrupt();
            throw new McpException("Interrupted while initializing the MCP session", interrupt);
        }
        String negotiated = McpValues.string(result, "protocolVersion", "MCP initialize result");
        if (negotiated == null) {
            throw new McpException("MCP initialize result carried no protocolVersion");
        }
        if (!PROTOCOL_VERSION.equals(negotiated)) {
            throw new McpException("Unsupported MCP protocol version: " + negotiated);
        }
        Object capabilitiesValue = result.get("capabilities");
        Map<String, Object> capabilities = capabilitiesValue == null ? Map.of()
                : McpValues.object(capabilitiesValue, "MCP initialize result capabilities");
        Object toolsCapability = capabilities.get("tools");
        this.toolsSupported = toolsCapability != null;
        if (toolsCapability != null) {
            Map<String, Object> toolsObject = McpValues.object(toolsCapability, "MCP tools capability");
            this.toolsListChanged = Boolean.TRUE
                    .equals(McpValues.bool(toolsObject, "listChanged", "MCP tools capability"));
        }
        transport.setProtocolVersion(negotiated);
        try {
            awaitSend(sendNotification("notifications/initialized", null), "notifications/initialized");
        } catch (InterruptedException interrupt) {
            Thread.currentThread().interrupt();
            throw new McpException("Interrupted while initializing the MCP session", interrupt);
        }
        transport.startNotificationStream();
        if (toolsSupported) {
            try {
                refreshTools();
            } catch (InterruptedException interrupt) {
                Thread.currentThread().interrupt();
                throw new McpException("Interrupted while listing the MCP tools", interrupt);
            }
        }
    }

    /**
     * The client version reported in {@code clientInfo}: the implementing jar's version when the
     * class was packaged with one, and {@code "unknown"} otherwise.
     */
    private static String clientVersion() {
        Package pkg = McpSession.class.getPackage();
        String version = pkg == null ? null : pkg.getImplementationVersion();
        return version == null ? "unknown" : version;
    }

    /**
     * Sends one JSON-RPC request and waits for its response.
     *
     * @param method the JSON-RPC method
     * @param params the parameters object
     * @return the response result, as an object
     * @throws InterruptedException if interrupted while waiting; the pending request is cancelled
     */
    private Map<String, Object> request(String method, Map<String, Object> params) throws InterruptedException {
        throwIfUnusable();
        String id = Long.toString(nextId.incrementAndGet());
        CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
        pending.put(id, future);
        McpSessionExpiredException expiredSession = expired.get();
        if (expiredSession != null) {
            pending.remove(id);
            throw expiredSession;
        }
        Throwable broken = failure.get();
        if (broken != null) {
            pending.remove(id);
            throw new McpException(withCause("The MCP transport failed", broken), broken);
        }
        if (closing.get()) {
            pending.remove(id);
            throw new McpException("MCP session closed");
        }
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("id", id);
        message.put("method", method);
        message.put("params", params);
        CompletableFuture<Void> sending;
        try {
            sending = transport.send(codec.encode(message), id);
        } catch (RuntimeException sendFailure) {
            pending.remove(id);
            if (sendFailure instanceof McpException mcp) {
                throw mcp;
            }
            throw new McpException("Sending MCP request " + method + " failed", sendFailure);
        }
        sending.whenComplete((ignored, sendFailure) -> {
            if (sendFailure != null) {
                failSend(id, unwrap(sendFailure));
            }
        });
        try {
            return future.get(requestTimeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            pending.remove(id);
            cancelExchange(id);
            cancelPending(id, "request timed out");
            throw new McpException("MCP request timed out: " + method, timeout);
        } catch (InterruptedException interrupt) {
            pending.remove(id);
            cancelExchange(id);
            cancelPending(id, "request cancelled");
            throw interrupt;
        } catch (ExecutionException failed) {
            Throwable cause = unwrap(failed.getCause());
            if (cause instanceof McpSessionExpiredException sessionExpired) {
                expire(sessionExpired);
                throw sessionExpired;
            }
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new McpException("MCP request failed: " + method, cause);
        }
    }

    /** Fails the request whose send failed, marking the session expired when the server did. */
    private void failSend(String id, Throwable sendFailure) {
        if (sendFailure instanceof McpSessionExpiredException sessionExpired) {
            expire(sessionExpired);
            return;
        }
        McpException error = sendFailure instanceof McpException mcp ? mcp
                : new McpException("Sending MCP request failed", sendFailure);
        CompletableFuture<Map<String, Object>> future = pending.remove(id);
        if (future != null) {
            future.completeExceptionally(error);
        }
    }

    /** Unwraps one completion layer so the failure the transport reported is what surfaces. */
    private static Throwable unwrap(@Nullable Throwable failure) {
        if (failure == null) {
            return new McpException("MCP request failed");
        }
        if (failure instanceof CompletionException completion && completion.getCause() != null) {
            return completion.getCause();
        }
        return failure;
    }

    private void throwIfUnusable() {
        McpSessionExpiredException expiredSession = expired.get();
        if (expiredSession != null) {
            throw expiredSession;
        }
        Throwable broken = failure.get();
        if (broken != null) {
            throw new McpException(withCause("The MCP transport failed", broken), broken);
        }
        if (closing.get()) {
            throw new McpException("MCP session closed");
        }
    }

    /** Sends a JSON-RPC notification, omitting params when there are none. */
    private CompletableFuture<Void> sendNotification(String method, @Nullable Map<String, Object> params) {
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("jsonrpc", "2.0");
        message.put("method", method);
        if (params != null) {
            message.put("params", params);
        }
        try {
            return transport.send(codec.encode(message), null);
        } catch (RuntimeException sendFailure) {
            if (sendFailure instanceof McpException mcp) {
                throw mcp;
            }
            throw new McpException("Sending MCP notification " + method + " failed", sendFailure);
        }
    }

    /** Waits for one notification's send to finish, bounded by the request timeout. */
    private void awaitSend(CompletableFuture<Void> sending, String operation) throws InterruptedException {
        try {
            sending.get(requestTimeoutMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeout) {
            throw new McpException("Sending MCP " + operation + " timed out", timeout);
        } catch (ExecutionException failed) {
            Throwable cause = unwrap(failed.getCause());
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new McpException("Sending MCP " + operation + " failed", cause);
        }
    }

    /** Aborts the transport exchange of one request, best effort and non-blocking. */
    private void cancelExchange(String requestId) {
        try {
            transport.cancel(requestId);
        } catch (RuntimeException ignored) {
            // Cancelling is best effort; the session has already stopped waiting.
        }
    }

    /** Tells the server a request will not be answered, as far as the transport allows. */
    private void cancelPending(String requestId, String reason) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("requestId", requestId);
        params.put("reason", reason);
        try {
            sendNotification("notifications/cancelled", params);
        } catch (RuntimeException ignored) {
            // The connection may already be gone; cancelling is best effort.
        }
    }

    /** Marks the session spent after the server reported its session gone and releases resources. */
    private void expire(McpSessionExpiredException sessionExpired) {
        if (!expired.compareAndSet(null, sessionExpired)) {
            return;
        }
        if (!closing.compareAndSet(false, true)) {
            return;
        }
        failAllPending(sessionExpired);
        refreshes.shutdownNow();
        transport.close();
    }

    /** Builds a message carrying the cause's detail when it has one. */
    private static String withCause(String prefix, Throwable cause) {
        String detail = cause.getMessage();
        return detail == null || detail.isBlank() ? prefix : prefix + ": " + detail;
    }

    private void failAllPending(McpException failure) {
        for (String id : List.copyOf(pending.keySet())) {
            CompletableFuture<Map<String, Object>> future = pending.remove(id);
            if (future != null) {
                future.completeExceptionally(failure);
            }
        }
    }

    /**
     * Routes one incoming JSON-RPC message: a response completes its pending request, a server
     * request is answered as unsupported or pinged, and the tool-list notification schedules a
     * refresh when the server declared it may send one.
     */
    private void handleMessage(String text) {
        Map<String, Object> message;
        String method;
        try {
            message = parseObject(text);
            method = McpValues.string(message, "method", "MCP message");
        } catch (McpException invalid) {
            log.log(Level.WARNING, "Ignoring an MCP message that is not a valid JSON object", invalid);
            return;
        }
        Object idValue = message.get("id");
        if (method != null) {
            if (idValue instanceof String || idValue instanceof Number) {
                respondToServerRequest(idValue, method);
            } else if (toolsListChanged && "notifications/tools/list_changed".equals(method)) {
                scheduleRefresh();
            }
            return;
        }
        String id = idText(idValue);
        if (id == null) {
            return;
        }
        CompletableFuture<Map<String, Object>> future = pending.remove(id);
        if (future == null) {
            return;
        }
        if (message.get("error") != null) {
            future.completeExceptionally(errorOf(message.get("error")));
            return;
        }
        Object result = message.get("result");
        if (result == null) {
            future.completeExceptionally(new McpException("MCP response to request " + id + " carried no result"));
            return;
        }
        try {
            future.complete(McpValues.object(result, "MCP response result"));
        } catch (McpException invalidResult) {
            future.completeExceptionally(invalidResult);
        }
    }

    /** Parses one JSON-RPC message from text, requiring an object at the top. */
    private Map<String, Object> parseObject(String text) {
        try (JsonReader reader = codec.reader(new ByteArrayInputStream(text.getBytes(UTF_8)))) {
            if (reader.nextToken() == JsonReader.Token.END_DOCUMENT) {
                throw new McpException("Empty MCP message");
            }
            return McpValues.object(reader.captureValue(), "MCP message");
        }
    }

    /** The JSON-RPC id as the string key the pending map uses. */
    private static @Nullable String idText(@Nullable Object id) {
        if (id instanceof String text) {
            return text;
        }
        if (id instanceof Number number) {
            return number.toString();
        }
        return null;
    }

    /** Turns a JSON-RPC error member into the exception a waiting request receives. */
    private static McpException errorOf(@Nullable Object error) {
        try {
            Map<String, Object> object = McpValues.object(error, "MCP error");
            String message = McpValues.string(object, "message", "MCP error");
            Object code = object.get("code");
            String prefix = code == null ? "MCP error" : "MCP error " + code;
            return new McpException(prefix + (message == null ? "" : ": " + message));
        } catch (McpException malformed) {
            return new McpException("MCP error: " + error);
        }
    }

    /**
     * Answers a request the server sent the client: ping gets an empty result, anything else —
     * sampling, elicitation, roots list — an unsupported-method error, since those capabilities
     * were not declared.
     */
    private void respondToServerRequest(Object idValue, String method) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("jsonrpc", "2.0");
        response.put("id", idValue);
        if ("ping".equals(method)) {
            response.put("result", new LinkedHashMap<String, Object>());
        } else {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("code", -32601);
            error.put("message", "Method not found: " + method);
            response.put("error", error);
        }
        try {
            transport.send(codec.encode(response), null);
        } catch (RuntimeException sendFailure) {
            if (!closing.get()) {
                log.log(Level.FINE, "Could not answer an MCP server request", sendFailure);
            }
        }
    }

    /** Fails everything pending when the transport reports that it broke. */
    private void handleFailure(Throwable cause) {
        if (closing.get()) {
            return;
        }
        failure.compareAndSet(null, cause);
        McpException broken = new McpException(withCause("The MCP transport failed", cause), cause);
        failAllPending(broken);
    }

    /** Queues a tools/list refresh on the session's single refresh worker. */
    private void scheduleRefresh() {
        if (closing.get() || expired.get() != null || !toolsListChanged) {
            return;
        }
        try {
            refreshes.execute(() -> {
                if (closing.get() || expired.get() != null) {
                    return;
                }
                try {
                    refreshTools();
                } catch (InterruptedException interrupt) {
                    Thread.currentThread().interrupt();
                } catch (RuntimeException refreshFailure) {
                    if (!closing.get()) {
                        log.log(Level.WARNING, "Refreshing the MCP tool list failed", refreshFailure);
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {
            // The session closed between the check and the submission.
        }
    }

    /** Reads the whole tool list across cursors and swaps the snapshot in one step. */
    private void refreshTools() throws InterruptedException {
        List<Tool> refreshedTools = new ArrayList<>();
        List<McpToolDeclaration> refreshedDeclarations = new ArrayList<>();
        Set<String> names = new HashSet<>();
        Set<String> cursors = new HashSet<>();
        String cursor = null;
        do {
            Map<String, Object> params = new LinkedHashMap<>();
            if (cursor != null) {
                params.put("cursor", cursor);
            }
            Map<String, Object> result = request("tools/list", params);
            List<?> listed = McpValues.array(result.get("tools"), "MCP tools/list result tools");
            for (Object item : listed) {
                McpToolDeclaration declaration = declarationOf(McpValues.object(item, "MCP tool declaration"));
                String presented = presentedName(declaration.getName());
                if (!names.add(presented)) {
                    throw new McpException(
                            "MCP server \"" + serverName + "\" offered more than one tool named \"" + presented + '"');
                }
                ToolDefinition definition = new ToolDefinition(presented, declaration.getDescription(),
                        declaration.getInputSchema());
                refreshedTools.add(new McpTool(declaration, definition, this));
                refreshedDeclarations.add(declaration);
            }
            String next = McpValues.string(result, "nextCursor", "MCP tools/list result");
            if (next != null && !cursors.add(next)) {
                throw new McpException("MCP tools/list repeated a cursor: " + next);
            }
            cursor = next;
        } while (cursor != null);
        snapshot.set(new ToolSnapshot(List.copyOf(refreshedTools), List.copyOf(refreshedDeclarations)));
    }

    /** Builds the lossless declaration from one tools/list entry. */
    private McpToolDeclaration declarationOf(Map<String, Object> declared) {
        String remoteName = McpValues.string(declared, "name", "MCP tool declaration");
        if (remoteName == null || remoteName.isBlank()) {
            throw new McpException("MCP tool declaration has no name");
        }
        String title = McpValues.string(declared, "title", "MCP tool declaration");
        String description = McpValues.string(declared, "description", "MCP tool declaration");
        JsonSchema inputSchema = schemaOf(declared.get("inputSchema"), remoteName, "inputSchema");
        JsonSchema outputSchema = schemaOf(declared.get("outputSchema"), remoteName, "outputSchema");
        McpToolAnnotations annotations = null;
        Object annotationsValue = declared.get("annotations");
        if (annotationsValue != null) {
            annotations = new McpToolAnnotations(
                    McpValues.object(annotationsValue, "MCP tool declaration annotations"));
        }
        Map<String, Object> meta = null;
        Object metaValue = declared.get("_meta");
        if (metaValue != null) {
            meta = McpValues.object(metaValue, "MCP tool declaration _meta");
        }
        return new McpToolDeclaration(remoteName, title, description, inputSchema, outputSchema, annotations, meta,
                declared);
    }

    /** Converts one optional schema member of a declaration. */
    private @Nullable JsonSchema schemaOf(@Nullable Object value, String toolName, String field) {
        if (value == null) {
            return null;
        }
        Map<String, Object> schemaObject = McpValues.object(value, "MCP tool " + field);
        JsonSchema schema;
        try {
            schema = codec.convert(schemaObject, JsonSchema.class);
        } catch (RuntimeException conversionFailure) {
            throw new McpException("Reading the " + field + " of MCP tool \"" + toolName + "\" failed",
                    conversionFailure);
        }
        if (schema == null) {
            throw new McpException("Reading the " + field + " of MCP tool \"" + toolName + "\" answered null");
        }
        return schema;
    }

    /** The name a remote tool is presented to the model under. */
    private String presentedName(String remoteName) {
        Function<String, String> mapper = toolNameMapper;
        @Nullable
        String mapped = mapper == null ? serverName + "__" + remoteName : mapper.apply(remoteName);
        if (mapped == null || mapped.isBlank()) {
            throw new McpException("MCP tool \"" + remoteName + "\" was mapped to an empty name");
        }
        return mapped;
    }

    /** Reads the model's arguments as the object MCP tools/call requires. */
    private Map<String, Object> arguments(@Nullable String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return new LinkedHashMap<>();
        }
        Object parsed;
        try (JsonReader reader = codec.reader(new ByteArrayInputStream(argumentsJson.getBytes(UTF_8)))) {
            if (reader.nextToken() == JsonReader.Token.END_DOCUMENT) {
                throw new McpException("MCP tool arguments were empty");
            }
            parsed = reader.captureValue();
        }
        if (parsed == null) {
            return new LinkedHashMap<>();
        }
        return McpValues.object(parsed, "MCP tool arguments");
    }

    /** One immutable snapshot of the tools and declarations, swapped as a whole. */
    @RequiredArgsConstructor
    private static class ToolSnapshot {

        private final List<Tool> tools;

        private final List<McpToolDeclaration> declarations;

    }

}
