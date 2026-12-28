package com.ai.gateway_service;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class InputValidationTest extends AbstractGatewayTest {

	@Test
	void chatRejectsMissingBlankAndOversizedPrompts() throws Exception {
		String key = createKey(uniqueName(), 100.0);
		providers.expect(ExpectedCount.never(), requestTo(OLLAMA));
		providers.expect(ExpectedCount.never(), requestTo(GROQ));

		for (String body : List.of(
				"{}",
				"{\"prompt\":null}",
				"{\"prompt\":\"\"}",
				"{\"prompt\":\"   \"}",
				json.writeValueAsString(Map.of("prompt", "a".repeat(10_001))))) {
			HttpResponse<String> response = chat(key, body);
			assertThat(response.statusCode()).as(body.substring(0, Math.min(40, body.length()))).isEqualTo(400);
			assertThat(json.readTree(response.body()).path("error").asString()).isEqualTo("invalid_request");
		}
		providers.verify();
		assertThat(breakers.circuitBreaker("ollama").getMetrics().getNumberOfBufferedCalls()).isZero();
		assertThat(breakers.circuitBreaker("groq").getMetrics().getNumberOfBufferedCalls()).isZero();
	}

	@Test
	void chatAcceptsAPromptAtTheSizeLimit() throws Exception {
		String key = createKey(uniqueName(), 5.0);
		providers.expect(requestTo(OLLAMA)).andRespond(withSuccess(completion(1), MediaType.APPLICATION_JSON));

		assertThat(chat(key, json.writeValueAsString(Map.of("prompt", "a".repeat(10_000)))).statusCode())
				.isEqualTo(200);
		assertThat(breakers.circuitBreaker("ollama").getMetrics().getNumberOfBufferedCalls()).isEqualTo(1);
	}

	@Test
	void keyCreationRejectsInvalidRequests() throws Exception {
		for (String body : List.of(
				"{}",
				"{\"clientName\":\"  \"}",
				json.writeValueAsString(Map.of("clientName", "a".repeat(101))),
				json.writeValueAsString(Map.of("clientName", uniqueName(), "rateLimitCapacity", 0)),
				json.writeValueAsString(Map.of("clientName", uniqueName(), "rateLimitCapacity", -3)))) {
			assertThat(post("/admin/keys", null, body).statusCode()).as(body).isEqualTo(400);
		}
	}
}
