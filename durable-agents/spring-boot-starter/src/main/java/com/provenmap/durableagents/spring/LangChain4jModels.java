package com.provenmap.durableagents.spring;

import com.provenmap.durableagents.langchain4j.LangChain4jModelGateway;
import com.provenmap.durableagents.langchain4j.Models;
import com.provenmap.durableagents.model.ModelGateway;

/** Kept apart so that the starter loads without durable-agents-langchain4j. */
final class LangChain4jModels {

    private LangChain4jModels() {}

    static ModelGateway byPrefix(DurableAgentsProperties properties) {
        return LangChain4jModelGateway.builder()
                .resolver(Models.byPrefix(properties.getOllama().getBaseUrl(), properties.getOpenai().getApiKey()))
                .build();
    }
}
