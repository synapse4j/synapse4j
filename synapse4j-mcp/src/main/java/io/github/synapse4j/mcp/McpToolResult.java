package io.github.synapse4j.mcp;

import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;

import io.github.synapse4j.data.ContentPart;
import lombok.Getter;
import lombok.NonNull;

/**
 * The complete answer of one MCP {@code tools/call}, kept in both views: the shared-model parts a
 * chat client consumes, and the MCP result itself with its error flag, structured content, result
 * metadata and raw content blocks.
 *
 * <p>
 * The parts are the projection for the model-facing protocols; {@link #getBlocks()}, the structured
 * content and {@link #getRaw()} retain what that projection cannot express. The raw object keeps
 * the whole result — every member the server sent, known or not — so nothing is lost at this
 * boundary.
 */
@Getter
public class McpToolResult {

    /** The result's content blocks in server order, each with its shared-model part and raw JSON. */
    @NonNull
    private final List<McpContentBlock> blocks;

    /** The shared-model projection of the blocks, in order. */
    @NonNull
    private final List<ContentPart> parts;

    /** Whether the server marked the result as an error. */
    private final boolean error;

    /** The structured content object when the server sent one, or {@code null}. */
    private final @Nullable Map<String, Object> structuredContent;

    /** The result's {@code _meta} object, or {@code null} when it carried none. */
    private final @Nullable Map<String, Object> meta;

    /** The whole result object as the server sent it, unknown members included. */
    @NonNull
    private final Map<String, Object> raw;

    /**
     * Builds a result from its parsed views.
     *
     * @param blocks            the content blocks; never {@code null}
     * @param error             whether the server marked it as an error
     * @param structuredContent the structured content, or {@code null}
     * @param meta              the result metadata, or {@code null}
     * @param raw               the whole result object; never {@code null}
     */
    public McpToolResult(@NonNull List<McpContentBlock> blocks, boolean error,
            @Nullable Map<String, Object> structuredContent, @Nullable Map<String, Object> meta,
            @NonNull Map<String, Object> raw) {
        this.blocks = List.copyOf(blocks);
        this.parts = this.blocks.stream().map(McpContentBlock::getPart).toList();
        this.error = error;
        this.structuredContent = structuredContent == null ? null : McpValues.freeze(structuredContent);
        this.meta = meta == null ? null : McpValues.freeze(meta);
        this.raw = McpValues.freeze(raw);
    }

}
