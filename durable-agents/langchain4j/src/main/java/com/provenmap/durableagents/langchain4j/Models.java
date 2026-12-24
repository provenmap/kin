package com.provenmap.durableagents.langchain4j;

import dev.langchain4j.model.chat.StreamingChatModel;

import java.time.Duration;
import java.util.function.Function;

/**
 * Shortcuts for common providers. Each needs its LangChain4j module on the classpath:
 * {@code dev.langchain4j:langchain4j-ollama} or {@code dev.langchain4j:langchain4j-open-ai}.
 */
public final class Models {

    private Models() {}

    public static StreamingChatModel ollama(String baseUrl, String modelName) {
        return dev.langchain4j.model.ollama.OllamaStreamingChatModel.builder()
                .baseUrl(baseUrl).modelName(modelName).timeout(Duration.ofMinutes(5)).build();
    }

    /** The API key is passed in by the caller, typically read from an environment variable; it is never logged. */
    public static StreamingChatModel openAi(String apiKey, String modelName) {
        return dev.langchain4j.model.openai.OpenAiStreamingChatModel.builder()
                .apiKey(apiKey).modelName(modelName).timeout(Duration.ofMinutes(5)).build();
    }

    /** An OpenAI-compatible server at {@code baseUrl}, such as a local vLLM or LM Studio. */
    public static StreamingChatModel openAiCompatible(String baseUrl, String apiKey, String modelName) {
        return dev.langchain4j.model.openai.OpenAiStreamingChatModel.builder()
                .baseUrl(baseUrl).apiKey(apiKey).modelName(modelName).timeout(Duration.ofMinutes(5)).build();
    }

    /**
     * A resolver for {@link LangChain4jModelGateway.Builder#resolver}: names {@code ollama:<model>} go to Ollama at
     * {@code ollamaUrl}, {@code openai:<model>} to OpenAI when {@code openAiKey} is set.
     */
    public static Function<String, Object> byPrefix(String ollamaUrl, String openAiKey) {
        return name -> {
            if (name.startsWith("ollama:")) return ollama(ollamaUrl, name.substring("ollama:".length()));
            if (name.startsWith("openai:") && openAiKey != null && !openAiKey.isBlank()) {
                return openAi(openAiKey, name.substring("openai:".length()));
            }
            return null;
        };
    }
}
