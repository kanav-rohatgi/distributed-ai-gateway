package com.ai.gateway_service.payloads;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.List;

public class OllamaChatResponse {
    private List<Choice> choices;
    private Usage usage;

    public static class Usage {
        @JsonProperty("total_tokens")
        private Integer totalTokens;
        public Integer getTotalTokens() { return totalTokens; }
        public void setTotalTokens(Integer totalTokens) { this.totalTokens = totalTokens; }
    }

    public static class Choice {
        private Message message;
        public Message getMessage() { return message; }
        public void setMessage(Message message) { this.message = message; }
    }

    public static class Message {
        private String content;
        public String getContent() { return content; }
        public void setContent(String content) { this.content = content; }
    }

    public List<Choice> getChoices() { return choices; }
    public void setChoices(List<Choice> choices) { this.choices = choices; }
    public Usage getUsage() { return usage; }
    public void setUsage(Usage usage) { this.usage = usage; }

    public Integer getTotalTokens() { return usage != null ? usage.getTotalTokens() : null; }
}
