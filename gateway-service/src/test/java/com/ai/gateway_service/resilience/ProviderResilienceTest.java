package com.ai.gateway_service.resilience;

import com.ai.gateway_service.client.CostTrackingClient;
import com.ai.gateway_service.client.impl.GroqProviderClient;
import com.ai.gateway_service.client.impl.OllamaProviderClient;
import com.ai.gateway_service.config.RestTemplateConfig;
import com.ai.gateway_service.exception.AllProvidersFailedException;
import com.ai.gateway_service.payloads.ChatRequestDTO;
import com.ai.gateway_service.payloads.ChatResponseDTO;
import com.ai.gateway_service.service.ChatService;
import com.ai.gateway_service.service.impl.ChatServiceImpl;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.springboot3.circuitbreaker.autoconfigure.CircuitBreakerAutoConfiguration;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.aop.AopAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.FileSystemResource;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * Runs the real provider clients, circuit breakers and failover loop against fake providers.
 * Breaker error rules and timeouts come from application.yaml; only the values that normally
 * come from the config server are set here.
 */
@SpringBootTest(
        classes = ProviderResilienceTest.TestApp.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE,
        properties = {
                // application.yaml is loaded below instead, so that its config server import does not run
                "spring.config.name=resilience-test",
                "spring.cloud.config.import-check.enabled=false",
                "llm.http.read-timeout=500ms",
                "llm.provider.primary=ollama",
                "llm.provider.ollama.model=test",
                "llm.provider.groq.model=test",
                "llm.provider.groq.api-key=test",
                "resilience4j.circuitbreaker.instances.ollama.sliding-window-size=5",
                "resilience4j.circuitbreaker.instances.ollama.minimum-number-of-calls=5",
                "resilience4j.circuitbreaker.instances.groq.sliding-window-size=5",
                "resilience4j.circuitbreaker.instances.groq.minimum-number-of-calls=5"
        })
class ProviderResilienceTest {

    @SpringBootConfiguration
    @ImportAutoConfiguration({AopAutoConfiguration.class, CircuitBreakerAutoConfiguration.class})
    @Import({RestTemplateConfig.class, OllamaProviderClient.class, GroqProviderClient.class, ChatServiceImpl.class})
    static class TestApp {
    }

    static final FakeProvider OLLAMA = new FakeProvider();
    static final FakeProvider GROQ = new FakeProvider();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        // by path, because src/test/resources/application.yaml hides the real one on the classpath
        yaml.setResources(new FileSystemResource("src/main/resources/application.yaml"));
        yaml.getObject().forEach((key, value) -> {
            String name = key.toString();
            // the read timeout is shortened above to keep the test fast
            if (name.startsWith("resilience4j.") || name.equals("llm.http.connect-timeout")) {
                registry.add(name, () -> value);
            }
        });
        registry.add("llm.provider.ollama.base-url", OLLAMA::url);
        registry.add("llm.provider.groq.base-url", GROQ::url);
    }

    @AfterAll
    static void stopProviders() {
        OLLAMA.stop();
        GROQ.stop();
    }

    @Autowired
    ChatService chatService;

    @Autowired
    CircuitBreakerRegistry breakers;

    @MockitoBean
    CostTrackingClient costTrackingClient;

    @BeforeEach
    void reset() {
        OLLAMA.reset();
        GROQ.reset();
        breakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
    }

    private ChatResponseDTO chat() {
        ChatRequestDTO request = new ChatRequestDTO();
        request.setPrompt("hi");
        return chatService.handleChat(request, "client");
    }

    private CircuitBreaker.State ollamaState() {
        return breakers.circuitBreaker("ollama").getState();
    }

    @Test
    void hungPrimaryTimesOutAndFallsBack() {
        OLLAMA.hang();

        ChatResponseDTO response = assertTimeoutPreemptively(Duration.ofSeconds(5), this::chat);

        assertEquals("groq", response.getProviderUsed());
    }

    @Test
    void repeatedTimeoutsOpenTheBreaker() {
        OLLAMA.hang();

        assertTimeoutPreemptively(Duration.ofSeconds(15), () -> {
            for (int i = 0; i < 5; i++) {
                chat();
            }
        });

        assertEquals(CircuitBreaker.State.OPEN, ollamaState());
    }

    @ParameterizedTest
    @ValueSource(ints = {400, 413, 422})
    void rejectedRequestsDoNotOpenTheBreaker(int status) {
        OLLAMA.respondWith(status);

        for (int i = 0; i < 10; i++) {
            chat();
        }

        assertEquals(CircuitBreaker.State.CLOSED, ollamaState());
        assertEquals(10, OLLAMA.calls());
    }

    @ParameterizedTest
    @ValueSource(ints = {401, 404, 429, 500, 503})
    void providerFailuresOpenTheBreaker(int status) {
        OLLAMA.respondWith(status);

        for (int i = 0; i < 10; i++) {
            assertEquals("groq", chat().getProviderUsed());
        }

        assertEquals(CircuitBreaker.State.OPEN, ollamaState());
        assertEquals(5, OLLAMA.calls(), "an open breaker must stop calling the provider");
    }

    @Test
    void allProvidersFailingThrows() {
        OLLAMA.respondWith(500);
        GROQ.respondWith(500);

        assertThrows(AllProvidersFailedException.class, this::chat);
    }
}
