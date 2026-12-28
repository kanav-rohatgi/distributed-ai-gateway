package com.ai.gateway_service;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest
@Import(TestInfrastructure.class)
class GatewayServiceApplicationTests {

	@Test
	void contextLoads() {
	}

}
