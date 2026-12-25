package io.github.synapse4j.spring.boot.mcp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

import io.github.synapse4j.http.HttpClient;
import io.github.synapse4j.json.JsonCodec;
import io.github.synapse4j.mcp.McpClient;
import io.github.synapse4j.mcp.McpConfig;
import io.github.synapse4j.spring.boot.Synapse4jAutoConfiguration;

/**
 * Wires configured MCP servers into the starter: one {@link McpSessionRegistry} connected at
 * startup and one {@link McpToolRegistrar} lending the registry's current tools to every chat
 * client.
 *
 * <p>
 * Every server under {@code synapse4j.mcp.servers.<alias>} is validated before any connection is
 * opened; the transport is Streamable HTTP when the entry sets a URL and stdio when it sets a
 * command, and exactly one of the two is required. Connections are eager and fail-fast: a server
 * that cannot be reached or initialized fails context startup with its alias named, closing any
 * session opened before the failure. The HTTP transport uses the starter's {@link HttpClient} and
 * the JSON-RPC framing uses the starter's {@link JsonCodec}, so swapping either reaches MCP too.
 *
 * <p>
 * Every bean backs off when the application declares one of the same type, and the whole
 * configuration backs off when {@code synapse4j.enabled} is off.
 */
@AutoConfiguration(after = Synapse4jAutoConfiguration.class)
@ConditionalOnProperty(prefix = "synapse4j", name = "enabled", havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(McpProperties.class)
public class Synapse4jMcpAutoConfiguration {

    /**
     * The registry of configured MCP sessions. Clients are built here, validating every server's
     * configuration before any connection is attempted; {@link McpSessionRegistry#afterPropertiesSet()}
     * then connects them eagerly.
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public McpSessionRegistry mcpSessionRegistry(McpProperties properties, JsonCodec codec, HttpClient http) {
        Map<String, McpClient> clients = new LinkedHashMap<>();
        properties.getServers().forEach((alias, server) -> clients.put(alias, buildClient(alias, server, codec, http)));
        return new McpSessionRegistry(clients);
    }

    /** The startup hook that registers one dynamic MCP tool provider on every chat client. */
    @Bean
    @ConditionalOnMissingBean
    public McpToolRegistrar mcpToolRegistrar(McpSessionRegistry registry, ListableBeanFactory beanFactory) {
        return new McpToolRegistrar(registry, beanFactory);
    }

    private static McpClient buildClient(String alias, McpServerProperties server, JsonCodec codec, HttpClient http) {
        if (alias == null || alias.isBlank()) {
            throw new IllegalArgumentException("an MCP server alias must not be blank");
        }
        String url = server.getUrl();
        String command = server.getCommand();
        boolean hasUrl = url != null && !url.isBlank();
        boolean hasCommand = command != null && !command.isBlank();
        if (hasUrl == hasCommand) {
            throw new IllegalArgumentException(
                    "MCP server \"" + alias + "\" must set exactly one of url or command");
        }
        McpConfig config = new McpConfig();
        config.setName(alias);
        if (hasUrl) {
            config.setUrl(url);
        } else {
            config.setCommand(command);
        }
        config.setArgs(List.copyOf(server.getArgs()));
        config.setEnvironment(new LinkedHashMap<>(server.getEnvironment()));
        config.setHeaders(new LinkedHashMap<>(server.getHeaders()));
        if (server.getRequestTimeout() != null) {
            config.setRequestTimeout(server.getRequestTimeout());
        }
        if (server.getMaxMessageBytes() != null) {
            long bytes;
            try {
                bytes = server.getMaxMessageBytes().toBytes();
            } catch (ArithmeticException overflow) {
                throw new IllegalArgumentException(
                        "MCP server \"" + alias + "\" max-message-bytes is out of range", overflow);
            }
            if (bytes <= 0 || bytes > Integer.MAX_VALUE) {
                throw new IllegalArgumentException("MCP server \"" + alias
                        + "\" max-message-bytes must be between 1 and " + Integer.MAX_VALUE + " bytes");
            }
            config.setMaxMessageBytes((int) bytes);
        }
        try {
            return hasUrl ? McpClient.http(http, codec, config) : McpClient.stdio(codec, config);
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException(
                    "MCP server \"" + alias + "\": " + invalid.getMessage(), invalid);
        }
    }

}
