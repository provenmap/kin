package com.provenmap.durableagents.grpc;

import com.fasterxml.jackson.databind.JsonNode;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.tool.AgentTool;
import com.provenmap.durableagents.tool.Tool;
import com.provenmap.durableagents.tool.ToolException;
import com.provenmap.durableagents.tool.ToolInvocation;
import com.provenmap.durableagents.tool.ToolRegistry;
import io.grpc.Server;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class GrpcToolsTest {

    public static class Pricing {
        final List<String> keys = new CopyOnWriteArrayList<>();

        @AgentTool(description = "Quotes a price", readOnly = true)
        public Map<String, Object> quote(String sku, int quantity) {
            return Map.of("sku", sku, "total", 9.5 * quantity);
        }

        @AgentTool(description = "Applies a discount", idempotent = true, scope = "pricing:write")
        public Map<String, Object> applyDiscount(String orderId, int percent, ToolInvocation inv) {
            keys.add(inv.idempotencyKey());
            if (percent > 50) throw ToolException.rejected("Discounts above 50% need a manager");
            return Map.of("orderId", orderId, "percent", percent);
        }
    }

    static Server server;
    static GrpcToolSource source;
    static final Pricing pricing = new Pricing();

    @BeforeAll
    static void start() throws Exception {
        String name = InProcessServerBuilder.generateName();
        server = InProcessServerBuilder.forName(name).directExecutor()
                .addService(new ToolServiceImpl(new ToolRegistry().registerAnnotated(pricing))).build().start();
        source = new GrpcToolSource(InProcessChannelBuilder.forName(name).directExecutor().build(), Duration.ofSeconds(5));
    }

    @AfterAll
    static void stop() {
        source.close();
        server.shutdownNow();
    }

    @Test
    void offersAServicesToolsToAgents() {
        ToolRegistry registry = new ToolRegistry();
        List<Tool> tools = source.registerAll(registry, "pricing_").toCompletableFuture().join();
        assertThat(tools).extracting(t -> t.descriptor().name()).containsExactlyInAnyOrder("pricing_quote", "pricing_apply_discount");
        Tool discount = registry.get("pricing_apply_discount").orElseThrow();
        assertThat(discount.descriptor().idempotent()).isTrue();
        assertThat(discount.descriptor().scope()).isEqualTo("pricing:write");
        assertThat(registry.get("pricing_quote").orElseThrow().descriptor().readOnly()).isTrue();

        JsonNode quote = registry.get("pricing_quote").orElseThrow()
                .invoke(new ToolInvocation("pricing_quote", Json.object().put("sku", "S").put("quantity", 2), "k0", "test", null))
                .toCompletableFuture().join();
        assertThat(quote.path("total").asDouble()).isEqualTo(19.0);

        JsonNode ok = discount.invoke(new ToolInvocation("pricing_apply_discount",
                Json.object().put("orderId", "O1").put("percent", 10), "wf-1/step-2", "workflow:x", "cust-1"))
                .toCompletableFuture().join();
        assertThat(ok.path("percent").asInt()).isEqualTo(10);
        assertThat(pricing.keys).contains("wf-1/step-2");

        assertThatThrownBy(() -> discount.invoke(new ToolInvocation("pricing_apply_discount",
                Json.object().put("orderId", "O1").put("percent", 80), "k2", "test", null)).toCompletableFuture().join())
                .cause().isInstanceOfSatisfying(ToolException.class, e -> {
                    assertThat(e.kind()).isEqualTo(ToolException.Kind.REJECTED);
                    assertThat(e.getMessage()).contains("manager");
                });

        assertThatThrownBy(() -> discount.invoke(new ToolInvocation("pricing_apply_discount",
                Json.object().put("orderId", "O1"), "k3", "test", null)).toCompletableFuture().join())
                .cause().hasMessageContaining("Invalid arguments");
    }
}
