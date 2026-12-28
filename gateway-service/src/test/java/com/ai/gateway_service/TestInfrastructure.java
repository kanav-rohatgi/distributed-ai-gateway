package com.ai.gateway_service;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Real Postgres and Redis (same versions as docker-compose.yml) in throwaway containers. Needs a running Docker daemon. */
@TestConfiguration(proxyBeanMethods = false)
class TestInfrastructure {

	@Bean
	@ServiceConnection
	PostgreSQLContainer postgres() {
		return new PostgreSQLContainer("postgres:18.4");
	}

	@Bean
	@ServiceConnection(name = "redis")
	GenericContainer<?> redis() {
		return new GenericContainer<>("redis:8.10.0").withExposedPorts(6379);
	}
}
