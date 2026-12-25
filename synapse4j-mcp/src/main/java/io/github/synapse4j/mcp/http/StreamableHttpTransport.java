package io.github.synapse4j.mcp.http;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;

import org.jspecify.annotations.Nullable;

import io.github.synapse4j.http.HttpBody;
import io.github.synapse4j.http.HttpClient;
import io.github.synapse4j.http.HttpOptions;
import io.github.synapse4j.http.HttpRequest;
import io.github.synapse4j.http.HttpResponse;
import io.github.synapse4j.http.SseEvent;
import io.github.synapse4j.http.SseEventStream;
import io.github.synapse4j.mcp.McpConfig;
import io.github.synapse4j.mcp.McpException;
import io.github.synapse4j.mcp.McpSessionExpiredException;
import io.github.synapse4j.mcp.McpTransport;
import lombok.NonNull;
import lombok.extern.java.Log;

/**
 * An {@link McpTransport} speaking MCP's Streamable HTTP transport over the application's
 * {@link HttpClient}.
 *
 * <p>
 * Every JSON-RPC message is one POST; the server answers with a JSON body or an SSE stream, and
 * both are read on a virtual thread of this transport, so a caller waiting for a message's answer is
 * never blocked inside {@code send}. The transport remembers the session id the server hands back
 * on the initialize response and sends it, with the negotiated protocol version, on every later
 * request. A 404 answering a request that carried the session id is reported as
 * {@link McpSessionExpiredException}. The background GET notification stream is opened only when
 * {@link #startNotificationStream()} is called; a server that answers 405 is simply taken as not
 * offering that stream. Closing sends a best-effort DELETE on a virtual thread and closes every
 * response in flight.
 *
 * <p>
 * Every response is bounded by the configured {@link McpConfig#getMaxMessageBytes()} message
 * budget: an SSE frame through {@link HttpOptions#setMaxFrameBytes(Integer)}, a JSON body by a
 * bounded read. Exceeding the budget fails that exchange with an {@link McpException} instead of
 * buffering without limit.
 */
@Log
public class StreamableHttpTransport implements McpTransport {

    /** The media type of a JSON body. */
    private static final String JSON = "application/json";

    /** The media type of an SSE stream. */
    private static final String EVENT_STREAM = "text/event-stream";

    /** The header carrying the session id assigned by the server. */
    private static final String SESSION_HEADER = "Mcp-Session-Id";

    /** The header carrying the negotiated protocol version on requests after initialize. */
    private static final String PROTOCOL_HEADER = "MCP-Protocol-Version";

    /** How many bytes of a failed response's body are kept for the error message. */
    private static final int ERROR_BODY_BYTES = 4096;

    private final HttpClient http;

    private final String url;

    private final Map<String, String> configuredHeaders;

    private final Duration requestTimeout;

    private final int maxMessageBytes;

    private final Set<Exchange> activeExchanges = ConcurrentHashMap.newKeySet();

    private final Map<String, Exchange> exchangesById = new ConcurrentHashMap<>();

    private final AtomicBoolean started = new AtomicBoolean();

    private final AtomicBoolean closed = new AtomicBoolean();

    private final AtomicBoolean listening = new AtomicBoolean();

    private volatile @Nullable Handler handler;

    private volatile @Nullable String sessionId;

    private volatile @Nullable String protocolVersion;

    private volatile @Nullable HttpResponse listenResponse;

    private volatile @Nullable Thread listenThread;

    /**
     * Builds a transport for the configured endpoint.
     *
     * @param http   the HTTP client to send through; never {@code null}
     * @param config the server configuration, carrying the endpoint URL, headers, timeout and
     *                   message budget; never {@code null}
     * @throws IllegalArgumentException if {@code config.url} is missing or blank, the name is
     *                                      blank, or the timeout or message budget is not positive
     */
    public StreamableHttpTransport(@NonNull HttpClient http, @NonNull McpConfig config) {
        String configuredUrl = config.getUrl();
        if (configuredUrl == null || configuredUrl.isBlank()) {
            throw new IllegalArgumentException("McpConfig.url is required for a Streamable HTTP MCP connection");
        }
        if (config.getName().isBlank()) {
            throw new IllegalArgumentException("McpConfig.name must not be blank");
        }
        Duration timeout = config.getRequestTimeout();
        if (timeout.isZero() || timeout.isNegative() || timeout.toMillis() <= 0) {
            throw new IllegalArgumentException("McpConfig.requestTimeout must be positive");
        }
        if (config.getMaxMessageBytes() <= 0) {
            throw new IllegalArgumentException("McpConfig.maxMessageBytes must be positive");
        }
        this.http = http;
        this.url = configuredUrl;
        this.configuredHeaders = Map.copyOf(config.getHeaders());
        this.requestTimeout = timeout;
        this.maxMessageBytes = config.getMaxMessageBytes();
    }

    /**
     * Binds the handler; no request is sent until the session does.
     *
     * @param handler the receiver of incoming messages; never {@code null}
     */
    @Override
    public void start(Handler handler) {
        if (!started.compareAndSet(false, true)) {
            throw new IllegalStateException("this MCP transport has already started");
        }
        if (closed.get()) {
            throw new McpException("The MCP transport is closed");
        }
        this.handler = handler;
    }

    /**
     * Starts one POST on a virtual thread and returns at once.
     *
     * <p>
     * The returned future completes when the response status and every body or SSE event have been
     * dealt with, or exceptionally with a {@link McpException} when the exchange failed — including
     * {@link McpSessionExpiredException} for a 404 on a request that carried a session id.
     * {@link #cancel(String)} aborts the exchange by interrupting its thread and closing its
     * response.
     *
     * @param message   the JSON text of the message; never {@code null}
     * @param requestId the JSON-RPC id for a request, or {@code null} for a notification or response
     * @return the send future; never {@code null}
     */
    @Override
    public CompletableFuture<Void> send(String message, @Nullable String requestId) {
        Handler receiver = handler;
        if (closed.get() || receiver == null) {
            throw new McpException("The MCP transport is not open");
        }
        Exchange exchange = new Exchange(requestId);
        activeExchanges.add(exchange);
        if (requestId != null) {
            exchangesById.put(requestId, exchange);
        }
        Thread worker = Thread.ofVirtual().name("mcp-http-send")
                .unstarted(() -> runExchange(exchange, receiver, message));
        exchange.thread = worker;
        if (closed.get()) {
            cancelExchange(exchange, new McpException("The MCP transport is closed"));
            return exchange.future;
        }
        worker.start();
        if (closed.get()) {
            cancelExchange(exchange, new McpException("The MCP transport is closed"));
        }
        return exchange.future;
    }

    /**
     * {@inheritDoc}
     *
     * <p>
     * The exchange for that id is marked cancelled, its worker interrupted, its HTTP response
     * closed, and its send future completed exceptionally with an {@link McpException}.
     */
    @Override
    public void cancel(String requestId) {
        Exchange exchange = exchangesById.get(requestId);
        if (exchange != null) {
            cancelExchange(exchange, new McpException("MCP request " + requestId + " was cancelled"));
        }
    }

    /**
     * Records the negotiated protocol version; it is sent on every request from now on. The
     * notification stream is started separately by {@link #startNotificationStream()}.
     *
     * @param protocolVersion the negotiated MCP protocol version; never {@code null}
     */
    @Override
    public void setProtocolVersion(String protocolVersion) {
        this.protocolVersion = protocolVersion;
    }

    /**
     * Opens the background GET stream for server-initiated messages, once.
     */
    @Override
    public void startNotificationStream() {
        startListening();
    }

    /**
     * {@inheritDoc}
     *
     * <p>
     * Marks the transport closed, ends the background GET stream, cancels every exchange in flight
     * and sends a best-effort HTTP DELETE on a virtual thread when a session id was assigned.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        Thread thread = listenThread;
        if (thread != null) {
            thread.interrupt();
        }
        HttpResponse listener = listenResponse;
        if (listener != null) {
            closeQuietly(listener);
        }
        for (Exchange exchange : List.copyOf(activeExchanges)) {
            cancelExchange(exchange, new McpException("The MCP transport is closed"));
        }
        if (sessionId != null) {
            terminateSession();
        }
    }

    /** Runs one POST exchange on its virtual thread and settles its future. */
    private void runExchange(Exchange exchange, Handler receiver, String message) {
        Throwable failure = null;
        HttpResponse response = null;
        try {
            if (closed.get() || exchange.cancelled) {
                throw new McpException("The MCP transport is closed");
            }
            boolean sentSession = sessionId != null;
            HttpRequest request = newRequest(HttpRequest.POST, JSON, JSON + ", " + EVENT_STREAM, true);
            request.setBody(HttpBody.of(message));
            try {
                response = http.send(request);
            } catch (RuntimeException sendFailure) {
                if (sendFailure instanceof McpException mcp) {
                    throw mcp;
                }
                throw new McpException("Sending an MCP message over HTTP failed", sendFailure);
            }
            exchange.response = response;
            if (exchange.cancelled || closed.get()) {
                throw new McpException("The MCP exchange was cancelled");
            }
            captureSession(response);
            int status = response.getStatusCode();
            if (status == 404 && sentSession) {
                throw new McpSessionExpiredException("The MCP session expired (HTTP 404)" + errorDetail(response));
            }
            if (status < 200 || status >= 300) {
                throw new McpException("The MCP server answered HTTP " + status + errorDetail(response));
            }
            if (status == 202 || status == 204) {
                return;
            }
            if (isEventStream(response)) {
                readEventStream(response, receiver);
            } else {
                String body = readBody(response, maxMessageBytes);
                if (!body.isBlank()) {
                    receiver.onMessage(body);
                }
            }
        } catch (RuntimeException caught) {
            failure = caught;
        } finally {
            exchange.response = null;
            if (response != null) {
                closeQuietly(response);
            }
            finish(exchange, failure == null ? null : transportFailure(failure));
        }
    }

    /** Settles an exchange and removes it from the active sets. */
    private void finish(Exchange exchange, @Nullable Throwable failure) {
        activeExchanges.remove(exchange);
        if (exchange.requestId != null) {
            exchangesById.remove(exchange.requestId, exchange);
        }
        if (failure == null) {
            exchange.future.complete(null);
        } else {
            exchange.future.completeExceptionally(failure);
        }
    }

    /** Aborts an exchange without waiting for its worker. */
    private void cancelExchange(Exchange exchange, McpException failure) {
        exchange.cancelled = true;
        Thread thread = exchange.thread;
        if (thread != null) {
            thread.interrupt();
        }
        HttpResponse response = exchange.response;
        if (response != null) {
            closeQuietly(response);
        }
        finish(exchange, failure);
    }

    /** Normalizes a worker failure to the module's exception family. */
    private static McpException transportFailure(Throwable failure) {
        if (failure instanceof McpException mcp) {
            return mcp;
        }
        return new McpException("The MCP exchange failed", failure);
    }

    /** Builds one request with the configured headers and the session's protocol state. */
    private HttpRequest newRequest(String method, @Nullable String contentType, @Nullable String accept,
            boolean timeout) {
        HttpRequest request = new HttpRequest(url);
        request.setMethod(method);
        for (Map.Entry<String, String> header : configuredHeaders.entrySet()) {
            request.getHeaders().put(header.getKey(), List.of(header.getValue()));
        }
        if (contentType != null) {
            request.getHeaders().put("Content-Type", List.of(contentType));
        }
        if (accept != null) {
            request.getHeaders().put("Accept", List.of(accept));
        }
        String session = sessionId;
        if (session != null) {
            request.getHeaders().put(SESSION_HEADER, List.of(session));
        }
        String version = protocolVersion;
        if (version != null) {
            request.getHeaders().put(PROTOCOL_HEADER, List.of(version));
        }
        HttpOptions options = new HttpOptions();
        options.setMaxFrameBytes(maxMessageBytes);
        if (timeout) {
            options.setResponseTimeout(requestTimeout);
        }
        request.setOptions(options);
        return request;
    }

    /** Keeps the session id the server assigned, when the response carries one. */
    private void captureSession(HttpResponse response) {
        String assigned = header(response, SESSION_HEADER);
        if (assigned != null) {
            sessionId = assigned;
        }
    }

    /** Reads a JSON body up to the configured message budget. */
    private static String readBody(HttpResponse response, int maxBytes) {
        try {
            InputStream body = response.getBody();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = body.read(buffer)) != -1) {
                total += read;
                if (total > maxBytes) {
                    throw new McpException("MCP response body exceeds " + maxBytes + " bytes");
                }
                out.write(buffer, 0, read);
            }
            return new String(out.toByteArray(), UTF_8);
        } catch (IOException failure) {
            throw new McpException("Reading the MCP response body failed", failure);
        }
    }

    /** Reads a bounded excerpt of a failed response's body for the error message. */
    private static String errorDetail(HttpResponse response) {
        try {
            String text = new String(response.getBody().readNBytes(ERROR_BODY_BYTES), UTF_8).trim();
            return text.isEmpty() ? "" : ": " + text;
        } catch (IOException failure) {
            return "";
        }
    }

    /** Hands every JSON-RPC message on an SSE stream to the handler. */
    private void readEventStream(HttpResponse response, Handler receiver) {
        SseEventStream stream = response.sseEventStream();
        if (stream == null) {
            throw new McpException("The MCP server answered text/event-stream without an event stream");
        }
        try {
            while (stream.hasNext()) {
                SseEvent event = stream.next();
                String data = event.getData();
                if (!data.isBlank()) {
                    receiver.onMessage(data);
                }
            }
        } catch (RuntimeException failure) {
            if (closed.get()) {
                throw new McpException("The MCP transport is closed", failure);
            }
            if (failure instanceof McpException mcp) {
                throw mcp;
            }
            String detail = failure.getMessage();
            throw new McpException(detail == null || detail.isBlank() ? "Reading the MCP event stream failed"
                    : "Reading the MCP event stream failed: " + detail, failure);
        } finally {
            try {
                stream.close();
            } catch (IOException ignored) {
                // The body is closed again with the response below.
            }
        }
    }

    /** Opens the background GET stream once, when the session asks for it. */
    private void startListening() {
        Handler receiver = handler;
        if (closed.get() || receiver == null || !listening.compareAndSet(false, true)) {
            return;
        }
        Thread thread = Thread.ofVirtual().name("mcp-http-sse").unstarted(this::listen);
        listenThread = thread;
        if (closed.get()) {
            thread.interrupt();
            return;
        }
        thread.start();
    }

    /** Reads server-initiated messages from the GET SSE stream until it ends or the transport closes. */
    private void listen() {
        Handler receiver = handler;
        if (receiver == null || closed.get()) {
            return;
        }
        HttpRequest request = newRequest(HttpRequest.GET, null, EVENT_STREAM, false);
        HttpResponse response = null;
        try {
            response = http.send(request);
            listenResponse = response;
            if (closed.get() || response.getStatusCode() != 200 || !isEventStream(response)) {
                return;
            }
            SseEventStream stream = response.sseEventStream();
            if (stream == null) {
                return;
            }
            while (!closed.get() && stream.hasNext()) {
                SseEvent event = stream.next();
                String data = event.getData();
                if (!data.isBlank()) {
                    receiver.onMessage(data);
                }
            }
        } catch (RuntimeException failure) {
            if (!closed.get()) {
                log.log(Level.FINE, "The MCP HTTP notification stream ended", failure);
            }
        } finally {
            listenResponse = null;
            if (response != null) {
                closeQuietly(response);
            }
        }
    }

    /** Tells the server the session is over on a virtual thread; a failure cannot fail a close. */
    private void terminateSession() {
        HttpRequest request = newRequest(HttpRequest.DELETE, null, null, true);
        Thread.ofVirtual().name("mcp-http-delete").start(() -> {
            try (HttpResponse response = http.send(request)) {
                // The status is the server's business; the session is being released either way.
            } catch (IOException | RuntimeException ignored) {
                // Best effort: the server may already be gone.
            }
        });
    }

    /** The first non-blank value of a header, matched without regard to case. */
    private static @Nullable String header(HttpResponse response, String name) {
        for (Map.Entry<String, List<String>> entry : response.getHeaders().entrySet()) {
            if (!name.equalsIgnoreCase(entry.getKey())) {
                continue;
            }
            for (String value : entry.getValue()) {
                if (!value.isBlank()) {
                    return value;
                }
            }
        }
        return null;
    }

    /** The response's media type, parameters stripped. */
    private static @Nullable String mediaType(HttpResponse response) {
        String contentType = header(response, "Content-Type");
        if (contentType == null) {
            return null;
        }
        int semicolon = contentType.indexOf(';');
        return (semicolon < 0 ? contentType : contentType.substring(0, semicolon)).trim();
    }

    /** Whether the response carries an SSE stream. */
    private static boolean isEventStream(HttpResponse response) {
        return EVENT_STREAM.equalsIgnoreCase(mediaType(response));
    }

    /** Releases a response, ignoring the failure of a connection that is already going away. */
    private static void closeQuietly(HttpResponse response) {
        try {
            response.close();
        } catch (IOException ignored) {
            // Closing is the last use of the response; nothing is left to act on.
        }
    }

    /** One in-flight POST exchange and its send future. */
    private static class Exchange {

        private final @Nullable String requestId;

        private final CompletableFuture<Void> future = new CompletableFuture<>();

        private volatile @Nullable Thread thread;

        private volatile @Nullable HttpResponse response;

        private volatile boolean cancelled;

        private Exchange(@Nullable String requestId) {
            this.requestId = requestId;
        }

    }

}
