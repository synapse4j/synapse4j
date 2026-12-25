# synapse4j

[English](../en/index.md) | **中文**

一个用来调用 LLM 提供商的轻量级 Java 库。

调用只写一次——消息、模型、工具都在里面——无论你把它指向哪家提供商都能用。JSON 库、HTTP 客户端和提供商都由你
挑，库只提供两者之间那层调用模型，其余一概不管。

```java
JsonCodec codec = new JacksonJsonCodec();
HttpClient http = new JdkHttpClient();

OpenAiConfig config = new OpenAiConfig();
config.setApiKey(System.getenv("OPENAI_API_KEY"));

ChatClient client = new OpenAiCompletionsChatClient(http, codec, config);

ChatOptions defaults = new ChatOptions();
defaults.setModel("gpt-4o-mini");
client.setDefaultOptions(defaults);

ChatResponse response = client.chat(new ChatRequest()
        .addUserMessage("天空为什么是蓝色的？"));

System.out.println(response.getText());
```

## 它和别的库有什么不同

多数 Java LLM 库会捆绑一整套东西：JSON 库、HTTP 客户端、保存对话历史的方式，有时还有一整个框架。
synapse4j 什么都不捆绑。

- **所有提供商共用一套请求与响应模型。** OpenAI、Anthropic 等等都通过同样的类型访问。换提供商，换的
  只是你构建的那个客户端，周围的代码不动。
- **JSON 库由你选。** 库自己从不序列化任何东西，而是交由你传入的编解码器处理。Jackson 只是一种实现，不是
  硬性要求。
- **HTTP 客户端由你选。** JDK 的 HTTP 客户端、Spring 的 `RestClient`、Apache HttpClient 5，或者你自己写的。
- **阻塞与流式都是一等公民**，且共用同一个请求。
- **工具调用是内置的。** 声明一个工具，配上它背后的代码，让库去跑模型的各轮工具调用。
- **无状态。** 库不跨调用保存任何东西；对话历史由你保存，存在哪里由你决定。

## 阅读顺序

1. [入门](getting-started.md)——几分钟跑通一次调用，然后是流式、工具与结构化输出。
2. [调用模型](model.md)——请求、响应、消息、内容部分与选项。
3. [对话](conversations.md)——自己持有历史，以及跨轮次继续。
4. [工具](tools.md)——声明工具，运行模型的工具调用。
5. [MCP](mcp.md)——连接 MCP 服务器，把它们的工具接给聊天客户端。
6. [流式](streaming.md)——逐个事件消费答案。
7. [结构化输出](structured-output.md)——要求符合 schema 的 JSON。
8. [定制](customizing.md)——更换组件、钩子、默认值、每次调用的设置，以及生成的 schema。
9. [Spring Boot](spring-boot.md)——自动配置的 starter。
10. [编写一个提供商模块](writing-a-provider.md)——提供商模块的形状。
11. [设计与取舍](design.md)——库做什么、不做什么，以及为什么。
12. [与其他 Java 库的对比](comparison.md)——与 LangChain4j、Spring AI 和厂商 SDK 的区别。

API 本身的参考以 Javadoc 为准。

## 模块

按需选择模块；BOM 负责统一它们的版本。模块清单见 [README](../../README.zh-CN.md#模块)。

## 环境要求

- Java 21 或更新版本。
- 若要构建项目本身，需要 Maven 3.6.3 或更新版本（没有 Maven Wrapper，直接运行 `mvn`）。
- 使用 starter 需要 Spring Boot 4.1 或更新版本。

## 许可证

Apache License 2.0——见 [LICENSE](../../LICENSE)。
