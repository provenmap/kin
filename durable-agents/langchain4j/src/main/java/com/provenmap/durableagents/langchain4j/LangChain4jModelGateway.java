package com.provenmap.durableagents.langchain4j;

import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.exception.AuthenticationException;
import dev.langchain4j.exception.HttpException;
import dev.langchain4j.exception.InternalServerException;
import dev.langchain4j.exception.InvalidRequestException;
import dev.langchain4j.exception.ModelNotFoundException;
import dev.langchain4j.exception.NonRetriableException;
import dev.langchain4j.exception.RateLimitException;
import dev.langchain4j.exception.RetriableException;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ResponseFormat;
import dev.langchain4j.model.chat.request.ResponseFormatType;
import dev.langchain4j.model.chat.request.json.JsonSchema;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.chat.response.StreamingChatResponseHandler;
import com.provenmap.durableagents.json.Json;
import com.provenmap.durableagents.model.ChatMessage;
import com.provenmap.durableagents.model.ModelException;
import com.provenmap.durableagents.model.ModelGateway;
import com.provenmap.durableagents.model.ModelRequest;
import com.provenmap.durableagents.model.ModelResponse;
import com.provenmap.durableagents.model.TokenListener;
import com.provenmap.durableagents.model.TokenUsage;
import com.provenmap.durableagents.model.ToolCallRequest;
import com.provenmap.durableagents.model.ToolSpec;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;

/**
 * The default model gateway: routes each request by model name to a LangChain4j {@link StreamingChatModel} or
 * {@link ChatModel}. Streaming models pass tokens on as they arrive; blocking models run on virtual threads, so no
 * Pekko dispatcher thread waits on a model.
 *
 * <pre>{@code
 * ModelGateway models = LangChain4jModelGateway.builder()
 *     .streaming("ollama:llama3.2", Models.ollama("http://localhost:11434", "llama3.2"))
 *     .build();
 * }</pre>
 *
 * The model name in an agent definition is the routing key. A {@linkplain Builder#resolver resolver} can create
 * models on first use, for example for any name that starts with {@code ollama:}.
 */
public final class LangChain4jModelGateway implements ModelGateway {

    private final Map<String, Object> models;
    private final Function<String, Object> resolver;
    private final boolean useResponseFormat;
    private final ExecutorService blockingCalls = Executors.newVirtualThreadPerTaskExecutor();

    private LangChain4jModelGateway(Builder b) {
        this.models = new java.util.concurrent.ConcurrentHashMap<>(b.models);
        this.resolver = b.resolver;
        this.useResponseFormat = b.useResponseFormat;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private final Map<String, Object> models = new LinkedHashMap<>();
        private Function<String, Object> resolver;
        private boolean useResponseFormat = true;

        public Builder streaming(String name, StreamingChatModel model) {
            models.put(name, model);
            return this;
        }

        public Builder blocking(String name, ChatModel model) {
            models.put(name, model);
            return this;
        }

        /**
         * Creates a model for a name that was not registered. Return a {@link StreamingChatModel}, a
         * {@link ChatModel}, or null for an unknown name. The result is kept for later calls.
         */
        public Builder resolver(Function<String, Object> resolver) {
            this.resolver = resolver;
            return this;
        }

        /**
         * Whether to ask the model for JSON matching the agent's output schema (on by default). Turn it off for
         * models that reject response formats; the runtime still validates the answer and asks again.
         */
        public Builder useResponseFormat(boolean on) {
            this.useResponseFormat = on;
            return this;
        }

        public LangChain4jModelGateway build() {
            return new LangChain4jModelGateway(this);
        }
    }

    @Override
    public CompletionStage<ModelResponse> call(ModelRequest request, TokenListener listener) {
        Object model = models.get(request.model());
        if (model == null && resolver != null) {
            model = resolver.apply(request.model());
            if (model != null) models.put(request.model(), model);
        }
        if (model == null) {
            return CompletableFuture.failedFuture(new ModelException(ModelException.Kind.UNKNOWN_MODEL,
                    "No model registered under the name " + request.model()));
        }
        ChatRequest chatRequest;
        try {
            chatRequest = toChatRequest(request);
        } catch (RuntimeException e) {
            return CompletableFuture.failedFuture(new ModelException(ModelException.Kind.INVALID_REQUEST,
                    "Could not build the request: " + e.getMessage(), e));
        }
        if (model instanceof StreamingChatModel streaming) {
            CompletableFuture<ModelResponse> out = new CompletableFuture<>();
            try {
                streaming.chat(chatRequest, new StreamingChatResponseHandler() {
                    @Override
                    public void onPartialResponse(String partial) {
                        if (partial != null && !partial.isEmpty()) {
                            try {
                                listener.onToken(partial);
                            } catch (RuntimeException ignored) {
                                // A slow or failing listener must not break the call.
                            }
                        }
                    }

                    @Override
                    public void onCompleteResponse(ChatResponse response) {
                        out.complete(toModelResponse(response, request.model()));
                    }

                    @Override
                    public void onError(Throwable error) {
                        out.completeExceptionally(classify(error));
                    }
                });
            } catch (RuntimeException e) {
                out.completeExceptionally(classify(e));
            }
            return out;
        }
        if (model instanceof ChatModel blocking) {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return toModelResponse(blocking.chat(chatRequest), request.model());
                } catch (RuntimeException e) {
                    throw classify(e);
                }
            }, blockingCalls);
        }
        return CompletableFuture.failedFuture(new ModelException(ModelException.Kind.INVALID_REQUEST,
                "Model " + request.model() + " is neither a ChatModel nor a StreamingChatModel"));
    }

    ChatRequest toChatRequest(ModelRequest request) {
        List<dev.langchain4j.data.message.ChatMessage> messages = new ArrayList<>();
        for (ChatMessage m : request.messages()) {
            switch (m.role()) {
                case SYSTEM -> messages.add(SystemMessage.from(m.content()));
                case USER -> messages.add(UserMessage.from(m.content() == null ? "" : m.content()));
                case ASSISTANT -> {
                    List<ToolExecutionRequest> calls = new ArrayList<>();
                    for (ToolCallRequest c : m.toolCalls()) {
                        calls.add(ToolExecutionRequest.builder().id(c.id()).name(c.name())
                                .arguments(c.arguments() == null ? "{}" : Json.write(c.arguments())).build());
                    }
                    String text = m.content() == null || m.content().isEmpty() ? null : m.content();
                    if (calls.isEmpty()) messages.add(new AiMessage(text == null ? "" : text));
                    else messages.add(text == null ? new AiMessage(calls) : new AiMessage(text, calls));
                }
                case TOOL -> messages.add(ToolExecutionResultMessage.from(m.toolCallId(), m.toolName(),
                        m.content() == null ? "" : m.content()));
            }
        }
        ChatRequest.Builder b = ChatRequest.builder().messages(messages);
        if (!request.tools().isEmpty()) {
            List<ToolSpecification> specs = new ArrayList<>();
            for (ToolSpec t : request.tools()) {
                specs.add(ToolSpecification.builder().name(t.name()).description(t.description())
                        .parameters(JsonSchemaConverter.toObjectSchema(t.inputSchema())).build());
            }
            b.toolSpecifications(specs);
        }
        if (request.maxOutputTokens() > 0) b.maxOutputTokens(request.maxOutputTokens());
        // A response format and tools together confuse several providers; ask for JSON only on a call without tools.
        if (useResponseFormat && request.outputSchema() != null && request.tools().isEmpty()) {
            b.responseFormat(ResponseFormat.builder().type(ResponseFormatType.JSON)
                    .jsonSchema(JsonSchema.builder().name("answer")
                            .rootElement(JsonSchemaConverter.toElement(request.outputSchema())).build())
                    .build());
        }
        return b.build();
    }

    static ModelResponse toModelResponse(ChatResponse response, String requestedModel) {
        AiMessage ai = response.aiMessage();
        List<ToolCallRequest> calls = new ArrayList<>();
        if (ai != null && ai.hasToolExecutionRequests()) {
            for (ToolExecutionRequest r : ai.toolExecutionRequests()) {
                JsonNode args;
                try {
                    args = r.arguments() == null || r.arguments().isBlank() ? Json.object() : Json.parse(r.arguments());
                } catch (RuntimeException e) {
                    // Keep what the model sent, so validation can tell it what was wrong.
                    args = Json.object().put("_unparsed", r.arguments());
                }
                calls.add(new ToolCallRequest(r.id() == null ? UUID.randomUUID().toString() : r.id(), r.name(), args));
            }
        }
        dev.langchain4j.model.output.TokenUsage u = response.tokenUsage();
        TokenUsage usage = u == null ? TokenUsage.ZERO : new TokenUsage(
                u.inputTokenCount() == null ? 0 : u.inputTokenCount(),
                u.outputTokenCount() == null ? 0 : u.outputTokenCount());
        // The requested name is kept: it is the routing key and the key of the price table.
        return new ModelResponse(ai == null ? null : ai.text(), calls, usage, requestedModel);
    }

    /** Maps LangChain4j's exceptions onto the kinds the agent's retry policy understands. */
    static ModelException classify(Throwable error) {
        Throwable e = error instanceof java.util.concurrent.CompletionException && error.getCause() != null
                ? error.getCause() : error;
        if (e instanceof ModelException me) return me;
        String msg = e.getClass().getSimpleName() + ": " + e.getMessage();
        if (e instanceof AuthenticationException) return new ModelException(ModelException.Kind.AUTHENTICATION, msg, e);
        if (e instanceof ModelNotFoundException) return new ModelException(ModelException.Kind.UNKNOWN_MODEL, msg, e);
        if (e instanceof InvalidRequestException) return new ModelException(ModelException.Kind.INVALID_REQUEST, msg, e);
        if (e instanceof RateLimitException || e instanceof InternalServerException || e instanceof RetriableException
                || e instanceof dev.langchain4j.exception.TimeoutException || e instanceof IOException
                || e.getCause() instanceof IOException) {
            return new ModelException(ModelException.Kind.TRANSIENT, msg, e);
        }
        if (e instanceof HttpException he) {
            int code = he.statusCode();
            if (code == 401 || code == 403) return new ModelException(ModelException.Kind.AUTHENTICATION, msg, e);
            if (code == 404) return new ModelException(ModelException.Kind.UNKNOWN_MODEL, msg, e);
            if (code == 429 || code >= 500) return new ModelException(ModelException.Kind.TRANSIENT, msg, e);
            return new ModelException(ModelException.Kind.INVALID_REQUEST, msg, e);
        }
        if (e instanceof NonRetriableException) return new ModelException(ModelException.Kind.INVALID_REQUEST, msg, e);
        return new ModelException(ModelException.Kind.TRANSIENT, msg, e);
    }
}
