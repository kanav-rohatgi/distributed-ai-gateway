package com.ai.gateway_service.client.impl;

import com.ai.gateway_service.client.LlmProviderClient;
import com.ai.gateway_service.client.LlmResponse;
import com.ai.gateway_service.payloads.OllamaChatResponse;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.util.List;
import java.util.Map;

@Component
public class GroqProviderClient implements LlmProviderClient {
    private final RestTemplate restTemplate;

    @Value("${llm.provider.groq.api-key}")
    private String apiKey;

    @Value("${llm.provider.groq.base-url}")
    private String baseUrl;

    @Value("${llm.provider.groq.model}")
    private String model;

    public GroqProviderClient(RestTemplate restTemplate) {
        this.restTemplate = restTemplate;
    }

    @Override
    @CircuitBreaker(name = "groq")
    public LlmResponse sendPrompt(String prompt) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(apiKey);

        Map<String, Object> body = Map.of(
                "model", model,
                "messages", List.of(Map.of("role", "user", "content", prompt))
        );

        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(body, headers);

        ResponseEntity<OllamaChatResponse> response =
                restTemplate.postForEntity(baseUrl, entity, OllamaChatResponse.class);

        OllamaChatResponse completion = response.getBody();
        String content = completion.getChoices()
                .get(0)
                .getMessage()
                .getContent();
        return new LlmResponse(content, completion.getTotalTokens());
    }

    @Override
    public String getProviderName() {
        return "groq";
    }
}
