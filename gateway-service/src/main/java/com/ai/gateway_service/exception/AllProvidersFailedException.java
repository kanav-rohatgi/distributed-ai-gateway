package com.ai.gateway_service.exception;

public class AllProvidersFailedException extends RuntimeException {
    public AllProvidersFailedException(String message, Throwable cause) {
        super(message, cause);
    }
}
