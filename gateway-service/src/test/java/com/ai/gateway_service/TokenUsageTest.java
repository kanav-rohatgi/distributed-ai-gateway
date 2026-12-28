package com.ai.gateway_service;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class TokenUsageTest extends AbstractGatewayTest {

	@Test
	void logsTheTokenCountReportedByOllama() throws Exception {
		String name = uniqueName();
		providers.expect(requestTo(OLLAMA)).andRespond(withSuccess(completion(42), MediaType.APPLICATION_JSON));

		chat(createKey(name, 5.0), "{\"prompt\":\"hi\"}");

		assertThat(loggedUsage(name)).containsEntry("tokensEstimate", 42)
				.containsEntry("provider", "ollama").containsEntry("status", "success");
	}

	@Test
	void logsTheTokenCountReportedByGroqAfterFailover() throws Exception {
		String name = uniqueName();
		providers.expect(requestTo(OLLAMA)).andRespond(withServerError());
		providers.expect(requestTo(GROQ)).andRespond(withSuccess(completion(17), MediaType.APPLICATION_JSON));

		chat(createKey(name, 5.0), "{\"prompt\":\"hi\"}");

		assertThat(loggedUsage(name)).containsEntry("tokensEstimate", 17).containsEntry("provider", "groq");
	}

	@Test
	void logsAnUnknownTokenCountAsNullWhenTheProviderReportsNone() throws Exception {
		String name = uniqueName();
		providers.expect(requestTo(OLLAMA)).andRespond(withSuccess(
				"{\"choices\":[{\"message\":{\"content\":\"hello\"}}]}", MediaType.APPLICATION_JSON));

		assertThat(chat(createKey(name, 5.0), "{\"prompt\":\"hi\"}").statusCode()).isEqualTo(200);

		assertThat(loggedUsage(name)).containsEntry("tokensEstimate", null).containsEntry("status", "success");
	}

	@Test
	void logsAFailedRequestWithoutATokenCount() throws Exception {
		String name = uniqueName();
		providers.expect(requestTo(OLLAMA)).andRespond(withServerError());
		providers.expect(requestTo(GROQ)).andRespond(withServerError());

		chat(createKey(name, 5.0), "{\"prompt\":\"hi\"}");

		assertThat(loggedUsage(name)).containsEntry("tokensEstimate", null)
				.containsEntry("provider", "none").containsEntry("status", "failed");
	}
}
