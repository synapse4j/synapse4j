# MCP

**English** | [中文](../zh-CN/mcp.md)

The `synapse4j-mcp` module connects to Model Context Protocol servers and lends their tools to a
chat client. It uses the same `JsonCodec` and `HttpClient` you already chose for the rest of the
stack, and speaks both Streamable HTTP and stdio.

## Connecting

Build a client for one server, then connect it to get a session:

```java
McpConfig config = new McpConfig();
config.setName("files");
config.setUrl("https://mcp.example.com/mcp");

McpClient mcpClient = McpClient.http(http, codec, config);

try (McpSession session = mcpClient.connect()) {
    ChatClient chat = new ToolCallingChatClient(
            new OpenAiCompletionsChatClient(http, codec, openAiConfig));
    chat.addToolProvider(session.toolProvider());

    chat.chat(request);
}
```

For a server started as a local process, use stdio instead:

```java
McpConfig config = new McpConfig();
config.setName("files");
config.setCommand("npx");
config.setArgs(List.of("-y", "@modelcontextprotocol/server-filesystem", "/workspace"));
config.getEnvironment().put("API_TOKEN", token);

McpClient mcpClient = McpClient.stdio(codec, config);
```

A session is a connection resource, not a conversation: create it once, share it across
conversations, and close it when your application shuts down. It is thread-safe and may serve
parallel tool calls.

## Tools and names

By default a remote tool appears as `<name>__<remoteName>`, for example `files__read_file`. Set
`toolNameMapper` on the config to choose your own names. Two tools presented under the same name
within one session are refused.

A server that does not declare the `tools` capability connects with an empty tool set; it is not
asked for `tools/list`. A `tools/list_changed` notification refreshes the snapshot only when the
server declared `listChanged` for its tools capability.

To combine several servers on one chat client, use `McpSessions.toolProvider(session1, session2)`
rather than registering each session's provider separately. The combined provider refuses a name
offered by two sessions, so a server cannot silently replace another server's tool.

## The complete MCP view

`session.tools()` and `session.toolProvider()` give the model-facing view: core `Tool` objects
carrying a `ToolDefinition` with the shared model's fields. The server's own declaration and result
are kept beside that projection, without loss:

- `session.declarations()` returns `McpToolDeclaration` values carrying the title, input and output
  schemas, `annotations` (`readOnlyHint`, `destructiveHint`, `idempotentHint`, `openWorldHint`), the
  declaration's `_meta`, and the raw JSON object with every member the server sent. Use these for
  policy, such as refusing a tool whose `destructiveHint` is set.
- `session.callTool(remoteName, argumentsJson)` returns an `McpToolResult` carrying the shared
  `ContentPart` projection, the raw content blocks, `isError`, `structuredContent`, the result
  `_meta`, and the complete raw result. Each `McpContentBlock` keeps its own raw object and its
  block-level `annotations` and `_meta`.

These MCP fields stay in the MCP module: they are not copied into `ToolDefinition` or content-part
extras, where they would be written into another provider's request. When a tool called through
`Tool.execute` returns `isError: true`, the thrown `McpToolException` carries the full
`McpToolResult` as well as the projected parts.

## Timeouts, message size and cancellation

`requestTimeout` bounds a request from send through the end of its HTTP body or SSE stream, and
from the moment a stdio line is queued through its answer. A request that times out or is
interrupted is cancelled in the transport, the underlying HTTP response is closed, and a
`notifications/cancelled` notification is sent on a best-effort basis.

`maxMessageBytes` limits one incoming MCP message — an SSE frame, a JSON response body, or one
stdio line — with a 16 MiB default. A larger message fails with a bounded `McpException` instead
of being buffered without limit.

## Expired sessions

When the server answers HTTP 404 to a request carrying its session id, the session is spent: its
calls fail with `McpSessionExpiredException`, and tool calls are never replayed automatically.
Close the old session, open a fresh one by calling `connect()` on the same `McpClient` built by
`McpClient.http` or `McpClient.stdio`, and register the new session's tools. A 404 before a session
id is assigned is an ordinary HTTP failure.

## Protocol scope

The module uses MCP protocol version `2025-06-18` and consumes only the server's `tools`
capability. Server requests for sampling, elicitation or roots are answered as unsupported methods.
Closing a session terminates a Streamable HTTP session with a best-effort `DELETE` and ends a
stdio server process.
