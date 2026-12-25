package io.github.synapse4j.spring.boot.mcp;

import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

import lombok.Data;

/**
 * The {@code synapse4j.mcp.*} settings: the MCP servers the starter connects at startup.
 *
 * <p>
 * The servers map is keyed by each server's alias, which becomes its {@code McpConfig.name} and
 * the prefix of its default tool names. Leave the map empty to wire no MCP server; no empty tool
 * provider is registered in that case.
 */
@Data
@ConfigurationProperties(prefix = "synapse4j.mcp")
public class McpProperties {

    /** The MCP servers to connect at startup, keyed by server alias. */
    private final Map<String, McpServerProperties> servers = new LinkedHashMap<>();

}
