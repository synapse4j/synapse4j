package io.github.synapse4j.mcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.synapse4j.tool.Tool;
import io.github.synapse4j.tool.ToolProvider;
import lombok.NonNull;

/**
 * Helpers for combining several MCP sessions.
 *
 * <p>
 * A session's own {@link McpSession#toolProvider()} lends that session's tools and knows nothing
 * of other sessions; registering several of them on one chat client would let a later session
 * replace a tool of the same name, because the client's tool merge is deliberately last-wins.
 * The provider here combines sessions and refuses a presented name offered by two sessions, so a
 * multi-server setup fails loudly instead of losing a tool.
 */
public class McpSessions {

    private McpSessions() {
    }

    /**
     * A provider lending the tools of every given session and refusing duplicate presented names.
     *
     * @param sessions the sessions to combine; never {@code null}, and no element may be {@code null}
     * @return the provider; never {@code null}
     * @throws IllegalArgumentException if no session or a {@code null} element is given
     */
    public static ToolProvider toolProvider(@NonNull McpSession... sessions) {
        if (sessions.length == 0) {
            throw new IllegalArgumentException("at least one MCP session is required");
        }
        List<McpSession> members = new ArrayList<>(sessions.length);
        for (McpSession session : sessions) {
            if (session == null) {
                throw new IllegalArgumentException("an MCP session must not be null");
            }
            members.add(session);
        }
        return (client, request) -> {
            Map<String, Tool> combined = new LinkedHashMap<>();
            for (McpSession session : members) {
                for (Tool tool : session.tools()) {
                    Tool previous = combined.putIfAbsent(tool.name(), tool);
                    if (previous != null) {
                        throw new McpException(
                                "MCP tool name collision: \"" + tool.name() + "\" is offered by more than one session");
                    }
                }
            }
            return List.copyOf(combined.values());
        };
    }

}
