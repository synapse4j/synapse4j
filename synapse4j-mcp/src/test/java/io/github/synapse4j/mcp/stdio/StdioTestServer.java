package io.github.synapse4j.mcp.stdio;

import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.synapse4j.jackson.JacksonJsonCodec;

/** A minimal MCP server over stdio that answers the methods the stdio transport test uses. */
public class StdioTestServer {

    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        JacksonJsonCodec codec = new JacksonJsonCodec();
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, UTF_8));
        BufferedWriter out = new BufferedWriter(new OutputStreamWriter(System.out, UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            if (line.isBlank()) {
                continue;
            }
            Map<String, Object> message = (Map<String, Object>) codec.decode(line, Map.class);
            if (!(message.get("method") instanceof String method)) {
                continue;
            }
            if ("notifications/initialized".equals(method) || "notifications/cancelled".equals(method)) {
                continue;
            }
            Object id = message.get("id");
            if (id == null) {
                continue;
            }
            Map<String, Object> response = new LinkedHashMap<>();
            response.put("jsonrpc", "2.0");
            response.put("id", id);
            switch (method) {
                case "initialize" -> response.put("result", Map.of(
                        "protocolVersion", "2025-06-18",
                        "capabilities", Map.of("tools", Map.of()),
                        "serverInfo", Map.of("name", "stdio-test", "version", "1")));
                case "tools/list" -> response.put("result", Map.of("tools", List.of(
                        Map.of("name", "echo", "description", "Echo text",
                                "inputSchema", Map.of("type", "object")),
                        Map.of("name", "big", "description", "Large text",
                                "inputSchema", Map.of("type", "object")),
                        Map.of("name", "slow", "description", "Never answers",
                                "inputSchema", Map.of("type", "object")))));
                case "tools/call" -> {
                    Map<String, Object> params = (Map<String, Object>) message.get("params");
                    Map<String, Object> arguments = (Map<String, Object>) params.get("arguments");
                    Object name = params.get("name");
                    if ("slow".equals(name)) {
                        continue;
                    } else if ("big".equals(name)) {
                        response.put("result", Map.of("content", List.of(Map.of(
                                "type", "text", "text", "x".repeat(300 * 1024)))));
                    } else {
                        Object text = arguments.get("text");
                        response.put("result", Map.of("content", List.of(Map.of(
                                "type", "text",
                                "text", "echo:" + (text == null ? "" : text)))));
                    }
                }
                default -> response.put("error", Map.of("code", -32601, "message", "Method not found"));
            }
            out.write(codec.encode(response));
            out.newLine();
            out.flush();
        }
    }

}
