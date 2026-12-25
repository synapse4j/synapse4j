package io.github.synapse4j.mcp;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.jspecify.annotations.Nullable;

import lombok.Data;
import lombok.NonNull;
import lombok.ToString;

/**
 * Configuration of one MCP server connection: how it is reached, how its tools are named, how long
 * a request may wait, and how large one incoming message may be.
 *
 * <p>
 * The connection kind is not a field here: it is the choice of {@link McpClient#http} or
 * {@link McpClient#stdio}, so a config that carries a URL is never sent over stdio by accident and
 * the other way round. HTTP reads {@code url} and {@code headers}; stdio reads {@code command},
 * {@code args} and {@code environment}.
 */
@Data
public class McpConfig {

    /**
     * The server alias used by the default tool-naming rule ({@code name + "__" + remoteName}) and
     * in error messages. It identifies the server, not the MCP client implementation; two servers
     * combined into one tool provider should be given distinct names, or the collision is reported
     * when their tools are combined.
     */
    @NonNull
    private String name = "mcp";

    /** The endpoint URL for a Streamable HTTP connection; unused by stdio. */
    private @Nullable String url;

    /** The executable that speaks MCP over stdio; unused by HTTP. */
    private @Nullable String command;

    /**
     * The arguments passed to the stdio executable, in order; unused by HTTP. Kept out of
     * toString() because command-line arguments can carry credentials.
     */
    @ToString.Exclude
    @NonNull
    private List<String> args = new ArrayList<>();

    /**
     * Environment entries added to the inherited environment of the stdio process; unused by HTTP.
     * Kept out of toString(): these entries commonly carry tokens or other credentials.
     */
    @ToString.Exclude
    @NonNull
    private Map<String, String> environment = new LinkedHashMap<>();

    /**
     * HTTP headers sent with every request, such as a bearer token. Kept out of toString():
     * a credential belongs in the header it authenticates, not in a log line or an error message.
     */
    @ToString.Exclude
    @NonNull
    private Map<String, String> headers = new LinkedHashMap<>();

    /**
     * How long one MCP request may wait for its response, covering the exchange from send through
     * the answer's end, before the session cancels it and fails the call. Must be positive.
     */
    @NonNull
    private Duration requestTimeout = Duration.ofSeconds(60);

    /**
     * The most bytes one incoming MCP message may occupy: an SSE event frame, a JSON response body,
     * or one stdio line. A larger message fails with a bounded McpException. Must be positive; the
     * default is 16 MiB, large enough for typical base64 media payloads in tool results.
     */
    private int maxMessageBytes = 16 * 1024 * 1024;

    /**
     * How a remote tool's name becomes the name registered on the chat client, when the default
     * {@code name + "__" + remoteName} is not wanted. Takes the MCP server's tool name and answers
     * the name the model sees; a collision across tools of one session is refused.
     */
    private @Nullable Function<String, String> toolNameMapper;

}
