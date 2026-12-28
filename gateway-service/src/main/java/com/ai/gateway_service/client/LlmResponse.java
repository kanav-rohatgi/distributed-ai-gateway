package com.ai.gateway_service.client;

/** totalTokens is null when the provider did not report usage. */
public record LlmResponse(String content, Integer totalTokens) {
}
