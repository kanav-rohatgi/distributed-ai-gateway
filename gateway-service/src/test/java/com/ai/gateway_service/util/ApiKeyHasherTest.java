package com.ai.gateway_service.util;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class ApiKeyHasherTest {

	private final ApiKeyHasher hasher = new ApiKeyHasher();

	@Test
	void sameKeyAlwaysGivesTheSameHash() {
		// a known SHA-256 value: changing the algorithm would lock out every existing key
		assertThat(hasher.hash("sk-test")).isEqualTo(new ApiKeyHasher().hash("sk-test"))
				.isEqualTo("86vypsxPAJh3Q9tfVEujRbSJmuMfMm2O6cSBbeFTyeA=");
	}

	@Test
	void differentKeysGiveDifferentHashesThatDoNotContainTheKey() {
		assertThat(hasher.hash("sk-one")).isNotEqualTo(hasher.hash("sk-two")).doesNotContain("sk-one");
	}
}
