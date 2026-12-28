package com.ai.gateway_service.config;

import org.springframework.web.client.HttpClientErrorException;

import java.util.Set;
import java.util.function.Predicate;

/**
 * Tells the circuit breakers which errors to ignore: the provider is healthy, it just refused
 * this particular request. Counting these would let one client's bad input block everyone.
 * Other errors (timeouts, 5xx, 429, and 401 or 404 from a wrong key or model) still count.
 */
public class RejectedRequestPredicate implements Predicate<Throwable> {

    // bad request, content too large, unprocessable content
    private static final Set<Integer> REJECTED_STATUSES = Set.of(400, 413, 422);

    @Override
    public boolean test(Throwable failure) {
        return failure instanceof HttpClientErrorException error
                && REJECTED_STATUSES.contains(error.getStatusCode().value());
    }
}
