package io.github.synapse4j.mcp;

import java.util.Map;

import org.jspecify.annotations.Nullable;

import lombok.Getter;
import lombok.NonNull;

/**
 * The {@code annotations} object of an MCP tool declaration: hints an application may use for
 * policy, such as refusing a tool whose {@code destructiveHint} is set, or running one marked
 * {@code readOnlyHint} without confirmation.
 *
 * <p>
 * The named hints are read when the server spells them; the raw object is kept whole so a hint
 * this version does not model, and any {@code _meta} it carries, survives construction.
 */
@Getter
public class McpToolAnnotations {

    /** Whether the tool is expected to leave its environment unchanged; {@code null} when unstated. */
    private final @Nullable Boolean readOnlyHint;

    /** Whether the tool may perform destructive updates; {@code null} when unstated. */
    private final @Nullable Boolean destructiveHint;

    /** Whether repeated calls with the same arguments have no additional effect; {@code null} when unstated. */
    private final @Nullable Boolean idempotentHint;

    /** Whether the tool may interact with entities outside its server's control; {@code null} when unstated. */
    private final @Nullable Boolean openWorldHint;

    /** The annotations exactly as the server spelled them, unknown members included. */
    @NonNull
    private final Map<String, Object> raw;

    /**
     * Reads an annotations object from its members.
     *
     * @param raw the annotations object as read; never {@code null}
     */
    public McpToolAnnotations(@NonNull Map<String, Object> raw) {
        Map<String, Object> frozen = McpValues.freeze(raw);
        this.readOnlyHint = McpValues.bool(frozen, "readOnlyHint", "MCP tool annotations");
        this.destructiveHint = McpValues.bool(frozen, "destructiveHint", "MCP tool annotations");
        this.idempotentHint = McpValues.bool(frozen, "idempotentHint", "MCP tool annotations");
        this.openWorldHint = McpValues.bool(frozen, "openWorldHint", "MCP tool annotations");
        this.raw = frozen;
    }

}
