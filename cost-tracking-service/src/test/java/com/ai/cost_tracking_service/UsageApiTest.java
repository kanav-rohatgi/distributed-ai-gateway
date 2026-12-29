package com.ai.cost_tracking_service;

import com.ai.cost_tracking_service.model.UsageLog;
import com.ai.cost_tracking_service.repository.UsageLogRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Calls the running service over HTTP, with a real Postgres behind it. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@Import(TestInfrastructure.class)
class UsageApiTest {

	@LocalServerPort
	int port;

	@Autowired
	UsageLogRepository usageLogs;

	private final HttpClient http = HttpClient.newHttpClient();
	private final JsonMapper json = JsonMapper.shared();
	private final String client = "client-" + UUID.randomUUID();

	@Test
	void summaryCountsRequestsAndListsEachProviderOnce() throws Exception {
		log(client, "ollama", 10);
		log(client, "ollama", 20);
		log(client, "groq", 30);

		JsonNode summary = summary(client);

		assertThat(summary.path("clientId").asString()).isEqualTo(client);
		assertThat(summary.path("totalRequests").asInt()).isEqualTo(3);
		assertThat(providers(summary)).containsExactlyInAnyOrder("ollama", "groq");
	}

	@Test
	void clientWithoutUsageGetsAnEmptySummary() throws Exception {
		JsonNode summary = summary(client);

		assertThat(summary.path("totalRequests").asInt(-1)).isZero();
		assertThat(providers(summary)).isEmpty();
	}

	@Test
	void summaryLeavesOutOtherClients() throws Exception {
		log(client, "ollama", 10);
		log("other-" + client, "groq", 10);

		JsonNode summary = summary(client);

		assertThat(summary.path("totalRequests").asInt()).isEqualTo(1);
		assertThat(providers(summary)).containsExactly("ollama");
	}

	@Test
	void storesTheTokenCountAndKeepsAnUnknownOneAsNull() throws Exception {
		log(client, "ollama", 42);
		// the gateway sends null when the provider reported no usage
		log(client, "groq", null);

		assertThat(usageLogs.findByClientId(client)).extracting(UsageLog::getTokensEstimate)
				.containsExactlyInAnyOrder(42, null);
	}

	private void log(String clientId, String provider, Integer tokens) throws Exception {
		Map<String, Object> body = new HashMap<>();
		body.put("clientId", clientId);
		body.put("provider", provider);
		body.put("tokensEstimate", tokens);
		body.put("status", "success");
		HttpResponse<String> response = send(request("/internal/usage")
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body))));
		assertThat(response.statusCode()).isEqualTo(200);
	}

	private JsonNode summary(String clientId) throws Exception {
		HttpResponse<String> response = send(request("/usage/" + clientId).GET());
		assertThat(response.statusCode()).isEqualTo(200);
		return json.readTree(response.body());
	}

	private List<String> providers(JsonNode summary) {
		return summary.path("providersUsed").valueStream().map(JsonNode::asString).toList();
	}

	private HttpRequest.Builder request(String path) {
		return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).timeout(Duration.ofSeconds(30));
	}

	private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
		return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
	}
}
