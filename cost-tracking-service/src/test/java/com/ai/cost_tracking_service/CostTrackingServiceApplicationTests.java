package com.ai.cost_tracking_service;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;

@SpringBootTest
@Import(TestInfrastructure.class)
class CostTrackingServiceApplicationTests {

	@Test
	void contextLoads() {
	}

}
