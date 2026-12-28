package com.ai.gateway_service;

import org.junit.jupiter.api.Test;
import java.net.http.HttpResponse;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class ClientUniquenessTest extends AbstractGatewayTest {

	@Test
	void secondKeyForTheSameClientNameIsRejectedWith409() throws Exception {
		String name = uniqueName();
		createKey(name, 5.0);

		HttpResponse<String> response = post("/admin/keys", null,
				json.writeValueAsString(Map.of("clientName", name)));

		assertThat(response.statusCode()).isEqualTo(409);
		assertThat(json.readTree(response.body()).path("error").asString()).isEqualTo("client_already_exists");
	}
}
