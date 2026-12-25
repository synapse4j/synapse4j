package io.github.synapse4j.mcp;

import java.util.List;

import org.jspecify.annotations.Nullable;

import io.github.synapse4j.data.ChatContext;
import io.github.synapse4j.data.ContentPart;
import io.github.synapse4j.tool.Tool;
import io.github.synapse4j.tool.ToolDefinition;
import lombok.NonNull;

/**
 * One tool an MCP server offers, presented to a chat client as a {@link Tool}.
 *
 * <p>
 * The declaration is the one read when the session's tool list was refreshed, with the presented
 * name the session's naming rule gave it; executing the tool sends {@code tools/call} for the
 * remote name and projects the answer's content into shared parts. The server's full declaration
 * and result stay available through {@link #getDeclaration()} and
 * {@link McpSession#callTool(String, String)}; a result the server marked as an error raises
 * {@link McpToolException}, which carries that complete result.
 */
public class McpTool implements Tool {

    /** The server's declaration as read, kept losslessly. */
    private final McpToolDeclaration declaration;

    /** The declaration presented to the chat model, with the name this tool is registered under. */
    private final ToolDefinition definition;

    /** The session that runs the call and whose tool list holds this declaration. */
    private final McpSession session;

    /**
     * @param declaration the server's declaration; never {@code null}
     * @param definition  the declaration presented to the model; never {@code null}
     * @param session     the session that runs the call; never {@code null}
     */
    public McpTool(@NonNull McpToolDeclaration declaration, @NonNull ToolDefinition definition,
            @NonNull McpSession session) {
        this.declaration = declaration;
        this.definition = definition;
        this.session = session;
    }

    /**
     * The declaration of this tool, for the request.
     *
     * @return this tool as the model sees it; never {@code null}
     */
    @Override
    public ToolDefinition definition() {
        return definition;
    }

    /**
     * The server's declaration, without loss of fields the shared model does not carry.
     *
     * @return the declaration; never {@code null}
     */
    public McpToolDeclaration getDeclaration() {
        return declaration;
    }

    /**
     * The name the MCP server knows this tool by, before the naming rule prefixed or mapped it.
     *
     * @return the remote name; never {@code null}
     */
    public String getRemoteName() {
        return declaration.getName();
    }

    /**
     * {@inheritDoc}
     *
     * @param arguments the arguments the model produced, as JSON text
     * @param context   the conversation this call belongs to; {@code null} when none was attached
     * @return the parts the MCP server answered with; never {@code null}
     * @throws Exception if the call fails, is cancelled, or the server marks the result as an error
     */
    @Override
    public List<ContentPart> execute(@Nullable String arguments, @Nullable ChatContext context) throws Exception {
        McpToolResult result = session.callTool(declaration.getName(), arguments);
        if (result.isError()) {
            throw new McpToolException(declaration.getName(), result);
        }
        return result.getParts();
    }

}
