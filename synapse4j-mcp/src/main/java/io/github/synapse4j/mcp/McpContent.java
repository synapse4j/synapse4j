package io.github.synapse4j.mcp;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;

import io.github.synapse4j.data.ContentPart;
import io.github.synapse4j.data.MediaPart;
import io.github.synapse4j.data.RawPart;
import io.github.synapse4j.data.TextPart;
import io.github.synapse4j.util.InputStreamSupplier;

/**
 * Translates the {@code content} array of an MCP tool result into the shared library's content
 * parts while keeping each block's own JSON beside its projection.
 *
 * <p>
 * Text, images and audio have shared shapes; a resource link becomes a text or media part by its
 * type, an embedded resource becomes the text or bytes it carries, and a block this library has no
 * shape for is kept whole as a {@link RawPart}.
 */
final class McpContent {

    private McpContent() {
    }

    /**
     * Reads a result's content array into blocks.
     *
     * @param content the array as read, or {@code null} when the result carried none
     * @return the blocks in order; never {@code null}
     */
    static List<McpContentBlock> blocks(@Nullable Object content) {
        if (content == null) {
            return List.of();
        }
        List<McpContentBlock> blocks = new ArrayList<>();
        for (Object block : McpValues.array(content, "MCP tool result content")) {
            Map<String, Object> raw = McpValues.freeze(McpValues.object(block, "MCP content block"));
            String type = McpValues.string(raw, "type", "MCP content block");
            blocks.add(new McpContentBlock(type, part(raw, type), raw));
        }
        return List.copyOf(blocks);
    }

    private static ContentPart part(Map<String, Object> block, @Nullable String type) {
        if ("text".equals(type)) {
            String text = McpValues.string(block, "text", "MCP text content block");
            return new TextPart(text == null ? "" : text);
        }
        if ("image".equals(type) || "audio".equals(type)) {
            String mimeType = McpValues.string(block, "mimeType", "MCP " + type + " content block");
            String data = McpValues.string(block, "data", "MCP " + type + " content block");
            if (data == null) {
                throw new McpException("MCP " + type + " content block carried no data");
            }
            return new MediaPart(mimeType,
                    InputStreamSupplier.of(decodeBase64(data, "MCP " + type + " content block")));
        }
        if ("resource_link".equals(type)) {
            return resourceLink(block);
        }
        if ("resource".equals(type)) {
            return embeddedResource(block);
        }
        return RawPart.of(block);
    }

    private static ContentPart resourceLink(Map<String, Object> block) {
        String uri = McpValues.string(block, "uri", "MCP resource_link content block");
        if (uri == null) {
            throw new McpException("MCP resource_link content block carried no uri");
        }
        String name = McpValues.string(block, "name", "MCP resource_link content block");
        String mimeType = McpValues.string(block, "mimeType", "MCP resource_link content block");
        String description = McpValues.string(block, "description", "MCP resource_link content block");
        if (mimeType != null && (mimeType.startsWith("image/") || mimeType.startsWith("audio/"))) {
            return new MediaPart(mimeType, uri, null, name, null);
        }
        StringBuilder text = new StringBuilder();
        if (name != null) {
            text.append(name).append(": ");
        }
        text.append(uri);
        if (description != null) {
            text.append(" (").append(description).append(')');
        }
        return new TextPart(text.toString());
    }

    private static ContentPart embeddedResource(Map<String, Object> block) {
        Map<String, Object> resource = McpValues.object(block.get("resource"), "MCP embedded resource");
        String text = McpValues.string(resource, "text", "MCP embedded resource");
        if (text != null) {
            return new TextPart(text);
        }
        String blob = McpValues.string(resource, "blob", "MCP embedded resource");
        if (blob != null) {
            String mimeType = McpValues.string(resource, "mimeType", "MCP embedded resource");
            return new MediaPart(mimeType, InputStreamSupplier.of(decodeBase64(blob, "MCP embedded resource")));
        }
        String uri = McpValues.string(resource, "uri", "MCP embedded resource");
        throw new McpException("MCP embedded resource carried neither text nor blob"
                + (uri == null ? "" : " (" + uri + ')'));
    }

    private static byte[] decodeBase64(String data, String what) {
        try {
            return Base64.getDecoder().decode(data);
        } catch (IllegalArgumentException failure) {
            throw new McpException(what + " carried invalid base64", failure);
        }
    }

}
