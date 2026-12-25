package io.github.synapse4j.mcp;

import org.jspecify.annotations.Nullable;

import io.github.synapse4j.exception.SynapseException;

/**
 * A failure of the MCP exchange: the server refused a request, answered an error, stopped answering
 * within the session's timeout, or the transport broke underneath.
 *
 * <p>
 * It extends {@link SynapseException}, so a caller already handling failed calls catches it the
 * same way; it is distinct from {@link McpToolException}, which reports a tool call the server
 * answered as failed rather than a failure of the protocol exchange itself.
 */
public class McpException extends SynapseException {

    /**
     * @param message what failed
     */
    public McpException(@Nullable String message) {
        super(message);
    }

    /**
     * @param message what failed
     * @param cause   the failure underneath
     */
    public McpException(@Nullable String message, @Nullable Throwable cause) {
        super(message, cause);
    }

}
