package io.github.synapse4j.mcp;

import java.util.ArrayList;
import java.util.List;

import io.github.synapse4j.data.ContentPart;
import io.github.synapse4j.data.TextPart;
import io.github.synapse4j.exception.SynapseException;
import lombok.Getter;
import lombok.NonNull;

/**
 * A tool call the MCP server answered with {@code isError: true}: the tool ran and reported its own
 * failure, rather than the exchange failing.
 *
 * <p>
 * The message carries the text the server put in the result, so a caller or an error handler that
 * only reads text sees what the tool said. The full {@link McpToolResult} is kept as {@link #getResult()},
 * including structured content, result metadata and raw content blocks, and {@link #getParts()} is
 * the shared-model projection of its blocks. The library's default tool executor treats this as a
 * failed call and hands it to the configured error policy.
 */
public class McpToolException extends SynapseException {

    /** The complete server result, kept losslessly. */
    @Getter
    private final McpToolResult result;

    /**
     * Builds the failure from the server's error result.
     *
     * @param toolName the remote tool name the server answered for; never {@code null}
     * @param result   the complete result; never {@code null}
     */
    public McpToolException(@NonNull String toolName, @NonNull McpToolResult result) {
        super(message(toolName, result.getParts()));
        this.result = result;
    }

    /**
     * The shared-model projection of the result's content blocks.
     *
     * @return the parts; never {@code null}
     */
    public List<ContentPart> getParts() {
        return result.getParts();
    }

    private static String message(String toolName, List<ContentPart> parts) {
        List<String> texts = new ArrayList<>();
        for (ContentPart part : parts) {
            if (part instanceof TextPart text && text.getText() != null) {
                texts.add(text.getText());
            }
        }
        String prefix = "MCP tool \"" + toolName + "\" reported an error";
        return texts.isEmpty() ? prefix : prefix + ": " + String.join("\n", texts);
    }

}
