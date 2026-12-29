package com.ai.gateway_service.service.impl;

import com.ai.gateway_service.client.CostTrackingClient;
import com.ai.gateway_service.client.LlmProviderClient;
import com.ai.gateway_service.client.LlmResponse;
import com.ai.gateway_service.payloads.ChatRequestDTO;
import com.ai.gateway_service.payloads.ChatResponseDTO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Failover order only, with fake providers. Timeouts and breakers are in ProviderResilienceTest. */
class ChatServiceImplTest {

	private final LlmProviderClient ollama = mock(LlmProviderClient.class);
	private final LlmProviderClient groq = mock(LlmProviderClient.class);
	private final Map<String, LlmProviderClient> providers = Map.of("ollama", ollama, "groq", groq);
	private final CostTrackingClient costTracking = mock(CostTrackingClient.class);
	private final ChatServiceImpl service = new ChatServiceImpl(List.of(ollama, groq), costTracking);

	@BeforeEach
	void setUp() {
		providers.forEach((name, provider) -> {
			when(provider.getProviderName()).thenReturn(name);
			when(provider.sendPrompt("hi")).thenReturn(new LlmResponse("hello from " + name, 7));
		});
	}

	private ChatResponseDTO chat(String primary) {
		ReflectionTestUtils.setField(service, "primaryProviderName", primary);
		ChatRequestDTO request = new ChatRequestDTO();
		request.setPrompt("hi");
		return service.handleChat(request, "client");
	}

	@ParameterizedTest
	@ValueSource(strings = {"ollama", "groq"})
	void onlyTheConfiguredPrimaryIsCalledWhenItSucceeds(String primary) {
		ChatResponseDTO response = chat(primary);

		assertThat(response.getProviderUsed()).isEqualTo(primary);
		assertThat(response.getResponse()).isEqualTo("hello from " + primary);
		verify(providers.get(primary.equals("ollama") ? "groq" : "ollama"), never()).sendPrompt("hi");
		verify(costTracking).logUsage("client", primary, 7, "success");
	}

	@Test
	void theOtherProviderIsTriedAfterThePrimaryFails() {
		when(groq.sendPrompt("hi")).thenThrow(new RuntimeException("down"));

		assertThat(chat("groq").getProviderUsed()).isEqualTo("ollama");

		InOrder order = inOrder(groq, ollama);
		order.verify(groq).sendPrompt("hi");
		order.verify(ollama).sendPrompt("hi");
	}
}
