package io.github.synapse4j.mcp;

import java.util.Map;

import org.jspecify.annotations.Nullable;

import io.github.synapse4j.data.ContentPart;
import lombok.Getter;
import lombok.NonNull;

/**
 * One content block of an MCP tool result, in both views: the shared-model {@link ContentPart} the
 * chat protocols consume, and the block's own JSON as the server sent it.
 *
 * <p>
 * The raw object keeps what the shared model does not carry — block {@code annotations}, block
 * {@code _meta}, an embedded resource's {@code uri} and {@code mimeType}, the members of a
 * resource link — so an application that needs the server's full answer reads it here rather than
 * from the projection.
 */
@Getter
public class McpContentBlock {

    /** The block's {@code type} as the server spelled it. */
    private final @Nullable String type;

    /** The block projected into the shared content model. */
    @NonNull
    private final ContentPart part;

    /** The block's own JSON object exactly as received. */
    @NonNull
    private final Map<String, Object> raw;

    /**
     * @param type the block type, or {@code null} when the block carried none
     * @param part the shared-model projection; never {@code null}
     * @param raw  the block object; never {@code null}
     */
    public McpContentBlock(@Nullable String type, @NonNull ContentPart part, @NonNull Map<String, Object> raw) {
        this.type = type;
        this.part = part;
        this.raw = McpValues.freeze(raw);
    }

    /**
     * The block's {@code annotations} object, or {@code null} when it carried none.
     *
     * @return the annotations as read; never changed afterwards
     */
    public @Nullable Map<String, Object> getAnnotations() {
        Object annotations = raw.get("annotations");
        return annotations == null ? null
                : McpValues.freeze(McpValues.object(annotations, "MCP content block annotations"));
    }

    /**
     * The block's {@code _meta} object, or {@code null} when it carried none.
     *
     * @return the metadata as read; never changed afterwards
     */
    public @Nullable Map<String, Object> getMeta() {
        Object meta = raw.get("_meta");
        return meta == null ? null : McpValues.freeze(McpValues.object(meta, "MCP content block _meta"));
    }

}
