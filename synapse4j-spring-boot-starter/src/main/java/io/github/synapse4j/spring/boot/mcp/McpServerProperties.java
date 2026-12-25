package io.github.synapse4j.spring.boot.mcp;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.springframework.util.unit.DataSize;

import lombok.Data;
import lombok.NonNull;
import lombok.ToString;

/**
 * Settings of one MCP server connection under {@code synapse4j.mcp.servers.<alias>.*}.
 *
 * <p>
 * The server alias is the map key and becomes the server's name and the default prefix of its tool
 * names. A server sets either a Streamable HTTP endpoint or a stdio command, not both.
 */
@Data
public class McpServerProperties {

    /** The Streamable HTTP endpoint URL; set either this or command, not both. */
    private @Nullable String url;

    /** The executable that speaks MCP over stdio; set either this or url, not both. */
    private @Nullable String command;

    /**
     * Arguments passed to the stdio executable, in order. Kept out of toString() because arguments
     * may carry credentials.
     */
    @ToString.Exclude
    @NonNull
    private List<String> args = new ArrayList<>();

    /**
     * Environment entries added to the inherited environment of the stdio process. On Linux keys
     * are case-sensitive; Spring may normalize map keys from some configuration sources unless
     * bracket notation such as [API_TOKEN] is used. Kept out of toString() because entries commonly
     * carry credentials.
     */
    @ToString.Exclude
    @NonNull
    private Map<String, String> environment = new LinkedHashMap<>();

    /**
     * HTTP headers sent with every request, such as a bearer token. Kept out of toString() because
     * headers commonly carry credentials.
     */
    @ToString.Exclude
    @NonNull
    private Map<String, String> headers = new LinkedHashMap<>();

    /**
     * How long one MCP request may wait for its answer; unset leaves the default on McpConfig in
     * place.
     */
    private @Nullable Duration requestTimeout;

    /**
     * The most bytes one incoming MCP message may occupy; unset leaves the default on McpConfig in
     * place.
     */
    private @Nullable DataSize maxMessageBytes;

}
