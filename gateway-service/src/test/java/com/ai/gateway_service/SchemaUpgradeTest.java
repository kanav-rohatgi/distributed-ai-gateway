package com.ai.gateway_service;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.postgresql.PostgreSQLContainer;

import static org.assertj.core.api.Assertions.assertThat;

/** Starts the gateway with ddl-auto=update against a database from an earlier version. */
@SpringBootTest(properties = "spring.jpa.hibernate.ddl-auto=update")
@Import(SchemaUpgradeTest.ExistingDatabase.class)
class SchemaUpgradeTest {

	@TestConfiguration(proxyBeanMethods = false)
	static class ExistingDatabase {
		@Bean
		@ServiceConnection
		PostgreSQLContainer postgres() {
			return new PostgreSQLContainer("postgres:18.4")
					.withInitScript("schema-before-unique-client-name.sql");
		}
	}

	@Autowired
	JdbcTemplate jdbc;

	@Test
	void addsTheUniqueConstraintOnClientName() {
		assertThat(jdbc.queryForList(
				"select pg_get_constraintdef(oid) from pg_constraint where conrelid = 'api_keys'::regclass",
				String.class))
				.contains("UNIQUE (client_name)");
	}
}
