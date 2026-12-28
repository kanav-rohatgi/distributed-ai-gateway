package com.ai.gateway_service.resilience;

import com.ai.gateway_service.exception.AllProvidersFailedException;
import com.ai.gateway_service.exception.GlobalExceptionHandler;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class UnavailableResponseTest {

    @RestController
    static class FailingController {
        @GetMapping("/providers")
        String providers() {
            throw new AllProvidersFailedException("All providers failed",
                    new RuntimeException("http://internal-provider-url"));
        }

        @GetMapping("/redis")
        String redis() {
            throw new RedisConnectionFailureException("Unable to connect to redis");
        }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new FailingController())
            .setControllerAdvice(new GlobalExceptionHandler())
            .build();

    @Test
    void allProvidersFailingIs503WithoutInternalDetails() throws Exception {
        mvc.perform(get("/providers"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Retry-After", "15"))
                .andExpect(jsonPath("$.error").value("providers_unavailable"))
                .andExpect(content().string(not(containsString("internal-provider-url"))));
    }

    @Test
    void unreachableDataStoreIs503() throws Exception {
        mvc.perform(get("/redis"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error").value("service_unavailable"));
    }
}
