package com.batchforge.provider;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** Chooses the provider for a model: {@code mock*} models go to the mock, everything else to OpenAI-compatible. */
@Component
public class ProviderRouter {

    private final MockLlmProvider mock;
    private final ObjectProvider<OpenAiCompatibleProvider> openAi;

    public ProviderRouter(MockLlmProvider mock, ObjectProvider<OpenAiCompatibleProvider> openAi) {
        this.mock = mock;
        this.openAi = openAi;
    }

    public boolean supports(String model) {
        return model != null && (model.startsWith("mock") || openAi.getIfAvailable() != null);
    }

    public LlmProvider forModel(String model) {
        if (model.startsWith("mock")) {
            return mock;
        }
        OpenAiCompatibleProvider provider = openAi.getIfAvailable();
        if (provider == null) {
            throw new IllegalStateException("No provider configured for model " + model);
        }
        return provider;
    }
}
