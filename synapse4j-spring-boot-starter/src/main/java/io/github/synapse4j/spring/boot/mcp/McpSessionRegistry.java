package io.github.synapse4j.spring.boot.mcp;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.springframework.beans.factory.InitializingBean;

import io.github.synapse4j.mcp.McpClient;
import io.github.synapse4j.mcp.McpException;
import io.github.synapse4j.mcp.McpSession;
import lombok.NonNull;
import lombok.extern.apachecommons.CommonsLog;

/**
 * The starter's MCP sessions, keyed by server alias, with one reconnect entry per alias.
 *
 * <p>
 * The registry holds connection state — the sessions and the clients that open them — not
 * conversation state; that belongs to the application, as it does for every chat call. Creating
 * the registry does no I/O: {@link #afterPropertiesSet()} connects every configured server once,
 * and Spring calls it before the context is ready. Connecting is eager and fail-fast: an
 * unreachable or invalid server prevents the context from starting, and a failure part-way closes
 * every session opened before it. {@link #close()} releases all sessions and is idempotent.
 *
 * <p>
 * {@link #reconnect(String)} opens a fresh session for one alias and swaps it in only after the
 * new connection succeeded; the previous session is closed after the swap. Concurrent calls for
 * the same alias share one reconnect, while different aliases proceed independently. A reconnect
 * never replays a tool call that already failed — a call that met an expired session must fail to
 * its caller, and the next call uses the fresh session through the registry's dynamic view.
 */
@CommonsLog
public class McpSessionRegistry implements InitializingBean, AutoCloseable {

    /** The clients that open one session per connect, in configuration order. */
    private final Map<String, McpClient> clients = new LinkedHashMap<>();

    /** Guards the session map and the closed flag. */
    private final Object lock = new Object();

    /** The connected sessions, keyed by server alias, in configuration order. */
    private final Map<String, McpSession> sessions = new LinkedHashMap<>();

    /** The reconnect in progress for an alias, so concurrent callers share one new session. */
    private final ConcurrentHashMap<String, CompletableFuture<McpSession>> reconnects = new ConcurrentHashMap<>();

    /** Whether this registry has been closed. */
    private final AtomicBoolean closed = new AtomicBoolean();

    /** Whether the eager connection pass has already run. */
    private final AtomicBoolean initialized = new AtomicBoolean();

    /**
     * A registry over the given clients; no connection is opened here.
     *
     * @param clients the clients that open sessions, keyed by server alias; never {@code null}
     * @throws IllegalArgumentException if an alias is blank or a client is {@code null}
     */
    public McpSessionRegistry(@NonNull Map<String, McpClient> clients) {
        clients.forEach((alias, client) -> {
            if (alias == null || alias.isBlank()) {
                throw new IllegalArgumentException("an MCP server alias must not be blank");
            }
            if (client == null) {
                throw new IllegalArgumentException("no MCP client for server \"" + alias + '"');
            }
            this.clients.put(alias, client);
        });
    }

    /**
     * Connects every configured server, in configuration order.
     *
     * <p>
     * A failure closes every session already opened by this pass and surfaces as a
     * {@link McpException} naming the server alias. The pass runs once; a later call does nothing.
     */
    @Override
    public void afterPropertiesSet() {
        if (!initialized.compareAndSet(false, true)) {
            return;
        }
        Map<String, McpSession> opened = new LinkedHashMap<>();
        for (Map.Entry<String, McpClient> entry : clients.entrySet()) {
            String alias = entry.getKey();
            try {
                opened.put(alias, entry.getValue().connect());
            } catch (RuntimeException | Error failure) {
                closeAll(opened.values());
                if (failure instanceof Error error) {
                    throw error;
                }
                throw connectionFailure(alias, failure);
            }
        }
        boolean discard;
        synchronized (lock) {
            discard = closed.get();
            if (!discard) {
                sessions.putAll(opened);
            }
        }
        if (discard) {
            closeAll(opened.values());
            throw new IllegalStateException("MCP session registry is closed");
        }
    }

    /**
     * The current sessions, keyed by server alias, in configuration order.
     *
     * @return an immutable snapshot; never {@code null}
     */
    public Map<String, McpSession> sessions() {
        synchronized (lock) {
            return Collections.unmodifiableMap(new LinkedHashMap<>(sessions));
        }
    }

    /**
     * The current session for one server alias.
     *
     * @param alias the server alias; never {@code null}
     * @return the connected session; never {@code null}
     * @throws IllegalArgumentException if no server carries that alias
     */
    public McpSession session(@NonNull String alias) {
        McpSession session;
        synchronized (lock) {
            session = sessions.get(alias);
        }
        if (session == null) {
            throw new IllegalArgumentException("no MCP session named \"" + alias + '"');
        }
        return session;
    }

    /**
     * Opens a fresh session for one alias and swaps it in after the new connection succeeded.
     *
     * <p>
     * Concurrent calls for the same alias share the one reconnect in progress and answer the same
     * new session. A connect failure leaves the previous session in place and throws a
     * {@link McpException} naming the alias. On success the previous session is closed; its
     * in-flight calls fail, and no failed tool call is replayed.
     *
     * @param alias the server alias; never {@code null}
     * @return the fresh session; never {@code null}
     * @throws IllegalArgumentException if no server carries that alias
     * @throws IllegalStateException    if this registry has been closed
     */
    public McpSession reconnect(@NonNull String alias) {
        if (!clients.containsKey(alias)) {
            throw new IllegalArgumentException("no MCP server named \"" + alias + '"');
        }
        if (closed.get()) {
            throw new IllegalStateException("MCP session registry is closed");
        }
        CompletableFuture<McpSession> mine = new CompletableFuture<>();
        CompletableFuture<McpSession> existing = reconnects.putIfAbsent(alias, mine);
        if (existing != null) {
            return awaitReconnect(alias, existing);
        }
        try {
            McpClient client = clients.get(alias);
            if (client == null) {
                throw new IllegalArgumentException("no MCP server named \"" + alias + '"');
            }
            McpSession fresh;
            try {
                fresh = client.connect();
            } catch (RuntimeException | Error failure) {
                if (failure instanceof Error error) {
                    throw error;
                }
                throw connectionFailure(alias, failure);
            }
            McpSession previous;
            synchronized (lock) {
                if (closed.get()) {
                    fresh.close();
                    throw new IllegalStateException("MCP session registry is closed");
                }
                previous = sessions.put(alias, fresh);
            }
            if (previous != null && previous != fresh) {
                closeQuietly(previous);
            }
            mine.complete(fresh);
            return fresh;
        } catch (RuntimeException | Error failure) {
            mine.completeExceptionally(failure);
            throw failure;
        } finally {
            reconnects.remove(alias, mine);
        }
    }

    /**
     * Closes every session and releases the registry. Idempotent.
     */
    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        List<McpSession> toClose;
        synchronized (lock) {
            toClose = new ArrayList<>(sessions.values());
            sessions.clear();
        }
        closeAll(toClose);
    }

    private static McpSession awaitReconnect(String alias, CompletableFuture<McpSession> inFlight) {
        try {
            return inFlight.join();
        } catch (CompletionException failure) {
            Throwable cause = failure.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            if (cause instanceof Error error) {
                throw error;
            }
            throw new McpException("Reconnecting MCP server \"" + alias + "\" failed", cause);
        }
    }

    private static McpException connectionFailure(String alias, Throwable failure) {
        String detail = failure.getMessage();
        String message = "Connecting MCP server \"" + alias + "\" failed"
                + (detail == null || detail.isBlank() ? "" : ": " + detail);
        return new McpException(message, failure);
    }

    private static void closeAll(Iterable<McpSession> sessions) {
        for (McpSession session : sessions) {
            closeQuietly(session);
        }
    }

    private static void closeQuietly(McpSession session) {
        try {
            session.close();
        } catch (RuntimeException failure) {
            log.warn("Closing an MCP session failed", failure);
        }
    }

}
