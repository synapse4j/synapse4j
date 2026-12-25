package io.github.synapse4j.spring.boot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.core5.http.ClassicHttpRequest;
import org.apache.hc.core5.http.message.BasicClassicHttpRequest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.jackson.autoconfigure.JacksonAutoConfiguration;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import io.github.synapse4j.anthropic.AnthropicChatClient;
import io.github.synapse4j.anthropic.AnthropicConfig;
import io.github.synapse4j.chat.ChatClient;
import io.github.synapse4j.chat.ChatCustomizer;
import io.github.synapse4j.chat.ToolCallingChatClient;
import io.github.synapse4j.data.ChatOptions;
import io.github.synapse4j.data.ChatRequest;
import io.github.synapse4j.exception.SynapseException;
import io.github.synapse4j.http.DefaultHttpResponse;
import io.github.synapse4j.http.HttpClient;
import io.github.synapse4j.http.HttpOptions;
import io.github.synapse4j.http.HttpRequest;
import io.github.synapse4j.http.HttpResponse;
import io.github.synapse4j.http.apache.ApacheHttpClient;
import io.github.synapse4j.http.restclient.RestClientHttpClient;
import io.github.synapse4j.jackson.JacksonJsonCodec;
import io.github.synapse4j.json.JsonCodec;
import io.github.synapse4j.json.JsonSchema;
import io.github.synapse4j.json.JsonSchemaBuilder;
import io.github.synapse4j.openai.OpenAiCompletionsChatClient;
import io.github.synapse4j.openai.OpenAiConfig;
import io.github.synapse4j.openai.OpenAiResponsesChatClient;
import io.github.synapse4j.spring.boot.mcp.Synapse4jMcpAutoConfiguration;
import io.github.synapse4j.spring.boot.tool.Synapse4jToolsAutoConfiguration;
import io.github.synapse4j.tool.DefaultToolExecutor;
import io.github.synapse4j.tool.ToolExecutor;
import tools.jackson.databind.json.JsonMapper;

class Synapse4jAutoConfigurationTest {

    /** The one registration the whole starter rests on: the classpath file the container reads. */
    private static final String IMPORTS = "META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports";

    /** An answer that calls one tool, so the loop has a batch to hand to an executor. */
    private static final String TOOL_CALL_ANSWER = "{\"choices\":[{\"index\":0,\"finish_reason\":\"tool_calls\","
            + "\"message\":{\"role\":\"assistant\",\"tool_calls\":[{\"id\":\"call_1\",\"type\":\"function\","
            + "\"function\":{\"name\":\"noop\",\"arguments\":\"{}\"}}]}}]}";

    /** A plain answer, the shape most of these tests need. */
    private static final String PLAIN_ANSWER = "{\"choices\":[{\"index\":0,\"finish_reason\":\"stop\","
            + "\"message\":{\"role\":\"assistant\",\"content\":\"hi\"}}]}";

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(Synapse4jAutoConfiguration.class));

    @Test
    void wiresWholeStackNoProperties() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(ChatClient.class);
            // The tool-calling loop is on by default, so the bean is the wrapper around the
            // protocol client rather than the client itself.
            assertThat(context.getBean(ChatClient.class)).isInstanceOf(ToolCallingChatClient.class);
            assertThat(context).hasSingleBean(JsonCodec.class);
            assertThat(context.getBean(JsonCodec.class)).isInstanceOf(JacksonJsonCodec.class);
            assertThat(context).hasSingleBean(HttpClient.class);
            assertThat(context.getBean(HttpClient.class)).isInstanceOf(RestClientHttpClient.class);
            // The loop runs the application's executor when it declares one; with none declared, the
            // starter's own stands so that the policy is a bean's to set rather than hard-wired.
            assertThat(context.getBean(ToolExecutor.class)).isInstanceOf(DefaultToolExecutor.class);
            // No property named a base URL, so the starter must leave the library's own default
            // alone — the failure mode is a null guard dropped and a blank URL going out.
            assertThat(context.getBean(Synapse4jProperties.class).getOpenai().getBaseUrl())
                    .isEqualTo(new OpenAiConfig().getBaseUrl());
            // The family configs live in the properties bean, not republished as beans of their
            // own: one instance of each, nothing to drift.
            assertThat(context).doesNotHaveBean(OpenAiConfig.class);
            assertThat(context).doesNotHaveBean(AnthropicConfig.class);
        });
    }

    @Test
    void protocolClientCompletionsByDefault() {
        // The loop is off so the protocol client itself shows, which is the only way to see which
        // protocol the default picked.
        runner.withPropertyValues("synapse4j.chat.auto-tool-calling=false").run(context -> {
            assertThat(context).hasSingleBean(ChatClient.class);
            assertThat(context.getBean(ChatClient.class)).isInstanceOf(OpenAiCompletionsChatClient.class);
        });
    }

    @Test
    void responsesClientSelectedByProperty() {
        // The key and its values are the starter's public contract, like every other key bound
        // here: a rename silently reverts every application that asked for Responses back to
        // the default client, and no other test would notice. The loop is off so the protocol
        // client itself shows.
        runner.withPropertyValues("synapse4j.chat.client=responses", "synapse4j.chat.auto-tool-calling=false")
                .run(context -> {
                    assertThat(context).hasSingleBean(ChatClient.class);
                    assertThat(context.getBean(ChatClient.class)).isInstanceOf(OpenAiResponsesChatClient.class);
                });
    }

    @Test
    void unknownClientValueFailsContext() {
        // The switch has no case for an unknown value — it would be a missing-bean error far away
        // from the typo. The binding is what refuses it here, at startup, with the property named.
        runner.withPropertyValues("synapse4j.chat.client=bogus")
                .run(context -> assertThat(context).hasFailed());
    }

    @Test
    void anthropicClientSelectedByProperty() {
        // The value is part of the same contract as the key: a rename silently falls every
        // application that asked for Anthropic back to the default client.
        runner.withPropertyValues("synapse4j.chat.client=anthropic", "synapse4j.chat.auto-tool-calling=false")
                .run(context -> {
                    assertThat(context).hasSingleBean(ChatClient.class);
                    assertThat(context.getBean(ChatClient.class)).isInstanceOf(AnthropicChatClient.class);
                });
    }

    @Test
    void apacheTransportSelectedByProperty() {
        // The transport key and its values are the starter's public contract for the same
        // reason the chat.client ones are: a rename reverts every application to the Spring
        // transport without a word.
        runner.withPropertyValues("synapse4j.http-client=apache").run(context -> {
            assertThat(context).hasSingleBean(HttpClient.class);
            assertThat(context.getBean(HttpClient.class)).isInstanceOf(ApacheHttpClient.class);
        });
    }

    @Test
    void contextStartsWithoutApacheLibrary() {
        // Spring introspects a configuration class's bean-method signatures before it evaluates any
        // condition, so a bean method returning or taking an Apache type in the top-level
        // configuration would fail every application that does not carry httpclient5 — during
        // bean-factory post-processing, with an error naming neither the library nor the property.
        // The Apache beans live in a nested configuration guarded by @ConditionalOnClass, and a
        // context with the library off the classpath is what says the guard holds.
        new ApplicationContextRunner()
                .withClassLoader(new FilteredClassLoader(CloseableHttpClient.class))
                .withConfiguration(AutoConfigurations.of(Synapse4jAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(HttpClient.class);
                    assertThat(context.getBean(HttpClient.class)).isInstanceOf(RestClientHttpClient.class);
                });
    }

    @Test
    void apacheWithoutLibraryFailsNaming() {
        // The starter keeps httpclient5 off the application's classpath, so choosing this transport
        // without declaring the library is a plain misconfiguration. It has to fail with the
        // library named: the selection alone leaves no transport bean, and a bare missing-bean
        // error points at HttpClient, not at what to add.
        new ApplicationContextRunner()
                .withClassLoader(new FilteredClassLoader(CloseableHttpClient.class))
                .withConfiguration(AutoConfigurations.of(Synapse4jAutoConfiguration.class))
                .withPropertyValues("synapse4j.http-client=apache")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).rootCause().hasMessageContaining("httpclient5");
                });
    }

    @Test
    void apacheStartsWithOwnClient() {
        // The selector names a transport the starter would build. An application that declares its
        // own HttpClient has already wired one by hand, so the selector is inert for it and naming a
        // library it deliberately does not use would be wrong: the context has to start.
        new ApplicationContextRunner()
                .withClassLoader(new FilteredClassLoader(CloseableHttpClient.class))
                .withConfiguration(AutoConfigurations.of(Synapse4jAutoConfiguration.class))
                .withPropertyValues("synapse4j.http-client=apache")
                .withBean(HttpClient.class, RestClientHttpClient::new)
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(HttpClient.class);
                });
    }

    @Test
    void relaxedTransportSpellingStillSelects() {
        // The binder accepts the spellings Spring binds everywhere else, and the bean that has to
        // exist follows the same value the client reads. A raw string comparison accepted
        // "restclient" but silently left no transport at all for "rest-client" — a value the IDE
        // and Boot's own docs invite.
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(Synapse4jAutoConfiguration.class))
                .withPropertyValues("synapse4j.http-client=rest-client")
                .run(context -> {
                    assertThat(context).hasSingleBean(HttpClient.class);
                    assertThat(context.getBean(HttpClient.class)).isInstanceOf(RestClientHttpClient.class);
                });

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(Synapse4jAutoConfiguration.class))
                .withPropertyValues("synapse4j.http-client=APACHE")
                .run(context -> {
                    assertThat(context).hasSingleBean(HttpClient.class);
                    assertThat(context.getBean(HttpClient.class)).isInstanceOf(ApacheHttpClient.class);
                });
    }

    @Test
    void apachePoolClosedWithContext() {
        AtomicReference<CloseableHttpClient> transport = new AtomicReference<>();
        runner.withPropertyValues("synapse4j.http-client=apache")
                .run(context -> transport.set(context.getBean(CloseableHttpClient.class)));

        // The pool outlives any one request, and the library's transport never closes the delegate
        // it was handed — so the context's close is the only close it gets. A pool still open here
        // would leave its reactor threads outliving the application that spawned them.
        ClassicHttpRequest request = new BasicClassicHttpRequest("GET", URI.create("http://localhost/"));
        assertThatThrownBy(() -> transport.get().execute(request, response -> response))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("shut down");
    }

    @Test
    void openAiConfigBindsProperties() {
        runner.withPropertyValues(
                "synapse4j.openai.api-key=sk-test",
                "synapse4j.openai.base-url=https://example.test/v1",
                "synapse4j.openai.organization=org-1",
                "synapse4j.openai.project=proj-1")
                .run(context -> {
                    // The property names are the starter's public contract: a renamed key here
                    // breaks every application's configuration while every test but this one
                    // stays green.
                    OpenAiConfig config = context.getBean(Synapse4jProperties.class).getOpenai();
                    assertThat(config.getApiKey()).isEqualTo("sk-test");
                    assertThat(config.getBaseUrl()).isEqualTo("https://example.test/v1");
                    assertThat(config.getOrganization()).isEqualTo("org-1");
                    assertThat(config.getProject()).isEqualTo("proj-1");
                });
    }

    @Test
    void anthropicConfigBindsProperties() {
        runner.withPropertyValues(
                "synapse4j.anthropic.api-key=sk-ant-test",
                "synapse4j.anthropic.base-url=https://example.test/v1",
                "synapse4j.anthropic.anthropic-version=2023-06-01-custom")
                .run(context -> {
                    // Same contract as the OpenAI binding test above: the property names are
                    // what applications configure against.
                    AnthropicConfig config = context.getBean(Synapse4jProperties.class).getAnthropic();
                    assertThat(config.getApiKey()).isEqualTo("sk-ant-test");
                    assertThat(config.getBaseUrl()).isEqualTo("https://example.test/v1");
                    assertThat(config.getAnthropicVersion()).isEqualTo("2023-06-01-custom");
                });
    }

    @Test
    void bindsHttpOptionsProperties() {
        runner.withPropertyValues(
                "synapse4j.http-options.max-frame-bytes=8192",
                "synapse4j.http-options.body-write-mode=buffered")
                .run(context -> {
                    HttpOptions http = context.getBean(Synapse4jProperties.class).getHttpOptions();
                    assertThat(http.getMaxFrameBytes()).isEqualTo(8192);
                    assertThat(http.getBodyWriteMode()).isEqualTo("buffered");
                });
    }

    @Test
    void chatCustomizersRunEveryCall() {
        List<String> ran = new ArrayList<>();
        runner.withPropertyValues(
                "synapse4j.openai.api-key=sk-test",
                "synapse4j.chat.options.model=gpt-4o")
                .withBean(HttpClient.class, StubHttpClient::new)
                .withBean(ChatCustomizer.class, () -> new ChatCustomizer() {
                    @Override
                    public void customizeRequest(ChatClient client, ChatRequest request) {
                        ran.add("ran");
                    }
                })
                .run(context -> {
                    context.getBean(ChatClient.class).chat(new ChatRequest().addUserMessage("hi"));
                    assertThat(ran).containsExactly("ran");
                });
    }

    @Test
    void standingSystemMessageReachesWire() {
        StubHttpClient transport = new StubHttpClient();
        runner.withPropertyValues(
                "synapse4j.openai.api-key=sk-test",
                "synapse4j.chat.options.model=gpt-4o",
                "synapse4j.chat.system-message=You are terse.")
                .withBean(HttpClient.class, () -> transport)
                .run(context -> {
                    // The key is the starter's public contract: a renamed one silently stops framing
                    // every call, and no other test would notice.
                    context.getBean(ChatClient.class).chat(new ChatRequest().addUserMessage("hi"));
                    assertThat(transport.capturedBody).contains("You are terse.");
                });
    }

    @Test
    void customizerWinsOverBoundOptions() {
        StubHttpClient transport = new StubHttpClient();
        runner.withPropertyValues(
                "synapse4j.openai.api-key=sk-test",
                "synapse4j.chat.options.model=from-properties")
                .withBean(HttpClient.class, () -> transport)
                .withBean(ChatClientCustomizer.class, () -> client -> {
                    ChatOptions options = new ChatOptions();
                    options.setModel("from-customizer");
                    client.setDefaultOptions(options);
                })
                .run(context -> {
                    context.getBean(ChatClient.class).chat(new ChatRequest().addUserMessage("hi"));
                    assertThat(transport.capturedBody).contains("\"model\":\"from-customizer\"");
                });
    }

    @Test
    void bindsChatOptionsProperties() {
        runner.withPropertyValues(
                "synapse4j.chat.options.model=gpt-4o",
                "synapse4j.chat.options.temperature=0.3",
                "synapse4j.chat.options.reasoning-effort=high",
                "synapse4j.chat.options.response-format.type=json_schema",
                "synapse4j.chat.options.response-format.schema={\"type\":\"object\"}",
                "synapse4j.chat.options.headers.openai-beta=responses=v1",
                "synapse4j.chat.options.extras.service_tier=flex")
                .run(context -> {
                    // The keys are the starter's public contract, like every other key bound here:
                    // a renamed one silently drops the default an application configured.
                    ChatOptions options = context.getBean(Synapse4jProperties.class)
                            .getChat().getOptions().toChatOptions(new JacksonJsonCodec());
                    assertThat(options.getModel()).isEqualTo("gpt-4o");
                    assertThat(options.getTemperature()).isEqualTo(0.3);
                    assertThat(options.getReasoningEffort()).isEqualTo("high");
                    assertThat(options.getResponseFormat().getType()).isEqualTo("json_schema");
                    assertThat(options.getResponseFormat().getSchema().getType()).containsExactly("object");
                    assertThat(options.getHeaders()).containsEntry("openai-beta", "responses=v1");
                    assertThat(options.getExtras().get("service_tier")).isEqualTo("flex");
                });
    }

    @Test
    void boundChatOptionsReachWire() {
        StubHttpClient transport = new StubHttpClient();
        runner.withPropertyValues(
                "synapse4j.openai.api-key=sk-test",
                "synapse4j.chat.options.model=gpt-4o",
                "synapse4j.chat.options.temperature=0.3")
                .withBean(HttpClient.class, () -> transport)
                .run(context -> {
                    // The default supplies the model the request never states — without it the call
                    // fails its own validation before reaching the transport at all.
                    context.getBean(ChatClient.class).chat(new ChatRequest().addUserMessage("hi"));
                    assertThat(transport.capturedBody).contains("\"model\":\"gpt-4o\"");
                    assertThat(transport.capturedBody).contains("\"temperature\":0.3");
                });
    }

    @Test
    void jacksonConfigurationReachesCodec() {
        // Goes through Boot's own Jackson auto-configuration rather than a mapper registered by
        // hand, because the dependency on spring-boot-jackson is what makes the mapper exist in a
        // real application — drop it and this test stops compiling, which is the point.
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(Synapse4jAutoConfiguration.class,
                        JacksonAutoConfiguration.class))
                .withPropertyValues("spring.jackson.property-naming-strategy=SNAKE_CASE")
                .run(context -> {
                    // The schema describes the application's type the way the application's own
                    // mapper names it; a codec built on a mapper of our own would say userName.
                    JsonSchema schema = context.getBean(JsonCodec.class)
                            .generateEncodeSchema(Payload.class);
                    assertThat(schema.getProperties()).containsOnlyKeys("user_name");
                });
    }

    /** A type the model is asked to fill in, named the way the application names it. */
    record Payload(String userName) {
    }

    @Test
    void applicationMapperBindsSchema() {
        // The module is a bean, so Boot puts it on the auto-configured JsonMapper — the mapper the
        // codec is built over and the one an application injects. Without it the mapper writes a
        // schema as the fields of its class, and cannot read one back at all.
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(Synapse4jAutoConfiguration.class,
                        JacksonAutoConfiguration.class))
                .run(context -> {
                    JsonMapper mapper = context.getBean(JsonMapper.class);
                    JsonSchema schema = new JsonSchemaBuilder().setType("object").build();

                    assertThat(mapper.readValue(mapper.writeValueAsString(schema), JsonSchema.class))
                            .isEqualTo(schema);
                });
    }

    @Test
    void bindsJacksonSchemaSettings() {
        // synapse4j.jackson.* is the JSON implementation's own group, and the setting here shows in
        // a schema: with it on, a byte[] is the base64 string the mapper really writes; turned off,
        // victools' own array description comes back. A key that never bound would leave the base64
        // description in place, and no other test sets a key in this group.
        runner.withPropertyValues("synapse4j.jackson.base64-bytes=false").run(context -> {
            JsonSchema schema = context.getBean(JsonCodec.class).generateEncodeSchema(Blob.class);
            assertThat(schema.getProperties().get("data").getType()).containsExactly("array");
        });
    }

    /** A type whose byte[] the Jackson schema settings describe. */
    record Blob(byte[] data) {
    }

    @Test
    void applicationExecutorRunsBatch() {
        List<String> runs = new ArrayList<>();
        runner.withPropertyValues(
                "synapse4j.openai.api-key=sk-test",
                "synapse4j.chat.options.model=gpt-4o")
                .withBean(HttpClient.class, () -> new StubHttpClient(TOOL_CALL_ANSWER, PLAIN_ANSWER))
                .withBean(ToolExecutor.class, () -> (calls, available, context) -> {
                    runs.add("ran");
                    return null;
                })
                .run(context -> {
                    context.getBean(ChatClient.class).chat(new ChatRequest().addUserMessage("hi"));
                    assertThat(runs).containsExactly("ran");
                });
    }

    @Test
    void applicationBeansWinOverDefaults() {
        JsonCodec codec = new JacksonJsonCodec();
        HttpClient http = new RestClientHttpClient();
        ChatClient client = new OpenAiCompletionsChatClient(http, codec, new OpenAiConfig());
        runner.withBean(JsonCodec.class, () -> codec)
                .withBean(HttpClient.class, () -> http)
                .withBean(ChatClient.class, () -> client)
                .run(context -> {
                    assertThat(context).hasSingleBean(JsonCodec.class);
                    assertThat(context.getBean(JsonCodec.class)).isSameAs(codec);
                    assertThat(context).hasSingleBean(HttpClient.class);
                    assertThat(context.getBean(HttpClient.class)).isSameAs(http);
                    assertThat(context).hasSingleBean(ChatClient.class);
                    assertThat(context.getBean(ChatClient.class)).isSameAs(client);
                });
    }

    @Test
    void disabledSwitchesStarterOff() {
        runner.withPropertyValues("synapse4j.enabled=false").run(context -> {
            assertThat(context).doesNotHaveBean(ChatClient.class);
            assertThat(context).doesNotHaveBean(JsonCodec.class);
            assertThat(context).doesNotHaveBean(HttpClient.class);
        });
    }

    @Test
    void listedInAutoConfigurationImports() throws IOException {
        // Every other test here registers the classes directly and would stay green if the imports
        // file went missing, misnamed or short a line — the file alone is what makes a real
        // application see them, so every auto-configuration this starter carries has to be in it.
        List<String> listed = new ArrayList<>();
        for (URL url : Collections.list(
                getClass().getClassLoader().getResources(IMPORTS))) {
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(url.openStream(), StandardCharsets.UTF_8))) {
                reader.lines().filter(line -> !line.isBlank()).forEach(listed::add);
            }
        }
        assertThat(listed).as("listed in " + IMPORTS)
                .contains(Synapse4jAutoConfiguration.class.getName(),
                        Synapse4jToolsAutoConfiguration.class.getName(),
                        Synapse4jMcpAutoConfiguration.class.getName());
    }

    /** Captures the outgoing request body and replays a canned completion. */
    static class StubHttpClient implements HttpClient {

        String capturedBody;

        /** What each answer carries, taken in turn, the last one repeating. */
        private final List<String> answers;

        private int sent;

        StubHttpClient() {
            this(PLAIN_ANSWER);
        }

        StubHttpClient(String... answers) {
            this.answers = List.of(answers);
        }

        @Override
        public HttpResponse send(HttpRequest request) {
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            try {
                request.getBody().writeTo(body);
            } catch (IOException e) {
                throw new SynapseException("the request body could not be written", e);
            }
            capturedBody = body.toString(StandardCharsets.UTF_8);
            String answer = answers.get(sent < answers.size() ? sent : answers.size() - 1);
            sent++;
            DefaultHttpResponse canned = new DefaultHttpResponse();
            canned.setStatusCode(200);
            canned.setBody(new ByteArrayInputStream(answer.getBytes(StandardCharsets.UTF_8)));
            canned.setOptions(HttpOptions.effective(request.getOptions(), HttpOptions.defaults()));
            return canned;
        }
    }

}
