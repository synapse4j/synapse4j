package io.github.synapse4j.spring.boot.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import io.github.synapse4j.chat.ChatClient;
import io.github.synapse4j.data.ChatRequest;
import io.github.synapse4j.data.ContentPart;
import io.github.synapse4j.data.TextPart;
import io.github.synapse4j.http.HttpClient;
import io.github.synapse4j.jackson.JacksonJsonCodec;
import io.github.synapse4j.mcp.McpException;
import io.github.synapse4j.mcp.McpSession;
import io.github.synapse4j.mcp.McpSessionExpiredException;
import io.github.synapse4j.mcp.McpToolDeclaration;
import io.github.synapse4j.openai.OpenAiCompletionsChatClient;
import io.github.synapse4j.openai.OpenAiConfig;
import io.github.synapse4j.spring.boot.ChatClientCustomizer;
import io.github.synapse4j.spring.boot.Synapse4jAutoConfiguration;
import io.github.synapse4j.tool.ManualTool;
import io.github.synapse4j.tool.Tool;
import io.github.synapse4j.tool.ToolDefinition;
import io.github.synapse4j.tool.ToolProvider;

class Synapse4jMcpAutoConfigurationTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(Synapse4jAutoConfiguration.class,
                    Synapse4jMcpAutoConfiguration.class));

    @Test
    void emptyServersRegisterNothing() {
        StubMcpHttpClient stub = new StubMcpHttpClient();
        runner.withBean(HttpClient.class, () -> stub).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(McpSessionRegistry.class);
            assertThat(context.getBean(McpSessionRegistry.class).sessions()).isEmpty();
            assertThat(context.getBean(ChatClient.class).toolProviders()).isEmpty();
            assertThat(stub.requests()).isEmpty();
        });
    }

    @Test
    void httpServerToolsRegistered() throws Exception {
        StubMcpHttpClient stub = new StubMcpHttpClient();
        stub.setTools("https://mcp.test/files",
                List.of(StubMcpHttpClient.tool("read_file", "Read a file")));
        runner.withBean(HttpClient.class, () -> stub)
                .withPropertyValues("synapse4j.mcp.servers.files.url=https://mcp.test/files")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    McpSessionRegistry registry = context.getBean(McpSessionRegistry.class);
                    assertThat(registry.sessions()).containsOnlyKeys("files");
                    assertThat(registry.session("files")).isNotNull();
                    ChatClient client = context.getBean(ChatClient.class);
                    assertThat(client.toolProviders()).hasSize(1);
                    ToolProvider provider = client.toolProviders().get(0);
                    assertThat(provider.tools(client, new ChatRequest()))
                            .extracting(Tool::name)
                            .containsExactly("files__read_file");
                    assertThat(registry.session("files").declarations())
                            .extracting(McpToolDeclaration::getName)
                            .containsExactly("read_file");
                });
        assertThat(stub.awaitDelete()).isTrue();
        assertThat(stub.postCount("initialize")).isEqualTo(1);
    }

    @Test
    void customChatClientReceivesProvider() {
        StubMcpHttpClient stub = new StubMcpHttpClient();
        runner.withBean(HttpClient.class, () -> stub)
                .withBean(ChatClient.class,
                        () -> new OpenAiCompletionsChatClient(stub, new JacksonJsonCodec(), new OpenAiConfig()))
                .withPropertyValues("synapse4j.mcp.servers.files.url=https://mcp.test/files")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(ChatClient.class);
                    assertThat(context.getBean(ChatClient.class).toolProviders()).hasSize(1);
                });
    }

    @Test
    void invalidConfigFailsBeforeConnect() {
        StubMcpHttpClient stub = new StubMcpHttpClient();
        runner.withBean(HttpClient.class, () -> stub)
                .withPropertyValues(
                        "synapse4j.mcp.servers.good.url=https://mcp.test/good",
                        "synapse4j.mcp.servers.bad.url=https://mcp.test/bad",
                        "synapse4j.mcp.servers.bad.command=npx")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).rootCause()
                            .hasMessageContaining("bad")
                            .hasMessageContaining("exactly one");
                    assertThat(stub.requests()).isEmpty();
                });
    }

    @Test
    void startupFailureClosesOpenedSessions() throws Exception {
        StubMcpHttpClient stub = new StubMcpHttpClient();
        stub.failUrl("https://mcp.test/bad");
        runner.withBean(HttpClient.class, () -> stub)
                .withPropertyValues(
                        "synapse4j.mcp.servers.good.url=https://mcp.test/good",
                        "synapse4j.mcp.servers.bad.url=https://mcp.test/bad")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(chainContains(context.getStartupFailure(), "bad")).isTrue();
                    assertThat(chainContains(context.getStartupFailure(), "initialize failed")).isTrue();
                    assertThat(stub.postCount("initialize")).isEqualTo(2);
                });
        assertThat(stub.awaitDelete()).isTrue();
    }

    @Test
    void stdioFailureNamesAlias() {
        StubMcpHttpClient stub = new StubMcpHttpClient();
        runner.withBean(HttpClient.class, () -> stub)
                .withPropertyValues(
                        "synapse4j.mcp.servers.local.command=definitely-not-a-real-mcp-command")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(chainContains(context.getStartupFailure(), "local")).isTrue();
                    assertThat(chainContains(context.getStartupFailure(), "Starting the MCP server process")).isTrue();
                    assertThat(stub.requests()).isEmpty();
                });
    }

    @Test
    void unknownAliasFailsClearly() {
        StubMcpHttpClient stub = new StubMcpHttpClient();
        runner.withBean(HttpClient.class, () -> stub)
                .withPropertyValues("synapse4j.mcp.servers.files.url=https://mcp.test/files")
                .run(context -> {
                    McpSessionRegistry registry = context.getBean(McpSessionRegistry.class);
                    assertThatThrownBy(() -> registry.session("missing"))
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessageContaining("missing");
                    assertThatThrownBy(() -> registry.reconnect("missing"))
                            .isInstanceOf(IllegalArgumentException.class)
                            .hasMessageContaining("missing");
                });
    }

    @Test
    void defaultToolCollisionRefused() {
        StubMcpHttpClient stub = new StubMcpHttpClient();
        runner.withBean(HttpClient.class, () -> stub)
                .withUserConfiguration(DefaultToolConfiguration.class)
                .withPropertyValues("synapse4j.mcp.servers.srv.url=https://mcp.test/srv")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ChatClient client = context.getBean(ChatClient.class);
                    ToolProvider provider = client.toolProviders().get(0);
                    assertThatThrownBy(() -> provider.tools(client, new ChatRequest()))
                            .isInstanceOf(McpException.class)
                            .hasMessageContaining("srv__echo")
                            .hasMessageContaining("default tool");
                });
    }

    @Test
    void requestToolOverrideAllowed() {
        StubMcpHttpClient stub = new StubMcpHttpClient();
        runner.withBean(HttpClient.class, () -> stub)
                .withPropertyValues("synapse4j.mcp.servers.srv.url=https://mcp.test/srv")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    ChatClient client = context.getBean(ChatClient.class);
                    ToolProvider provider = client.toolProviders().get(0);
                    ChatRequest request = new ChatRequest();
                    request.getTools().add(new ManualTool(new ToolDefinition("srv__echo", null, null)));
                    assertThat(provider.tools(client, request))
                            .extracting(Tool::name)
                            .containsExactly("srv__echo");
                });
    }

    @Test
    void crossServerCollisionFailsStartup() {
        StubMcpHttpClient stub = new StubMcpHttpClient();
        stub.setTools("https://mcp.test/one", List.of(StubMcpHttpClient.tool("two__echo", "Echo")));
        stub.setTools("https://mcp.test/two", List.of(StubMcpHttpClient.tool("echo", "Echo")));
        runner.withBean(HttpClient.class, () -> stub)
                .withPropertyValues(
                        "synapse4j.mcp.servers.one.url=https://mcp.test/one",
                        "synapse4j.mcp.servers.one__two.url=https://mcp.test/two")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasMessageContaining("one__two__echo")
                            .hasMessageContaining("collision");
                });
    }

    @Test
    void reconnectReplacesSession() throws Exception {
        StubMcpHttpClient stub = new StubMcpHttpClient();
        runner.withBean(HttpClient.class, () -> stub)
                .withPropertyValues("synapse4j.mcp.servers.srv.url=https://mcp.test/srv")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    McpSessionRegistry registry = context.getBean(McpSessionRegistry.class);
                    ChatClient client = context.getBean(ChatClient.class);
                    McpSession first = registry.session("srv");
                    Tool firstTool = first.tools().get(0);
                    stub.expire("session-1");

                    assertThatThrownBy(() -> firstTool.execute("{}", null))
                            .isInstanceOf(McpSessionExpiredException.class);
                    assertThat(stub.toolCallCount()).isEqualTo(1);

                    McpSession second = registry.reconnect("srv");
                    assertThat(second).isNotSameAs(first);
                    assertThat(registry.session("srv")).isSameAs(second);
                    assertThat(stub.initializeCount()).isEqualTo(2);

                    ToolProvider provider = client.toolProviders().get(0);
                    Tool secondTool = provider.tools(client, new ChatRequest()).get(0);
                    assertThat(secondTool.name()).isEqualTo("srv__echo");
                    List<ContentPart> parts = secondTool.execute("{}", null);
                    assertThat(parts).hasSize(1);
                    assertThat(((TextPart) parts.get(0)).getText()).isEqualTo("ok");
                    assertThat(stub.toolCallCount()).isEqualTo(2);

                    assertThatThrownBy(() -> firstTool.execute("{}", null))
                            .isInstanceOf(McpSessionExpiredException.class);
                    assertThat(stub.toolCallCount()).isEqualTo(2);
                });
    }

    @Test
    void reconnectedCollisionFailsPrepare() {
        StubMcpHttpClient stub = new StubMcpHttpClient();
        stub.setTools("https://mcp.test/one", List.of(StubMcpHttpClient.tool("b__c", "Tool")));
        stub.setTools("https://mcp.test/two", List.of(StubMcpHttpClient.tool("other", "Tool")));
        runner.withBean(HttpClient.class, () -> stub)
                .withPropertyValues(
                        "synapse4j.mcp.servers.a.url=https://mcp.test/one",
                        "synapse4j.mcp.servers.a__b.url=https://mcp.test/two")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    McpSessionRegistry registry = context.getBean(McpSessionRegistry.class);
                    stub.setTools("https://mcp.test/two", List.of(StubMcpHttpClient.tool("c", "Tool")));
                    registry.reconnect("a__b");
                    ChatClient client = context.getBean(ChatClient.class);
                    ToolProvider provider = client.toolProviders().get(0);
                    assertThatThrownBy(() -> provider.tools(client, new ChatRequest()))
                            .isInstanceOf(McpException.class)
                            .hasMessageContaining("a__b__c")
                            .hasMessageContaining("collision");
                });
    }

    @Test
    void concurrentReconnectConnectsOnce() throws Exception {
        StubMcpHttpClient stub = new StubMcpHttpClient();
        AtomicReference<Exception> failure = new AtomicReference<>();
        runner.withBean(HttpClient.class, () -> stub)
                .withPropertyValues("synapse4j.mcp.servers.srv.url=https://mcp.test/srv")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    McpSessionRegistry registry = context.getBean(McpSessionRegistry.class);
                    CountDownLatch started = new CountDownLatch(1);
                    CountDownLatch release = new CountDownLatch(1);
                    stub.blockNextInitialize(started, release);
                    AtomicReference<McpSession> first = new AtomicReference<>();
                    AtomicReference<McpSession> second = new AtomicReference<>();
                    CountDownLatch done = new CountDownLatch(2);
                    Thread firstCaller = Thread.ofVirtual().start(() -> {
                        try {
                            first.set(registry.reconnect("srv"));
                        } catch (Exception thrown) {
                            failure.set(thrown);
                        } finally {
                            done.countDown();
                        }
                    });
                    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
                    Thread secondCaller = Thread.ofVirtual().start(() -> {
                        try {
                            second.set(registry.reconnect("srv"));
                        } catch (Exception thrown) {
                            failure.set(thrown);
                        } finally {
                            done.countDown();
                        }
                    });
                    Thread.sleep(100);
                    release.countDown();
                    assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
                    firstCaller.join();
                    secondCaller.join();
                    assertThat(failure.get()).isNull();
                    assertThat(first.get()).isNotNull();
                    assertThat(second.get()).isSameAs(first.get());
                    assertThat(stub.initializeCount()).isEqualTo(2);
                });
    }

    @Test
    void customBeansBackOff() {
        StubMcpHttpClient stub = new StubMcpHttpClient();
        runner.withBean(HttpClient.class, () -> stub)
                .withUserConfiguration(CustomRegistryConfiguration.class)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(McpSessionRegistry.class);
                    assertThat(context.getBean(McpSessionRegistry.class)).isInstanceOf(CustomRegistry.class);
                    assertThat(context).hasSingleBean(McpToolRegistrar.class);
                    assertThat(context.getBean(McpToolRegistrar.class)).isInstanceOf(CustomRegistrar.class);
                });
    }

    @Test
    void disabledAutoConfigurationAbsent() {
        StubMcpHttpClient stub = new StubMcpHttpClient();
        runner.withBean(HttpClient.class, () -> stub)
                .withPropertyValues("synapse4j.enabled=false",
                        "synapse4j.mcp.servers.srv.url=https://mcp.test/srv")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(McpSessionRegistry.class);
                    assertThat(context).doesNotHaveBean(McpToolRegistrar.class);
                    assertThat(stub.requests()).isEmpty();
                });
    }

    private static boolean chainContains(Throwable failure, String fragment) {
        Throwable current = failure;
        while (current != null) {
            if (current.getMessage() != null && current.getMessage().contains(fragment)) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    @Configuration(proxyBeanMethods = false)
    static class DefaultToolConfiguration {

        @Bean
        ChatClientCustomizer defaultToolCustomizer() {
            return client -> client.addDefaultTool(new ManualTool(new ToolDefinition("srv__echo", null, null)));
        }
    }

    static class CustomRegistry extends McpSessionRegistry {

        CustomRegistry() {
            super(Map.of());
        }
    }

    static class CustomRegistrar extends McpToolRegistrar {

        CustomRegistrar(McpSessionRegistry registry, ListableBeanFactory beanFactory) {
            super(registry, beanFactory);
        }

        @Override
        public void afterSingletonsInstantiated() {
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class CustomRegistryConfiguration {

        @Bean
        McpSessionRegistry customRegistry() {
            return new CustomRegistry();
        }

        @Bean
        McpToolRegistrar customRegistrar(McpSessionRegistry registry, ListableBeanFactory beanFactory) {
            return new CustomRegistrar(registry, beanFactory);
        }
    }

}
