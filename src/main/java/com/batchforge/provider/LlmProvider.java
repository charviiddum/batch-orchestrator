package com.batchforge.provider;

/**
 * A synchronous LLM inference backend. Implementations must throw {@link ProviderException}
 * for provider-reported failures so the orchestrator can classify them.
 */
public interface LlmProvider {

    LlmResponse generate(LlmRequest request);
}
