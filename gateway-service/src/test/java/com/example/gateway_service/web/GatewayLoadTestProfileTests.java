package com.example.gateway_service.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.example.gateway_service.support.GatewayClient;
import com.example.gateway_service.support.StubService;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "spring.profiles.include=gateway-load-test", "eureka.client.enabled=false",
				"gateway.rate-limit.sensitive.requests=1", "gateway.rate-limit.general.requests=1",
				"gateway.limits.max-body-size=16B" })
class GatewayLoadTestProfileTests {

	static final StubService IDENTITY = StubService.start("identity-service");

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) {
		registry.add("spring.cloud.discovery.client.simple.instances.identity-service[0].uri", IDENTITY::uri);
	}

	@AfterAll
	static void stopStub() {
		IDENTITY.close();
	}

	@Test
	void bothTiersPassWithoutBypassingAuthenticationOrBodyLimits(@LocalServerPort int port) {
		GatewayClient client = new GatewayClient(port);
		String login = "/api/v1/identity/auth/login";
		for (int i = 0; i < 3; i++) {
			assertThat(client.get("/api/v1/identity/sellers").statusCode()).isEqualTo(200);
			assertThat(client.send("POST", login, "{}", "Content-Type", "application/json").statusCode()).isEqualTo(200);
		}
		assertThat(client.get("/api/v1/cart").statusCode()).isEqualTo(401);
		assertThat(client.send("POST", login, "x".repeat(17), "Content-Type", "application/json").statusCode()).isEqualTo(413);
	}

}
