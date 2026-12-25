# MCP

[English](../en/mcp.md) | **中文**

`synapse4j-mcp` 模块用来连接 Model Context Protocol 服务器，把服务器上的工具接给聊天客户端使用。
它沿用你已经为其余部分选好的 `JsonCodec` 和 `HttpClient`，同时支持 Streamable HTTP 和 stdio 两种
传输。

## 建立连接

先为某个服务器构建客户端，再连接取得会话：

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

如果服务器是本地启动的进程，改用 stdio：

```java
McpConfig config = new McpConfig();
config.setName("files");
config.setCommand("npx");
config.setArgs(List.of("-y", "@modelcontextprotocol/server-filesystem", "/workspace"));
config.getEnvironment().put("API_TOKEN", token);

McpClient mcpClient = McpClient.stdio(codec, config);
```

会话是一种连接资源，不是对话状态：应用启动时建立一次，多个对话共享使用，退出时关闭即可。它线程安全，
可以同时执行多个工具调用。

## 工具与命名

远程工具默认以 `<name>__<remoteName>` 的名字出现，例如 `files__read_file`；可以在配置上用
`toolNameMapper` 自定义命名规则。同一个会话里出现两个同名的呈现工具会被直接拒绝。

服务器如果没有声明 `tools` 能力，连接仍会成功，只是工具集为空，也不会发送 `tools/list`。只有当
`tools` 能力声明了 `listChanged` 时，收到 `tools/list_changed` 通知才会刷新工具快照。

要把多个服务器接到同一个聊天客户端上，请使用 `McpSessions.toolProvider(session1, session2)`，不要
分别注册各会话自己的 provider。组合后的 provider 会拒绝两个会话提供的同名工具，避免一个服务器静默
顶掉另一个服务器的工具。

## 无损的 MCP 视图

`session.tools()` 和 `session.toolProvider()` 给出面向模型的视图：核心 `Tool` 对象，其
`ToolDefinition` 只包含共享模型里的字段。服务器原始的声明和结果则完整保留在旁边：

- `session.declarations()` 返回 `McpToolDeclaration`，包含 title、input/output schema、`annotations`
  （`readOnlyHint`、`destructiveHint`、`idempotentHint`、`openWorldHint`）、声明的 `_meta`，以及服务器
  发来的完整原始 JSON 对象。做执行策略时（比如拒绝带 `destructiveHint` 的工具）读这里。
- `session.callTool(remoteName, argumentsJson)` 返回 `McpToolResult`，包含共享 `ContentPart` 投影、
  原始 content block、`isError`、`structuredContent`、结果级 `_meta` 和完整的原始结果。每个
  `McpContentBlock` 都保留自己的原始对象以及块级 `annotations` 和 `_meta`。

这些 MCP 字段留在 MCP 模块内，不会复制到 `ToolDefinition` 或内容部分的 extras 里——那会让它们被写进
其他提供商的请求。通过 `Tool.execute` 调用且服务器返回 `isError: true` 时，抛出的
`McpToolException` 同时携带完整 `McpToolResult` 和投影后的内容部分。

## 超时、消息大小与取消

`requestTimeout` 约束一次请求从发出到 HTTP body 或 SSE 流结束的全过程，也约束 stdio 一行消息从入队
到收到答复的全过程。请求超时或被中断时，传输层会取消该请求、关闭底层 HTTP 响应，并尽力发送
`notifications/cancelled`。

`maxMessageBytes` 限制单条入站 MCP 消息的大小——一个 SSE 帧、一个 JSON 响应体或一行 stdio 消息——
默认 16 MiB。超过上限的消息会以有界的 `McpException` 失败，不会无限缓冲。

## 会话过期

服务器对携带 session id 的请求返回 HTTP 404 时，会话即失效：后续调用都抛出
`McpSessionExpiredException`，且工具调用不会被自动重放。关闭旧会话后，在同一个由 `McpClient.http`
或 `McpClient.stdio` 构建的 `McpClient` 上再次调用 `connect()` 取得新会话，再注册新会话的工具即可。
尚未分配 session id 时收到的 404 仍按普通 HTTP 错误处理。

## 协议范围

本模块使用 MCP 协议版本 `2025-06-18`，只消费服务器的 `tools` 能力。对 sampling、elicitation、roots
等服务端请求，一律按不支持的方法回复。关闭会话时，Streamable HTTP 会尽量发送 `DELETE` 结束会话，
stdio 则会终止服务器进程。
