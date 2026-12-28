package com.ai.gateway_service;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class AsyncUsageLoggingTest extends AbstractGatewayTest {

	@Test
	void chatDoesNotWaitForUsageLogging() throws Exception {
		String name = uniqueName();
		String key = createKey(name, 5.0);
		providers.expect(requestTo(OLLAMA)).andRespond(withSuccess(completion(1), MediaType.APPLICATION_JSON));

		CountDownLatch release = new CountDownLatch(1);
		CountDownLatch logged = new CountDownLatch(1);
		doAnswer(invocation -> {
			HttpEntity<?> entity = invocation.getArgument(1);
			if (name.equals(((Map<?, ?>) entity.getBody()).get("clientId"))) {
				release.await(10, TimeUnit.SECONDS);
				logged.countDown();
			}
			return ResponseEntity.status(HttpStatus.OK).build();
		}).when(costTrackingRestTemplate).postForEntity(anyString(), any(), eq(Void.class));

		try {
			long start = System.nanoTime();
			assertThat(chat(key, "{\"prompt\":\"hi\"}").statusCode()).isEqualTo(200);
			assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
			assertThat(logged.getCount()).as("usage logging still running").isEqualTo(1);
		} finally {
			release.countDown();
		}
		assertThat(logged.await(5, TimeUnit.SECONDS)).isTrue();
	}
}
