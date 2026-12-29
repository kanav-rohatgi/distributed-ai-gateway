package com.ai.gateway_service;

import com.ai.gateway_service.repository.RateLimiterRedisRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/** Other tests turn refilling off; this one gives back one token every two seconds. */
@SpringBootTest(properties = "ratelimit.refill-rate-per-second=0.5")
@Import(TestInfrastructure.class)
class RateLimitRefillTest {

	@Autowired
	RateLimiterRedisRepository limiter;

	@Test
	void anEmptyBucketRefillsOverTime() throws Exception {
		// The first call also loads the script, so that slow start is kept out of the timing
		limiter.tryConsume("warm-up", 1);

		assertThat(limiter.tryConsume("refill", 1)).isTrue();
		assertThat(limiter.tryConsume("refill", 1)).isFalse();

		long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		boolean allowed = false;
		while (!allowed && System.nanoTime() < deadline) {
			Thread.sleep(200);
			allowed = limiter.tryConsume("refill", 1);
		}
		assertThat(allowed).as("a token came back within 10 seconds").isTrue();
	}
}
