package com.provenmap.kin.spring;

import com.provenmap.kin.langchain4j.LangChain4jModelGateway;
import com.provenmap.kin.langchain4j.Models;
import com.provenmap.kin.model.ModelGateway;

/** Kept apart so that the starter loads without kin-langchain4j. */
final class LangChain4jModels {

    private LangChain4jModels() {}

    static ModelGateway byPrefix(KinProperties properties) {
        return LangChain4jModelGateway.builder()
                .resolver(Models.byPrefix(properties.getOllama().getBaseUrl(), properties.getOpenai().getApiKey()))
                .build();
    }
}
