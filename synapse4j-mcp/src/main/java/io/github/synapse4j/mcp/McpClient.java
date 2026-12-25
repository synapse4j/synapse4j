package io.github.synapse4j.mcp;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import io.github.synapse4j.http.HttpClient;
import io.github.synapse4j.json.JsonCodec;
import io.github.synapse4j.mcp.http.StreamableHttpTransport;
import io.github.synapse4j.mcp.stdio.StdioTransport;
import lombok.NonNull;

/**
 * Opens MCP sessions: a connected exchange with one MCP server, over Streamable HTTP or stdio.
 *
 * <p>
 * A client is a connection plan, not a live connection: it holds how transports are built, the
 * codec and the configuration, and starts the exchange on {@link #connect()}. A client built by
 * {@link #http} or {@link #stdio} creates a fresh transport on every {@code connect()}, so after a
 * session expires ({@link McpSessionExpiredException}) the application calls {@code connect()}
 * again for a clean session instead of replaying a request on the old one. A client handed one
 * concrete {@link McpTransport} can connect once, because that transport is spent by its session.
 *
 * <p>
 * The JSON codec and the HTTP client are the application's own, the same instances the rest of the
 * stack uses: JSON-RPC framing and MCP tool schemas go through the {@link JsonCodec}, and the HTTP
 * transport sends through the {@link HttpClient}, so swapping either is a configuration choice
 * here as everywhere else. A transport of the application's own — a different wire, or a scripted
 * one in a test — is used by handing it to the constructor, or a factory of one to
 * {@link #transportFactory}.
 */
public class McpClient {

    /** Produces a fresh transport for each session this client opens. */
    private final Supplier<McpTransport> transports;

    /** Whether this client was given one concrete transport, which can be spent only once. */
    private final boolean singleUse;

    /** Whether the single-use transport has been spent. */
    private final AtomicBoolean connected = new AtomicBoolean();

    /** The codec for JSON-RPC messages and tool schemas. */
    private final JsonCodec codec;

    /** The server configuration. */
    private final McpConfig config;

    /**
     * A client over one transport the caller supplies; it can open one session.
     *
     * @param transport the transport to connect with; never {@code null}
     * @param codec     the codec for JSON-RPC messages and tool schemas; never {@code null}
     * @param config    the server configuration; never {@code null}
     */
    public McpClient(@NonNull McpTransport transport, @NonNull JsonCodec codec, @NonNull McpConfig config) {
        this(() -> transport, true, codec, config);
    }

    private McpClient(Supplier<McpTransport> transports, boolean singleUse, JsonCodec codec, McpConfig config) {
        this.transports = transports;
        this.singleUse = singleUse;
        this.codec = codec;
        this.config = config;
    }

    /**
     * A client whose every {@link #connect()} opens a fresh transport from the given factory.
     * This is how an application reconnects after a session expires without building a new client.
     *
     * @param transports supplies one transport per session; never {@code null}, and must answer a
     *                       non-null transport each time
     * @param codec      the codec for JSON-RPC messages and tool schemas; never {@code null}
     * @param config     the server configuration; never {@code null}
     * @return the client; never {@code null}
     */
    public static McpClient transportFactory(@NonNull Supplier<McpTransport> transports,
            @NonNull JsonCodec codec, @NonNull McpConfig config) {
        return new McpClient(transports, false, codec, config);
    }

    /**
     * A client speaking MCP over Streamable HTTP through the given HTTP client. Each
     * {@link #connect()} opens a fresh transport, so an expired session can be replaced by
     * connecting again.
     *
     * @param http   the HTTP client to send through; never {@code null}
     * @param codec  the codec for JSON-RPC messages and tool schemas; never {@code null}
     * @param config the server configuration, carrying the endpoint URL; never {@code null}
     * @return the client; never {@code null}
     * @throws IllegalArgumentException if {@code config.url} is missing or blank, the name is
     *                                      blank, or the timeout or message budget is not positive
     */
    public static McpClient http(@NonNull HttpClient http, @NonNull JsonCodec codec, @NonNull McpConfig config) {
        validateCommon(config);
        if (config.getUrl() == null || config.getUrl().isBlank()) {
            throw new IllegalArgumentException("McpConfig.url is required for a Streamable HTTP MCP connection");
        }
        return new McpClient(() -> new StreamableHttpTransport(http, config), false, codec, config);
    }

    /**
     * A client speaking MCP over stdio to a server process it starts. Each {@link #connect()}
     * starts a fresh process and transport, so an expired session can be replaced by connecting
     * again.
     *
     * @param codec  the codec for JSON-RPC messages and tool schemas; never {@code null}
     * @param config the server configuration, carrying the executable and its arguments; never
     *                   {@code null}
     * @return the client; never {@code null}
     * @throws IllegalArgumentException if {@code config.command} is missing or blank, the name is
     *                                      blank, or the message budget is not positive
     */
    public static McpClient stdio(@NonNull JsonCodec codec, @NonNull McpConfig config) {
        validateCommon(config);
        if (config.getCommand() == null || config.getCommand().isBlank()) {
            throw new IllegalArgumentException("McpConfig.command is required for a stdio MCP connection");
        }
        return new McpClient(() -> new StdioTransport(config), false, codec, config);
    }

    private static void validateCommon(McpConfig config) {
        if (config.getName().isBlank()) {
            throw new IllegalArgumentException("McpConfig.name must not be blank");
        }
        if (config.getRequestTimeout().isZero() || config.getRequestTimeout().isNegative()
                || config.getRequestTimeout().toMillis() <= 0) {
            throw new IllegalArgumentException("McpConfig.requestTimeout must be positive");
        }
        if (config.getMaxMessageBytes() <= 0) {
            throw new IllegalArgumentException("McpConfig.maxMessageBytes must be positive");
        }
    }

    /**
     * Connects to the server and performs the MCP handshake.
     *
     * <p>
     * The returned session is connected and its first tool list is loaded when the server declares
     * the tools capability. A failure at any step closes the transport before throwing, so a client
     * that failed to connect holds nothing open. A client built by {@link #http} or
     * {@link #stdio} may be connected again after a session expires; a client handed one concrete
     * transport refuses a second connection.
     *
     * @return the connected session; never {@code null}
     * @throws McpException             if the handshake or the first tool listing fails, the server
     *                                      does not answer within the configured timeout, or the
     *                                      server reports an expired session
     * @throws IllegalArgumentException if the configuration's name is blank, or its timeout or
     *                                      message budget is not positive
     * @throws IllegalStateException    if a single-use client has already connected
     */
    public McpSession connect() {
        if (singleUse && !connected.compareAndSet(false, true)) {
            throw new IllegalStateException("this MCP client has already connected");
        }
        McpTransport transport = Objects.requireNonNull(transports.get(),
                "an MCP transport factory answered null");
        return McpSession.open(transport, codec, config);
    }

}
