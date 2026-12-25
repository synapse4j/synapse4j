package io.github.synapse4j.spring.boot.mcp;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.github.synapse4j.chat.ChatClient;
import io.github.synapse4j.data.ChatRequest;
import io.github.synapse4j.mcp.McpException;
import io.github.synapse4j.mcp.McpSession;
import io.github.synapse4j.tool.Tool;
import io.github.synapse4j.tool.ToolProvider;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

/**
 * Lends the tools of every current session in the registry, reading the registry anew on every
 * request preparation so a reconnect or a {@code tools/list_changed} refresh is seen.
 *
 * <p>
 * Two names offered by MCP servers, or a name already carried by a default tool of the client,
 * fail preparation with an {@link McpException} rather than letting one silently replace the
 * other. A tool the request itself carries is not checked: the request wins by the core contract.
 * Other tool providers are not consulted, because asking them could trigger their own work.
 */
@RequiredArgsConstructor
class RegistryToolProvider implements ToolProvider {

    /** The registry whose current sessions are lent; never {@code null}. */
    @NonNull
    private final McpSessionRegistry registry;

    /**
     * Refuses a tool name offered by more than one current MCP session.
     *
     * @throws McpException if two sessions present the same tool name
     */
    void requireDistinctNames() {
        Map<String, String> owners = new LinkedHashMap<>();
        for (Map.Entry<String, McpSession> entry : registry.sessions().entrySet()) {
            for (Tool tool : entry.getValue().tools()) {
                String name = tool.name();
                String previous = owners.putIfAbsent(name, entry.getKey());
                if (previous != null) {
                    throw new McpException("MCP tool name collision: \"" + name + "\" is offered by servers \""
                            + previous + "\" and \"" + entry.getKey() + '"');
                }
            }
        }
    }

    @Override
    public List<Tool> tools(ChatClient client, ChatRequest request) {
        Map<String, Tool> combined = new LinkedHashMap<>();
        Map<String, String> owners = new LinkedHashMap<>();
        Set<String> defaults = new HashSet<>();
        for (Tool tool : client.defaultTools()) {
            defaults.add(tool.name());
        }
        for (Map.Entry<String, McpSession> entry : registry.sessions().entrySet()) {
            for (Tool tool : entry.getValue().tools()) {
                String name = tool.name();
                String previous = owners.putIfAbsent(name, entry.getKey());
                if (previous != null) {
                    throw new McpException("MCP tool name collision: \"" + name + "\" is offered by servers \""
                            + previous + "\" and \"" + entry.getKey() + '"');
                }
                if (defaults.contains(name)) {
                    throw new McpException("MCP tool \"" + name + "\" from server \"" + entry.getKey()
                            + "\" collides with a default tool of the chat client");
                }
                combined.put(name, tool);
            }
        }
        return List.copyOf(combined.values());
    }

}
