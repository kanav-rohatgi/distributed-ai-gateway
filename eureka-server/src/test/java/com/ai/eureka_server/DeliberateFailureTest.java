package com.ai.eureka_server;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.fail;

/** Temporary: proves that CI goes red. Reverted in the next commit. */
class DeliberateFailureTest {

	@Test
	void failsOnPurpose() {
		fail("CI should report this");
	}
}
