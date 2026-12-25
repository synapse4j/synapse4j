package io.github.synapse4j.spring.boot.mcp;

import java.util.Map;

import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;

import io.github.synapse4j.chat.ChatClient;
import io.github.synapse4j.mcp.McpSession;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.apachecommons.CommonsLog;

/**
 * Registers one dynamic MCP tool provider on every chat client at the end of startup, after all
 * singletons exist.
 *
 * <p>
 * It reads the {@link McpSessionRegistry} through a provider rather than capturing sessions, so a
 * later reconnect is seen on the next request preparation. Startup checks the current sessions for
 * duplicate tool names once; every preparation checks them again against each other and against
 * the client's default tools. With no configured MCP server no provider is registered at all.
 */
@CommonsLog
@RequiredArgsConstructor
public class McpToolRegistrar implements SmartInitializingSingleton {

    /** The registry whose current sessions are lent; never {@code null}. */
    @NonNull
    private final McpSessionRegistry registry;

    /** Where the chat clients are found; never {@code null}. */
    @NonNull
    private final ListableBeanFactory beanFactory;

    @Override
    public void afterSingletonsInstantiated() {
        Map<String, McpSession> sessions = registry.sessions();
        if (sessions.isEmpty()) {
            return;
        }
        RegistryToolProvider provider = new RegistryToolProvider(registry);
        provider.requireDistinctNames();
        Map<String, ChatClient> clients = beanFactory.getBeansOfType(ChatClient.class);
        clients.forEach((name, client) -> {
            client.addToolProvider(provider);
            log.info("Registered MCP tools from " + sessions.size() + " server(s) on chat client '" + name + "'");
        });
    }

}
