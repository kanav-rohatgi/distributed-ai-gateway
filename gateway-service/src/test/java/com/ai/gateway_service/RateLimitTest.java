package com.ai.gateway_service;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class RateLimitTest extends AbstractGatewayTest {

	@Test
	void eachKeyIsLimitedToItsOwnCapacity() throws Exception {
		providers.expect(ExpectedCount.manyTimes(), requestTo(OLLAMA))
				.andRespond(withSuccess(completion(1), MediaType.APPLICATION_JSON));

		assertThat(statuses(createKey(uniqueName(), 2.0), 3)).containsExactly(200, 200, 429);
		assertThat(statuses(createKey(uniqueName(), 8.0), 9))
				.containsExactly(200, 200, 200, 200, 200, 200, 200, 200, 429);
	}

	@Test
	void keyWithoutACapacityGetsTheConfiguredDefault() throws Exception {
		providers.expect(ExpectedCount.manyTimes(), requestTo(OLLAMA))
				.andRespond(withSuccess(completion(1), MediaType.APPLICATION_JSON));

		assertThat(statuses(createKey(uniqueName(), null), 6))
				.containsExactly(200, 200, 200, 200, 200, 429);
	}
}
