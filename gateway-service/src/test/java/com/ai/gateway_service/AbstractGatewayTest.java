package com.ai.gateway_service;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpEntity;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * Calls the running gateway over HTTP. Postgres and Redis are real; the LLM providers
 * and the cost tracking service are faked at the RestTemplate.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestInfrastructure.class)
abstract class AbstractGatewayTest {

	static final String OLLAMA = "http://ollama.test/v1/chat/completions";
	static final String GROQ = "http://groq.test/v1/chat/completions";
	static final String USAGE_URL = "http://cost-tracking-service/internal/usage";

	@Value("${admin.secret}")
	String adminSecret;

	@LocalServerPort
	int port;

	@Autowired
	@Qualifier("restTemplate")
	RestTemplate providerRestTemplate;

	@MockitoBean(name = "loadBalancedRestTemplate")
	RestTemplate costTrackingRestTemplate;

	@Autowired
	CircuitBreakerRegistry breakers;

	protected final HttpClient http = HttpClient.newHttpClient();
	protected final JsonMapper json = JsonMapper.shared();
	protected MockRestServiceServer providers;

	@BeforeEach
	void resetFakes() {
		providers = MockRestServiceServer.bindTo(providerRestTemplate).ignoreExpectOrder(true).build();
		breakers.getAllCircuitBreakers().forEach(CircuitBreaker::reset);
	}


	protected static String uniqueName() {
		return "client-" + UUID.randomUUID();
	}

	protected static String completion(int totalTokens) {
		return """
				{"choices":[{"message":{"role":"assistant","content":"hello"}}],
				 "usage":{"prompt_tokens":1,"completion_tokens":%d,"total_tokens":%d}}
				""".formatted(totalTokens - 1, totalTokens);
	}

	/** The body the gateway sent to the cost tracking service for this client. */
	protected Map<String, Object> loggedUsage(String clientName) {
		@SuppressWarnings("unchecked")
		org.mockito.ArgumentCaptor<HttpEntity<Map<String, Object>>> captor =
				org.mockito.ArgumentCaptor.forClass(HttpEntity.class);
		verify(costTrackingRestTemplate, timeout(5000))
				.postForEntity(eq(USAGE_URL), captor.capture(), eq(Void.class));
		Map<String, Object> body = captor.getValue().getBody();
		assertThat(body).containsEntry("clientId", clientName);
		return body;
	}

	protected String createKey(String clientName, Double capacity) throws Exception {
		Map<String, Object> body = new java.util.HashMap<>(Map.of("clientName", clientName));
		if (capacity != null) {
			body.put("rateLimitCapacity", capacity);
		}
		HttpResponse<String> response = post("/admin/keys", null, json.writeValueAsString(body));
		assertThat(response.statusCode()).isEqualTo(200);
		JsonNode node = json.readTree(response.body());
		return node.path("apiKey").asString();
	}

	protected List<Integer> statuses(String key, int requests) throws Exception {
		List<Integer> statuses = new ArrayList<>();
		for (int i = 0; i < requests; i++) {
			statuses.add(chat(key, "{\"prompt\":\"hi\"}").statusCode());
		}
		return statuses;
	}

	protected HttpResponse<String> chat(String key, String body) throws Exception {
		return post("/v1/chat", key, body);
	}

	protected HttpResponse<String> post(String path, String key, String body) throws Exception {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
				.header("Content-Type", "application/json")
				.timeout(Duration.ofSeconds(30))
				.POST(HttpRequest.BodyPublishers.ofString(body));
		if (path.startsWith("/admin")) {
			request.header("X-Admin-Secret", adminSecret);
		}
		if (key != null) {
			request.header("Authorization", "Bearer " + key);
		}
		return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
	}
}
