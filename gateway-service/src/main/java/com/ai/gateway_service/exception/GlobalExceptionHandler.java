package com.ai.gateway_service.exception;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;
import java.util.stream.Collectors;

@RestControllerAdvice
public class GlobalExceptionHandler {
    @ExceptionHandler(RateLimitExceededException.class)
    public ResponseEntity<Map<String, String>> handleRateLimit(RateLimitExceededException ex) {
        return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                .body(Map.of("error", "rate_limit_exceeded", "message", ex.getMessage()));
    }

    @ExceptionHandler(AllProvidersFailedException.class)
    public ResponseEntity<Map<String, String>> handleAllProvidersFailed(AllProvidersFailedException ex) {
        // the cause stays in the logs: it can hold provider URLs and error bodies
        return unavailable("providers_unavailable", "No LLM provider could answer. Please retry later.");
    }

    // Redis or Postgres cannot be reached, or did not answer in time
    @ExceptionHandler({DataAccessResourceFailureException.class, QueryTimeoutException.class,
            CannotCreateTransactionException.class})
    public ResponseEntity<Map<String, String>> handleStoreUnavailable(Exception ex) {
        System.err.println("Data store unavailable: " + ex.getMessage());
        return unavailable("service_unavailable", "The service is temporarily unavailable. Please retry later.");
    }

    private ResponseEntity<Map<String, String>> unavailable(String error, String message) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "15")
                .body(Map.of("error", error, "message", message));
    }


    @ExceptionHandler(ClientAlreadyExistsException.class)
    public ResponseEntity<Map<String, String>> handleDuplicateClient(ClientAlreadyExistsException ex) {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("error", "client_already_exists", "message", ex.getMessage()));
    }

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<Map<String, String>> handleInvalidRequest(MethodArgumentNotValidException ex) {
        String message = ex.getBindingResult().getFieldErrors().stream()
                .map(error -> error.getField() + " " + error.getDefaultMessage())
                .sorted()
                .collect(Collectors.joining("; "));
        return ResponseEntity.badRequest()
                .body(Map.of("error", "invalid_request", "message", message));
    }
}
