package com.ai.gateway_service.client;

public interface LlmProviderClient {

    LlmResponse sendPrompt(String prompt);

    String getProviderName();
}
