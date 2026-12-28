package com.ai.gateway_service.payloads;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

public class ChatRequestDTO {
    public static final int MAX_PROMPT_LENGTH = 10_000;

    @NotBlank
    @Size(max = MAX_PROMPT_LENGTH)
    private String prompt;

    public String getPrompt() { return prompt; }
    public void setPrompt(String prompt) { this.prompt = prompt; }
}
