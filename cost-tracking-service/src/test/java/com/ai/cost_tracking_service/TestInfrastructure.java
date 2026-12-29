package com.ai.cost_tracking_service;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Real Postgres (same version as docker-compose.yml) in a throwaway container. Needs a running Docker daemon. */
@TestConfiguration(proxyBeanMethods = false)
class TestInfrastructure {

	@Bean
	@ServiceConnection
	PostgreSQLContainer postgres() {
		return new PostgreSQLContainer("postgres:18.4");
	}
}
