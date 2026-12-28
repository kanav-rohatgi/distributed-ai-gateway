package com.ai.cost_tracking_service;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Uses a real Postgres in a throwaway container. Needs a running Docker daemon. */
@SpringBootTest
class CostTrackingServiceApplicationTests {

	@TestConfiguration(proxyBeanMethods = false)
	static class Database {
		@Bean
		@ServiceConnection
		PostgreSQLContainer postgres() {
			return new PostgreSQLContainer("postgres:18.4");
		}
	}

	@Test
	void contextLoads() {
	}

}
