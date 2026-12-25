package io.github.synapse4j.mcp;

import java.util.concurrent.CompletableFuture;

import org.jspecify.annotations.Nullable;

/**
 * The message channel under one MCP session: complete JSON-RPC messages as text, in both
 * directions.
 *
 * <p>
 * A transport moves text and knows nothing of methods or identifiers beyond the request id the
 * session hands it for cancellation; the session owns JSON-RPC, matching responses to requests and
 * deciding what notifications mean. {@link #start(Handler)} is called once before the first send.
 * {@link #send(String, String)} must not block waiting for the peer's answer: a transport does its
 * network or process I/O on its own thread and delivers incoming messages through the handler. The
 * returned future completes when that message's exchange has finished — for HTTP after the status
 * and body or SSE stream have been dealt with, for stdio after the line was written and flushed —
 * or completes exceptionally with an {@link McpException} when that send failed. A failed send
 * fails only its message unless the transport itself broke, in which case
 * {@link Handler#onFailure(Throwable)} is also called.
 *
 * <p>
 * Handler callbacks may arrive concurrently from several transports threads — parallel POSTs and a
 * notification stream, for example — and no ordering is promised between separate exchanges; the
 * order within one response stream is preserved. A handler must therefore be safe to call from
 * several threads. {@link #cancel(String)} is called from another thread to abort one request's
 * exchange; it is best effort and must return without waiting for the peer.
 *
 * <p>
 * The two transports this module ships are the Streamable HTTP transport in
 * {@code io.github.synapse4j.mcp.http} and the stdio transport in
 * {@code io.github.synapse4j.mcp.stdio}; a transport of an application's own is used by handing
 * it to {@link McpClient}.
 *
 * <p>
 * A send that cannot start at all — a closed transport, for instance — throws {@link McpException};
 * a connection that breaks while idle is reported through {@link Handler#onFailure(Throwable)}.
 * {@link #close()} is idempotent and releases everything the transport holds without closing
 * anything it did not open; it must not wait for a peer that stopped answering.
 */
public interface McpTransport extends AutoCloseable {

    /**
     * Starts receiving from the peer and binds the handler every incoming message is delivered to.
     *
     * @param handler the receiver; never {@code null}
     */
    void start(Handler handler);

    /**
     * Starts sending one complete JSON-RPC message without blocking for the peer's answer.
     *
     * @param message   the JSON text of the message; never {@code null}
     * @param requestId the JSON-RPC id the message carries when it is a request this session
     *                      expects an answer to, or {@code null} for a notification or a response
     *                      the session is answering
     * @return a future completing when the send is finished, or exceptionally with a
     *         {@link McpException} when it fails; never {@code null}
     * @throws McpException if the transport is closed or not started, before the send begins
     */
    CompletableFuture<Void> send(String message, @Nullable String requestId);

    /**
     * Aborts the exchange of the request with the given id, if it is still in flight. The future
     * returned by {@link #send(String, String)} for it completes exceptionally. Best effort,
     * idempotent, and safe to call from any thread without waiting for the peer.
     *
     * @param requestId the JSON-RPC id of the request to cancel; never {@code null}
     */
    default void cancel(String requestId) {
    }

    /**
     * Tells the transport which protocol version the session negotiated, after the initialize
     * handshake; a transport whose wire carries the version as configuration (Streamable HTTP's
     * {@code MCP-Protocol-Version}) keeps it for later requests, and one that does not ignores this.
     *
     * @param protocolVersion the version the server and client agreed on; never {@code null}
     */
    default void setProtocolVersion(String protocolVersion) {
    }

    /**
     * Starts any stream the transport keeps open for server-initiated messages, after the client
     * has successfully sent {@code notifications/initialized}. A transport without such a stream
     * ignores this.
     */
    default void startNotificationStream() {
    }

    /**
     * Releases the transport and every connection or process it owns. Idempotent, safe to call from
     * any thread, and never waits for the peer to answer.
     */
    @Override
    void close();

    /**
     * Receives what arrives from the peer.
     *
     * <p>
     * A handle may be invoked concurrently from several threads — parallel sends and a notification
     * stream run independently — with no ordering guarantee between separate exchanges. Messages of
     * one response stream arrive in their stream's order. Implementations of this interface must be
     * thread-safe.
     */
    interface Handler {

        /**
         * One incoming message: a JSON-RPC response, notification or request.
         *
         * @param message the JSON text of the message; never {@code null}
         */
        void onMessage(String message);

        /**
         * The transport broke while the session was still using it. Called at most once; the
         * session fails what is pending and refuses further calls.
         *
         * @param failure what broke
         */
        default void onFailure(Throwable failure) {
        }
    }

}
