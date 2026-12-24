package com.provenmap.durableagents.langchain4j;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.json.JsonEnumSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import dev.langchain4j.model.output.TokenUsage;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.model.ChatMessage;
import com.provenmap.durableagents.model.ModelException;
import com.provenmap.durableagents.model.ModelRequest;
import com.provenmap.durableagents.model.ModelResponse;
import com.provenmap.durableagents.model.ToolCallRequest;
import com.provenmap.durableagents.model.ToolSpec;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Runs without a real model: fake LangChain4j models record the requests and answer from a script. */
class LangChain4jModelGatewayTest {

    final List<ChatRequest> seen = new ArrayList<>();

    final StreamingChatModel streaming = new StreamingChatModel() {
        @Override
        public void chat(ChatRequest request, StreamingChatResponseHandler handler) {
            seen.add(request);
            boolean hasToolResult = request.messages().stream().anyMatch(m -> m instanceof ToolExecutionResultMessage);
            if (!hasToolResult) {
                handler.onCompleteResponse(ChatResponse.builder()
                        .aiMessage(new AiMessage(List.of(ToolExecutionRequest.builder().id("call-1").name("lookup_order")
                                .arguments("{\"orderId\":\"A1\"}").build())))
                        .tokenUsage(new TokenUsage(10, 5)).build());
                return;
            }
            new Thread(() -> {
                handler.onPartialResponse("It was ");
                handler.onPartialResponse("delivered.");
                handler.onCompleteResponse(ChatResponse.builder().aiMessage(new AiMessage("It was delivered."))
                        .tokenUsage(new TokenUsage(20, 4)).build());
            }).start();
        }
    };

    final ChatModel overloaded = new ChatModel() {
        @Override
        public ChatResponse chat(ChatRequest request) {
            throw new RateLimitException("slow down");
        }
    };

    final LangChain4jModelGateway gateway = LangChain4jModelGateway.builder()
            .streaming("fake", streaming)
            .blocking("overloaded", overloaded)
            .build();

    static final ToolSpec LOOKUP = new ToolSpec("lookup_order", "Looks up an order", Json.parse("""
            {"type":"object","required":["orderId"],"properties":{
              "orderId":{"type":"string","description":"The order id"},
              "channel":{"type":"string","enum":["web","store"]}}}"""));

    @Test
    void callsToolsThenStreamsTheAnswer() throws Exception {
        List<ChatMessage> history = new ArrayList<>(List.of(ChatMessage.system("You help with orders."),
                ChatMessage.user("Where is A1?")));
        ModelResponse first = gateway.call(new ModelRequest("fake", history, List.of(LOOKUP), null, 256))
                .toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThat(first.toolCalls()).containsExactly(new ToolCallRequest("call-1", "lookup_order",
                Json.parse("{\"orderId\":\"A1\"}")));
        assertThat(first.usage().inputTokens()).isEqualTo(10);

        ChatRequest sent = seen.get(0);
        assertThat(sent.maxOutputTokens()).isEqualTo(256);
        JsonObjectSchema params = sent.toolSpecifications().get(0).parameters();
        assertThat(params.required()).containsExactly("orderId");
        assertThat(params.properties().get("channel")).isInstanceOf(JsonEnumSchema.class);

        history.add(ChatMessage.assistant("", first.toolCalls()));
        history.add(ChatMessage.toolResult("call-1", "lookup_order", "{\"status\":\"delivered\"}"));
        List<String> tokens = new ArrayList<>();
        ModelResponse second = gateway.call(new ModelRequest("fake", history, List.of(LOOKUP), null, 0),
                tokens::add).toCompletableFuture().get(5, TimeUnit.SECONDS);
        assertThat(second.text()).isEqualTo("It was delivered.");
        assertThat(String.join("", tokens)).isEqualTo("It was delivered.");
        assertThat(second.model()).isEqualTo("fake");
    }

    @Test
    void asksForJsonWhenTheAgentHasAnOutputSchema() throws Exception {
        try {
            gateway.call(new ModelRequest("fake", List.of(ChatMessage.user("x")), List.of(),
                    Json.parse("{\"type\":\"object\",\"properties\":{\"ok\":{\"type\":\"boolean\"}}}"), 0))
                    .toCompletableFuture().get(5, TimeUnit.SECONDS);
        } catch (Exception ignored) {
            // The fake answers with a tool call; only the request matters here.
        }
        assertThat(seen.get(seen.size() - 1).responseFormat()).isNotNull();
    }

    @Test
    void rateLimitsAreRetryable() {
        assertThatThrownBy(() -> gateway.call(new ModelRequest("overloaded", List.of(ChatMessage.user("x")), List.of(),
                null, 0)).toCompletableFuture().join())
                .isInstanceOf(CompletionException.class)
                .cause().isInstanceOfSatisfying(ModelException.class, e -> assertThat(e.retryable()).isTrue());
    }

    @Test
    void unknownModelsFailClearly() {
        assertThatThrownBy(() -> gateway.call(new ModelRequest("nope", List.of(ChatMessage.user("x")), List.of(),
                null, 0)).toCompletableFuture().join())
                .cause().isInstanceOfSatisfying(ModelException.class,
                        e -> assertThat(e.kind()).isEqualTo(ModelException.Kind.UNKNOWN_MODEL));
    }

    @Test
    void resolvesModelsByPrefix() {
        LangChain4jModelGateway g = LangChain4jModelGateway.builder()
                .resolver(name -> name.startsWith("fake:") ? streaming : null).build();
        ModelResponse r = g.call(new ModelRequest("fake:any", List.of(ChatMessage.user("x")), List.of(), null, 0))
                .toCompletableFuture().join();
        assertThat(r.toolCalls()).hasSize(1);
    }
}
