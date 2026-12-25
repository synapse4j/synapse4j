package io.github.synapse4j.spring.boot.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.unit.DataSize;

class McpPropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(PropertiesConfiguration.class);

    @Test
    void serverSettingsBindEnvironment() {
        runner.withPropertyValues(
                "synapse4j.mcp.servers.local.command=npx",
                "synapse4j.mcp.servers.local.args[0]=-y",
                "synapse4j.mcp.servers.local.args[1]=server",
                "synapse4j.mcp.servers.local.environment.[API_TOKEN]=env-secret",
                "synapse4j.mcp.servers.local.headers.[Authorization]=header-secret",
                "synapse4j.mcp.servers.local.request-timeout=5s",
                "synapse4j.mcp.servers.local.max-message-bytes=2MB")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    McpServerProperties server = context.getBean(McpProperties.class).getServers().get("local");
                    assertThat(server.getCommand()).isEqualTo("npx");
                    assertThat(server.getArgs()).containsExactly("-y", "server");
                    assertThat(server.getEnvironment()).containsEntry("API_TOKEN", "env-secret");
                    assertThat(server.getHeaders()).containsEntry("Authorization", "header-secret");
                    assertThat(server.getRequestTimeout()).isEqualTo(Duration.ofSeconds(5));
                    assertThat(server.getMaxMessageBytes()).isEqualTo(DataSize.ofMegabytes(2));
                    assertThat(server.toString())
                            .doesNotContain("env-secret")
                            .doesNotContain("header-secret")
                            .doesNotContain("-y");
                });
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(McpProperties.class)
    static class PropertiesConfiguration {
    }

}
