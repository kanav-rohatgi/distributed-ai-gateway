package com.ai.gateway_service.payloads;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public class GenerateKeyRequestDTO {
    @NotBlank
    @Size(max = 100)
    private String clientName;

    // Optional. Below 1 the bucket could never hold a whole token.
    @DecimalMin("1")
    private Double rateLimitCapacity;

    public String getClientName() { return clientName; }
    public void setClientName(String clientName) { this.clientName = clientName; }
    public Double getRateLimitCapacity() { return rateLimitCapacity; }
    public void setRateLimitCapacity(Double rateLimitCapacity) { this.rateLimitCapacity = rateLimitCapacity; }
}
