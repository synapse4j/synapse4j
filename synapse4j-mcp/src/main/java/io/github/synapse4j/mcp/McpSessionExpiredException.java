package io.github.synapse4j.mcp;

import org.jspecify.annotations.Nullable;

/**
 * The MCP server reported that the session is gone: a request carrying the session id received
 * HTTP 404, which Streamable HTTP defines as the server having terminated the session.
 *
 * <p>
 * The session that raised this is spent and refuses further requests with the same exception; its
 * in-flight requests fail too. A tool call that met this failure is never retried automatically,
 * because the call may have reached the server before the session ended and may have side effects.
 * To continue, the application opens a fresh session — {@link McpClient#connect()} on a client
 * built by {@link McpClient#http} creates a new transport each time — and registers the tools from
 * the new session.
 */
public class McpSessionExpiredException extends McpException {

    /**
     * @param message what the server answered
     */
    public McpSessionExpiredException(@Nullable String message) {
        super(message);
    }

    /**
     * @param message what the server answered
     * @param cause   the failure underneath
     */
    public McpSessionExpiredException(@Nullable String message, @Nullable Throwable cause) {
        super(message, cause);
    }

}
