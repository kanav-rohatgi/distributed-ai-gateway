package com.ai.gateway_service;

import com.ai.gateway_service.model.ApiKey;
import com.ai.gateway_service.repository.ApiKeyRepository;
import com.ai.gateway_service.util.ApiKeyHasher;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;

import java.net.http.HttpResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class ApiKeyAuthTest extends AbstractGatewayTest {

	@Autowired
	ApiKeyRepository apiKeys;

	@Autowired
	ApiKeyHasher hasher;

	@Test
	void unknownKeyIsRejected() throws Exception {
		assertInvalidKey(chat("sk-does-not-exist", "{\"prompt\":\"hi\"}"));
	}

	@Test
	void keyStopsWorkingOnceItIsDisabled() throws Exception {
		providers.expect(requestTo(OLLAMA)).andRespond(withSuccess(completion(1), MediaType.APPLICATION_JSON));
		String key = createKey(uniqueName(), 5.0);
		assertThat(chat(key, "{\"prompt\":\"hi\"}").statusCode()).isEqualTo(200);

		ApiKey stored = apiKeys.findByHashedKeyAndActiveTrue(hasher.hash(key)).orElseThrow();
		stored.setActive(false);
		apiKeys.save(stored);

		assertInvalidKey(chat(key, "{\"prompt\":\"hi\"}"));
	}

	private void assertInvalidKey(HttpResponse<String> response) {
		assertThat(response.statusCode()).isEqualTo(401);
		assertThat(json.readTree(response.body()).path("error").asString()).isEqualTo("invalid_api_key");
	}
}
