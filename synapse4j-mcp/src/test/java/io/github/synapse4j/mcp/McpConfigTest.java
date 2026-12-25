package io.github.synapse4j.mcp;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class McpConfigTest {

    @Test
    void secretsExcludedFromToString() {
        McpConfig config = new McpConfig();
        config.setName("srv");
        config.setUrl("https://mcp.test/mcp");
        config.getArgs().add("--token=arg-secret");
        config.getEnvironment().put("API_TOKEN", "env-secret");
        config.getHeaders().put("Authorization", "Bearer header-secret");

        String text = config.toString();

        assertTrue(text.contains("srv"));
        assertFalse(text.contains("arg-secret"));
        assertFalse(text.contains("env-secret"));
        assertFalse(text.contains("header-secret"));
    }

}
