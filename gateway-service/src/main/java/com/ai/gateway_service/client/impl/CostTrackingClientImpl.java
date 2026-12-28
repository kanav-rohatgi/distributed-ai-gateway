package com.ai.gateway_service.client.impl;

import com.ai.gateway_service.client.CostTrackingClient;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.util.HashMap;
import java.util.Map;

@Component
public class CostTrackingClientImpl implements CostTrackingClient {

    private final RestTemplate loadBalancedRestTemplate;

    public CostTrackingClientImpl(@Qualifier("loadBalancedRestTemplate") RestTemplate loadBalancedRestTemplate) {
        this.loadBalancedRestTemplate = loadBalancedRestTemplate;
    }

    // Async works here because callers reach this bean through its Spring proxy
    @Async
    @Override
    public void logUsage(String clientId, String provider, Integer tokensEstimate, String status) {
        // building the json to send as Request Body
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);

        // HashMap, because Map.of rejects the null sent for an unknown token count
        Map<String, Object> body = new HashMap<>();
        body.put("clientId", clientId);
        body.put("provider", provider);
        body.put("tokensEstimate", tokensEstimate);
        body.put("status", status);

        HttpEntity<Map<String, Object>> entity = new HttpEntity<>(body, headers);

        try {
            loadBalancedRestTemplate.postForEntity(
                    "http://cost-tracking-service/internal/usage",
                    entity,
                    Void.class
            );
        } catch (Exception e) {
            // The chat response has already gone out, so a failure is only reported
            System.err.println("Failed to log usage: " + e.getMessage());
        }
    }
}
