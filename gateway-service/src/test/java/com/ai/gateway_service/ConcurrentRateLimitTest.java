package com.ai.gateway_service;

import org.junit.jupiter.api.RepeatedTest;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

/** The reason the limiter is a Lua script: requests that arrive together must not share a token. */
class ConcurrentRateLimitTest extends AbstractGatewayTest {

	private static final int REQUESTS = 30;
	private static final int CAPACITY = 5;

	// Repeated, because a race does not show up on every run
	@RepeatedTest(5)
	void simultaneousRequestsCannotExceedTheCapacity() throws Exception {
		providers.expect(ExpectedCount.manyTimes(), requestTo(OLLAMA))
				.andRespond(withSuccess(completion(1), MediaType.APPLICATION_JSON));
		String key = createKey(uniqueName(), (double) CAPACITY);

		ExecutorService pool = Executors.newFixedThreadPool(REQUESTS);
		List<Integer> statuses = new ArrayList<>();
		try {
			CountDownLatch ready = new CountDownLatch(REQUESTS);
			CountDownLatch start = new CountDownLatch(1);
			List<Future<Integer>> responses = new ArrayList<>();
			for (int i = 0; i < REQUESTS; i++) {
				responses.add(pool.submit(() -> {
					ready.countDown();
					start.await();
					return chat(key, "{\"prompt\":\"hi\"}").statusCode();
				}));
			}
			assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue();
			start.countDown();
			for (Future<Integer> response : responses) {
				statuses.add(response.get(30, TimeUnit.SECONDS));
			}
		} finally {
			pool.shutdownNow();
		}

		assertThat(Collections.frequency(statuses, 200)).isEqualTo(CAPACITY);
		assertThat(Collections.frequency(statuses, 429)).isEqualTo(REQUESTS - CAPACITY);
	}
}
