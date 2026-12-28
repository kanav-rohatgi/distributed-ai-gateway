package com.ai.gateway_service.exception;

public class ClientAlreadyExistsException extends RuntimeException {
    public ClientAlreadyExistsException(String clientName) {
        super("A key already exists for client: " + clientName);
    }
}
