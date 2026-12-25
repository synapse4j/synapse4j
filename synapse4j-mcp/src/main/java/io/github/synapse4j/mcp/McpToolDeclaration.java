package io.github.synapse4j.mcp;

import java.util.Map;

import org.jspecify.annotations.Nullable;

import io.github.synapse4j.json.JsonSchema;
import lombok.Getter;
import lombok.NonNull;

/**
 * One tool declaration as the MCP server sent it, kept without loss: the modelled members are
 * answered by their own getters, and the raw object retains every member — a title, output schema,
 * annotation, {@code _meta}, or a field added by a later protocol revision — exactly as it came.
 *
 * <p>
 * This is the MCP-side view of a tool; the declaration the model sees is the core
 * {@link io.github.synapse4j.tool.ToolDefinition} on the corresponding
 * {@link io.github.synapse4j.tool.Tool}, which carries only the shared model's fields. Use this
 * type for policy decisions, structured output handling, or anything else that needs the server's
 * own words.
 */
@Getter
public class McpToolDeclaration {

    /** The tool name the server knows it by. */
    @NonNull
    private final String name;

    /** A human-facing title, or {@code null} when the server sent none. */
    private final @Nullable String title;

    /** What the tool does, or {@code null} when the server sent none. */
    private final @Nullable String description;

    /** The arguments schema, or {@code null} when the declaration carried none. */
    private final @Nullable JsonSchema inputSchema;

    /** The output schema, or {@code null} when the server sent none. */
    private final @Nullable JsonSchema outputSchema;

    /** The behaviour hints, or {@code null} when the declaration carried none. */
    private final @Nullable McpToolAnnotations annotations;

    /** The declaration's {@code _meta} object, or {@code null} when it carried none. */
    private final @Nullable Map<String, Object> meta;

    /** The whole declaration as the server sent it, unknown members included. */
    @NonNull
    private final Map<String, Object> raw;

    /**
     * Creates a declaration from its parsed fields and raw object.
     *
     * @param name         the remote tool name; never {@code null}
     * @param title        the title, or {@code null}
     * @param description  the description, or {@code null}
     * @param inputSchema  the input schema, or {@code null}
     * @param outputSchema the output schema, or {@code null}
     * @param annotations  the annotations, or {@code null}
     * @param meta         the {@code _meta} object, or {@code null}
     * @param raw          the whole declaration; never {@code null}
     */
    public McpToolDeclaration(@NonNull String name, @Nullable String title, @Nullable String description,
            @Nullable JsonSchema inputSchema, @Nullable JsonSchema outputSchema,
            @Nullable McpToolAnnotations annotations, @Nullable Map<String, Object> meta,
            @NonNull Map<String, Object> raw) {
        this.name = name;
        this.title = title;
        this.description = description;
        this.inputSchema = inputSchema;
        this.outputSchema = outputSchema;
        this.annotations = annotations;
        this.meta = meta == null ? null : McpValues.freeze(meta);
        this.raw = McpValues.freeze(raw);
    }

}
