package com.example.gateway_service.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.http.HttpResponse;
import java.util.List;

import com.example.gateway_service.support.GatewayClient;
import com.example.gateway_service.support.StubService;
import com.example.gateway_service.support.TestTokens;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Gateway + real HTTP downstream; the local test client simulates ALB append semantics, not AWS itself. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
		"eureka.client.enabled=false", "gateway.alb.enabled=true", "server.forward-headers-strategy=none",
		"gateway.alb.trusted-cidrs=127.0.0.0/8", "gateway.alb.public-origin=https://api.example.test",
		"gateway.cors.allowed-origins=https://shop.example.test",
		"gateway.rate-limit.general.requests=3", "gateway.rate-limit.general.window=1h",
		"gateway.rate-limit.sensitive.requests=2", "gateway.rate-limit.sensitive.window=1h" })
@ExtendWith(OutputCaptureExtension.class)
class AlbProxyTests {

	static final StubService IDENTITY = StubService.start("identity-service");
	static final StubService JWKS = TestTokens.startJwks(TestTokens.KEY);
	static final String PUBLIC = "/api/v1/identity/sellers";

	@LocalServerPort
	int port;

	@Autowired
	RateLimitFilter limits;

	GatewayClient client;

	@DynamicPropertySource
	static void properties(DynamicPropertyRegistry registry) {
		registry.add("spring.cloud.discovery.client.simple.instances.identity-service[0].uri", IDENTITY::uri);
		registry.add("gateway.jwt.jwk-set-uri", () -> TestTokens.jwksUri(JWKS));
	}

	@AfterAll
	static void closeStubs() {
		IDENTITY.close();
		JWKS.close();
	}

	@BeforeEach
	void reset() {
		client = new GatewayClient(port);
		limits.clear();
		IDENTITY.reset();
	}

	@Test
	void forgedHeadersCannotOverrideTheAlbsFinalClientOrHttpsOrigin(CapturedOutput output) {
		String cookie = "refresh_token=fixture; Path=/; HttpOnly; Secure; SameSite=None";
		IDENTITY.reply(StubService.Reply.json(200, "{}").withHeader("Set-Cookie", cookie));
		HttpResponse<String> response = client.get(PUBLIC + "?name=a%2Bb", "X-Forwarded-For",
				"untrusted-name.invalid, 203.0.113.1, 198.51.100.25", "Forwarded", "for=203.0.113.2;proto=http;host=evil.test",
				"X-Forwarded-Host", "evil.test", "X-Forwarded-Port", "1234", "X-Forwarded-Proto", "http",
				"X-Forwarded-Prefix", "/evil", "X-User-Id", "admin", "X-Service-Token", "forged",
				"Cookie", "refresh_token=fixture", "Origin", "https://shop.example.test", "X-Request-Id", "alb-normalized");

		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.headers().firstValue("Access-Control-Allow-Origin")).hasValue("https://shop.example.test");
		assertThat(response.headers().firstValue("Access-Control-Allow-Credentials")).hasValue("true");
		assertThat(response.headers().allValues("Set-Cookie")).contains(cookie);
		StubService.Received received = IDENTITY.last();
		assertThat(received.target()).isEqualTo("/api/v1/identity/sellers?name=a%2Bb");
		assertThat(received.header("X-Forwarded-For")).isEqualTo("198.51.100.25");
		assertThat(received.header("X-Forwarded-Proto")).isEqualTo("https");
		assertThat(received.header("X-Forwarded-Host")).isEqualTo("api.example.test");
		assertThat(received.header("X-Forwarded-Port")).isEqualTo("443");
		assertThat(received.header("Forwarded")).isNull();
		assertThat(received.header("X-Forwarded-Prefix")).isNull();
		assertThat(received.header("X-User-Id")).isNull();
		assertThat(received.header("X-Service-Token")).isNull();
		assertThat(received.header("Cookie")).isEqualTo("refresh_token=fixture");
		assertThat(output.getOut().lines().filter(line -> line.contains("requestId=alb-normalized")))
				.anyMatch(line -> line.contains("client=198.51.100.25"));
	}

	@Test
	void repeatedXffHeaderFieldsUseOnlyTheFinalFieldAndLiteral() {
		HttpResponse<String> response = client.get(PUBLIC, "X-Forwarded-For", "203.0.113.1",
				"X-Forwarded-For", "malformed-prefix, 198.51.100.26");
		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(IDENTITY.last().header("X-Forwarded-For")).isEqualTo("198.51.100.26");
	}

	@Test
	void rateLimitsUseTheFinalClientRatherThanTheForgedPrefixOrSharedAlbPeer() {
		for (int i = 0; i < 3; i++) {
			assertThat(client.get(PUBLIC, "X-Forwarded-For", "203.0.113." + i + ", 198.51.100.30").statusCode())
					.isEqualTo(200);
		}
		assertThat(client.get(PUBLIC, "X-Forwarded-For", "another-forged-prefix, 198.51.100.30").statusCode())
				.isEqualTo(429);
		assertThat(client.get(PUBLIC, "X-Forwarded-For", "198.51.100.31").statusCode()).isEqualTo(200);
		assertThat(IDENTITY.received()).hasSize(4);
	}

	@Test
	void equivalentIpv6SpellingsShareTheSameRateLimit() {
		for (String literal : List.of("2001:db8::abcd", "2001:0db8:0:0:0:0:0:abcd", "2001:db8:0:0::abcd")) {
			assertThat(client.get(PUBLIC, "X-Forwarded-For", literal).statusCode()).isEqualTo(200);
			assertThat(IDENTITY.last().header("X-Forwarded-For")).isEqualTo("2001:db8:0:0:0:0:0:abcd");
		}
		assertThat(client.get(PUBLIC, "X-Forwarded-For", "2001:db8::abcd").statusCode()).isEqualTo(429);
	}

	@ParameterizedTest
	@ValueSource(strings = { "", "unknown", "client.example.test", "198.51.100.2:1234", "[2001:db8::1]",
			"[2001:db8::1]:1234", "fe80::1%eth0", "999.1.2.3", "198.51.100.2, ", "\"198.51.100.2\"" })
	void invalidFinalXffIsRejectedWithoutCallingADownstream(String xff) {
		HttpResponse<String> response = client.get(PUBLIC, "X-Forwarded-For", xff, "X-Request-Id", "alb-reject");
		assertThat(response.statusCode()).isEqualTo(400);
		assertThat(response.body()).contains("VALIDATION_ERROR");
		assertThat(response.headers().firstValue("X-Request-Id")).hasValue("alb-reject");
		assertThat(IDENTITY.received()).isEmpty();
	}

	@Test
	void rejectedMetadataIsLoggedWithoutEchoingTheRawForwardedValue(CapturedOutput output) {
		HttpResponse<String> response = client.get(PUBLIC, "X-Forwarded-For", "secret-value-not-an-ip",
				"X-Request-Id", "alb-logging-rejection");
		assertThat(response.statusCode()).isEqualTo(400);
		assertThat(output.getOut().lines().filter(line -> line.contains("requestId=alb-logging-rejection")))
				.anyMatch(line -> line.contains("400") && line.contains("client=127.0.0.1"));
		assertThat(output.getAll()).doesNotContain("secret-value-not-an-ip");
	}

	@Test
	void missingXffIsRejectedBeforeCorsAndAuthentication() {
		HttpResponse<String> response = client.withToken("invalid").get("/api/v1/identity/users/me",
				"Origin", "https://evil.test", "Forwarded", "for=198.51.100.2");
		assertThat(response.statusCode()).isEqualTo(400);
		assertThat(response.body()).contains("VALIDATION_ERROR");
		assertThat(IDENTITY.received()).isEmpty();
	}

	@Test
	void normalizedRequestStillRequiresAuthentication() {
		assertThat(client.get("/api/v1/identity/users/me", "X-Forwarded-For", "198.51.100.2").statusCode()).isEqualTo(401);
		assertThat(client.withToken(TestTokens.valid()).get("/api/v1/identity/users/me",
				"X-Forwarded-For", "198.51.100.2").statusCode()).isEqualTo(200);
	}

	@Test
	void corsRejectsOtherOriginsAndAllowsCredentialedPreflight() {
		HttpResponse<String> forbidden = client.get(PUBLIC, "X-Forwarded-For", "198.51.100.2", "Origin", "https://evil.test");
		assertThat(forbidden.statusCode()).isEqualTo(403);
		assertThat(forbidden.headers().firstValue("Access-Control-Allow-Origin")).isEmpty();
		HttpResponse<String> allowed = client.send("OPTIONS", PUBLIC, null, "X-Forwarded-For", "198.51.100.2",
				"Origin", "https://shop.example.test", "Access-Control-Request-Method", "GET");
		assertThat(allowed.statusCode()).isEqualTo(200);
		assertThat(allowed.headers().firstValue("Access-Control-Allow-Credentials")).hasValue("true");
		assertThat(IDENTITY.received()).isEmpty();
	}

	@Test
	void privateHealthNeedsNoXffButDoesNotExemptApiRequestsOrConsumeTheirRateLimit() {
		for (int i = 0; i < 5; i++) {
			assertThat(client.get("/actuator/health").statusCode()).isEqualTo(200);
		}
		assertThat(client.get(PUBLIC).statusCode()).isEqualTo(400);
		assertThat(client.get(PUBLIC, "X-Forwarded-For", "198.51.100.2").statusCode()).isEqualTo(200);
	}

	@ParameterizedTest
	@ValueSource(strings = { "/internal/v1/identity/users/u1/contact", "/__sim/state" })
	void normalizedRequestsDoNotOpenInternalOrSimulatorPaths(String path) {
		assertThat(client.get(path, "X-Forwarded-For", "198.51.100.2").statusCode()).isEqualTo(404);
		assertThat(IDENTITY.received()).isEmpty();
	}

	@Test
	void sensitivePostRequestsKeepTheirBodyAndUseIndependentRealClientLimits() {
		String body = "{\"email\":\"fixture@example.test\"}";
		String path = "/api/v1/identity/auth/login";
		for (int i = 0; i < 2; i++) {
			assertThat(client.send("POST", path, body, "Content-Type", "application/json",
					"X-Forwarded-For", "forged-" + i + ", 198.51.100.80").statusCode()).isEqualTo(200);
			assertThat(IDENTITY.last().method()).isEqualTo("POST");
			assertThat(IDENTITY.last().body()).isEqualTo(body);
		}
		HttpResponse<String> limited = client.send("POST", path, body, "Content-Type", "application/json",
				"X-Forwarded-For", "different-forgery, 198.51.100.80");
		assertThat(limited.statusCode()).isEqualTo(429);
		assertThat(Long.parseLong(limited.headers().firstValue("Retry-After").orElseThrow())).isPositive();
		assertThat(client.send("POST", path, body, "Content-Type", "application/json",
				"X-Forwarded-For", "198.51.100.81").statusCode()).isEqualTo(200);
	}

}
