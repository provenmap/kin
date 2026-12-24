package com.provenmap.durableagents.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.tool.Tool;
import com.provenmap.durableagents.tool.ToolException;
import com.provenmap.durableagents.tool.ToolInvocation;
import com.provenmap.durableagents.tool.ToolRegistry;
import org.apache.pekko.actor.testkit.typed.javadsl.ActorTestKit;
import org.apache.pekko.http.javadsl.ServerBinding;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class McpTest {

    static ActorTestKit kit;
    static ServerBinding binding;
    static URI endpoint;

    // Test-only tokens; a real application checks signed tokens in its authorizer.
    static final McpAuthorizer AUTH = token -> switch (token == null ? "" : token) {
        case "reader-token" -> Optional.of(new McpPrincipal("reader", Set.of()));
        case "writer-token" -> Optional.of(new McpPrincipal("writer", Set.of("orders:write")));
        default -> Optional.empty();
    };

    @BeforeAll
    static void start() {
        kit = ActorTestKit.create("mcp");
        ToolRegistry tools = new ToolRegistry().registerAnnotated(new StoreTools());
        McpServer server = new McpServer(tools, List.of("product_info", "hold_stock"), "store", "1");
        binding = new McpHttpEndpoint(server, AUTH).bind(kit.system(), "127.0.0.1", 0).toCompletableFuture().join();
        endpoint = URI.create("http://127.0.0.1:" + binding.localAddress().getPort() + "/mcp");
    }

    @AfterAll
    static void stop() {
        binding.unbind().toCompletableFuture().join();
        kit.shutdownTestKit();
    }

    static McpClient client(String token) {
        return new McpClient(new HttpMcpTransport(endpoint, () -> token, Duration.ofSeconds(10)));
    }

    @Test
    void listsOnlyTheToolsTheCallerMayUse() {
        McpClient reader = client("reader-token").connect().toCompletableFuture().join();
        assertThat(reader.serverInfo().path("serverInfo").path("name").asText()).isEqualTo("store");
        List<McpClient.RemoteTool> tools = reader.listTools().toCompletableFuture().join();
        assertThat(tools).extracting(McpClient.RemoteTool::name).containsExactly("product_info");
        assertThat(tools.get(0).readOnlyHint()).isTrue();

        McpClient writer = client("writer-token").connect().toCompletableFuture().join();
        assertThat(writer.listTools().toCompletableFuture().join()).extracting(McpClient.RemoteTool::name)
                .containsExactly("product_info", "hold_stock");

        JsonNode denied = reader.callTool("hold_stock", Json.object().put("sku", "S").put("quantity", 1), null)
                .handle((r, e) -> e == null ? r : Json.object().put("failed", e.getCause().getMessage()))
                .toCompletableFuture().join();
        assertThat(denied.path("failed").asText()).contains("Unknown tool");
    }

    @Test
    void refusesMissingOrWrongTokens() {
        assertThatThrownBy(() -> client("nope").connect().toCompletableFuture().join())
                .isInstanceOf(CompletionException.class)
                .cause().isInstanceOfSatisfying(McpException.class, e -> assertThat(e.code()).isEqualTo(401));
    }

    @Test
    void remoteToolsWorkLikeLocalOnes() {
        McpClient writer = client("writer-token").connect().toCompletableFuture().join();
        ToolRegistry registry = new ToolRegistry();
        List<Tool> added = McpTools.registerAll(registry, writer, "store_").toCompletableFuture().join();
        assertThat(added).hasSize(2);
        Tool info = registry.get("store_product_info").orElseThrow();
        assertThat(info.descriptor().readOnly()).isTrue();
        assertThat(info.descriptor().inputSchema().path("required").toString()).contains("sku");
        JsonNode r = info.invoke(new ToolInvocation("store_product_info", Json.object().put("sku", "S-1"), "k1", "test", null))
                .toCompletableFuture().join();
        assertThat(r.path("price").asDouble()).isEqualTo(12.5);
        assertThat(registry.get("store_hold_stock").orElseThrow().descriptor().idempotent()).isTrue();

        assertThatThrownBy(() -> info.invoke(new ToolInvocation("store_product_info", Json.object().put("sku", "missing"),
                "k2", "test", null)).toCompletableFuture().join())
                .cause().isInstanceOf(ToolException.class).hasMessageContaining("No product missing");
        assertThatThrownBy(() -> info.invoke(new ToolInvocation("store_product_info", Json.object(), "k3", "test", null))
                .toCompletableFuture().join())
                .cause().hasMessageContaining("Invalid arguments");
    }

    @Test
    void stdioServersWork() {
        String java = ProcessHandle.current().info().command().orElse("java");
        McpClient c = McpClient.stdio(List.of(java, "-cp", System.getProperty("java.class.path"),
                StdioTestServer.class.getName()));
        try {
            c.connect().toCompletableFuture().join();
            assertThat(c.listTools().toCompletableFuture().join()).hasSize(2);
            JsonNode r = c.callTool("hold_stock", Json.object().put("sku", "S-2").put("quantity", 3), "idem-1")
                    .toCompletableFuture().join();
            assertThat(McpTools.resultValue(r).path("held").asInt()).isEqualTo(3);
        } finally {
            c.close();
        }
    }
}
