package com.example.gateway_service.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import com.example.gateway_service.error.ErrorCode;
import com.example.gateway_service.error.ErrorWriter;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;

import reactor.core.publisher.Mono;

class AlbProxyFilterTests {

	static final URI ORIGIN = URI.create("https://api.example.test");
	ErrorWriter errors;

	@BeforeEach
	void errorResponseFixture() {
		errors = mock(ErrorWriter.class);
		doAnswer(invocation -> {
			MockServerWebExchange exchange = invocation.getArgument(0);
			ErrorCode code = invocation.getArgument(1);
			exchange.getResponse().setStatusCode(code.status());
			return Mono.empty();
		}).when(errors).write(any(), any(ErrorCode.class));
		doAnswer(invocation -> {
			MockServerWebExchange exchange = invocation.getArgument(0);
			ErrorCode code = invocation.getArgument(1);
			exchange.getResponse().setStatusCode(code.status());
			return Mono.empty();
		}).when(errors).write(any(), any(ErrorCode.class), anyString());
	}

	@Test
	void anUntrustedSocketPeerCannotSupplyEvenAValidClientLiteral() {
		var exchange = exchange("192.0.2.1", "/api/v1/identity/sellers", "198.51.100.2");
		assertThat(apply(filter("10.42.1.0/24", "10.42.2.0/24"), exchange)).isNull();
		assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
	}

	@ParameterizedTest
	@ValueSource(strings = { "10.42.1.10", "10.42.2.254" })
	void bothConfiguredAlbSubnetsCanForward(String peer) {
		var request = apply(filter("10.42.1.0/24", "10.42.2.0/24"),
				exchange(peer, "/api/v1/identity/sellers", "198.51.100.2"));
		assertThat(request.getRemoteAddress().getAddress().getHostAddress()).isEqualTo("198.51.100.2");
		assertThat(request.getURI()).isEqualTo(URI.create("https://api.example.test:443/api/v1/identity/sellers"));
	}

	@Test
	void ipv6SubnetMatchesAtANonByteBoundaryWithoutTrustingAnAdjacentSubnet() {
		var filter = filter("2001:db8::/65");
		assertThat(apply(filter, exchange("2001:db8::10", "/api/v1/identity/sellers", "2001:db8:1::2")))
				.isNotNull();
		var outside = exchange("2001:db8:0:0:8000::1", "/api/v1/identity/sellers", "198.51.100.2");
		assertThat(apply(filter, outside)).isNull();
		assertThat(outside.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
	}

	@Test
	void rawHostAndForwardedHostCannotChangeTheNormalizedOrigin() {
		var raw = MockServerHttpRequest.get("http://evil.example:8081/api/v1/identity/sellers?a=b")
				.remoteAddress(new InetSocketAddress("10.42.1.10", 1234)).header("Host", "evil.example")
				.header("X-Forwarded-For", "198.51.100.2").header("Forwarded", "host=evil.example;proto=http")
				.header("X-Forwarded-Host", "evil.example").header("X-Forwarded-Proto", "http").build();
		var normalized = apply(filter("10.42.1.0/24"), MockServerWebExchange.from(raw));
		assertThat(normalized.getURI()).isEqualTo(URI.create("https://api.example.test:443/api/v1/identity/sellers?a=b"));
		assertThat(normalized.getHeaders().getFirst("Host")).isEqualTo("api.example.test");
		assertThat(normalized.getHeaders().headerNames()).noneMatch(name -> name.equalsIgnoreCase("Forwarded")
				|| name.toLowerCase(java.util.Locale.ROOT).startsWith("x-forwarded-"));
	}

	@Test
	void loopbackHealthExceptionDoesNotTrustLoopbackForApiTraffic() {
		var filter = filter("10.42.1.0/24");
		assertThat(apply(filter, exchange("127.0.0.1", "/actuator/health", null))).isNotNull();
		var api = exchange("127.0.0.1", "/api/v1/identity/sellers", "198.51.100.2");
		assertThat(apply(filter, api)).isNull();
		assertThat(api.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
	}

	@ParameterizedTest
	@ValueSource(strings = { "GET", "HEAD" })
	void exactPrivateSocketHealthProbeDoesNotTrustTheHostForApiTraffic(String method) {
		var local = new InetSocketAddress("10.42.3.10", 8081);
		var peer = new InetSocketAddress("10.42.3.10", 43210);
		var filter = filter("10.42.1.0/24", "10.42.2.0/24");
		var health = MockServerWebExchange.from(MockServerHttpRequest
				.method(org.springframework.http.HttpMethod.valueOf(method), "http://10.42.3.10:8081/actuator/health")
				.localAddress(local).remoteAddress(peer).header("X-Forwarded-For", "forged").build());
		var forwarded = apply(filter, health);
		assertThat(forwarded).isNotNull();
		assertThat(forwarded.getHeaders().getFirst("X-Forwarded-For")).isNull();
		var readiness = MockServerWebExchange.from(MockServerHttpRequest
				.get("http://10.42.3.10:8081/actuator/health/readiness")
				.localAddress(local).remoteAddress(peer).header("X-Forwarded-For", "forged").build());
		var forwardedReadiness = apply(filter, readiness);
		assertThat(forwardedReadiness).isNotNull();
		assertThat(forwardedReadiness.getHeaders().getFirst("X-Forwarded-For")).isNull();
		var api = MockServerWebExchange.from(MockServerHttpRequest.get("http://10.42.3.10:8081/api/v1/identity/sellers")
				.localAddress(local).remoteAddress(peer).header("X-Forwarded-For", "198.51.100.2").build());
		assertThat(apply(filter, api)).isNull();
		assertThat(api.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
	}

	@Test
	void localHealthExceptionIsNeitherASubnetNorAMethodOrPathBypass() {
		var local = new InetSocketAddress("10.42.3.10", 8081);
		var filter = filter("10.42.1.0/24");
		var adjacent = MockServerWebExchange.from(MockServerHttpRequest.get("http://10.42.3.10:8081/actuator/health")
				.localAddress(local).remoteAddress(new InetSocketAddress("10.42.3.11", 43210))
				.header("Forwarded", "for=10.42.3.10").build());
		assertThat(apply(filter, adjacent)).isNull();
		assertThat(adjacent.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
		for (String path : List.of("/actuator/health", "/actuator/health/liveness",
				"/actuator/health/readiness")) {
			var post = MockServerWebExchange.from(MockServerHttpRequest.post("http://10.42.3.10:8081" + path)
					.localAddress(local).remoteAddress(local).build());
			assertThat(apply(filter, post)).isNull();
			assertThat(post.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
		}
		var nested = MockServerWebExchange.from(MockServerHttpRequest.get("http://10.42.3.10:8081/actuator/health/liveness")
				.localAddress(local).remoteAddress(local).build());
		assertThat(apply(filter, nested)).isNull();
		assertThat(nested.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
	}

	@Test
	void untrustedOrUnresolvedPeersCannotUseTheHealthException() {
		var health = exchange("192.0.2.1", "/actuator/health", null);
		assertThat(apply(filter("10.42.1.0/24"), health)).isNull();
		assertThat(health.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
		var unresolved = MockServerWebExchange.from(MockServerHttpRequest.get("/api/v1/identity/sellers")
				.remoteAddress(InetSocketAddress.createUnresolved("not-resolved.invalid", 1234))
				.header("X-Forwarded-For", "198.51.100.2").build());
		assertThat(apply(filter("10.42.1.0/24"), unresolved)).isNull();
		assertThat(unresolved.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
	}

	@Test
	void disabledModeLeavesDirectTrafficUnchanged() {
		var exchange = exchange("127.0.0.1", "/api/v1/identity/sellers", "forged");
		var disabled = new AlbProxyFilter(new AlbProxyProperties(false, null, null, false, false), errors, "");
		assertThat(apply(disabled, exchange)).isSameAs(exchange.getRequest());
	}

	@Test
	void enabledModeRequiresExplicitNoneStrategyAndTrustedSubnets() {
		var properties = new AlbProxyProperties(true, List.of("10.42.1.0/24"), ORIGIN, false, false);
		for (String strategy : List.of("", "framework", "native")) {
			assertThatThrownBy(() -> new AlbProxyFilter(properties, errors, strategy))
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("forward-headers-strategy=none");
		}
		assertThatThrownBy(() -> new AlbProxyFilter(new AlbProxyProperties(true, List.of(), ORIGIN, false, false), errors, "none"))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("trusted-cidrs");
	}

	@ParameterizedTest
	@ValueSource(strings = { "http://api.example.test", "https://api.example.test/path", "https://user@api.example.test",
			"https://api.example.test?token=x", "https://api.example.test#fragment", "https://api.example.test:8443" })
	void invalidPublicOriginCannotStartAlbMode(String origin) {
		assertThatThrownBy(() -> new AlbProxyFilter(
				new AlbProxyProperties(true, List.of("10.42.1.0/24"), URI.create(origin), false, false), errors, "none"))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("public-origin");
	}

	@ParameterizedTest
	@ValueSource(strings = { "alb.example.test/24", "10.42.1.0/33", "10.42.1.0/-1", "10.42.1.0/no", "10.42.1.0",
			"2001:db8::/129", "fe80::1%eth0/64" })
	void invalidTrustedSubnetCannotStartAlbMode(String cidr) {
		assertThatThrownBy(() -> filter(cidr)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("trusted-cidrs");
	}

	@Test
	void composeEnvironmentNamesBindAndLocalDefaultsStayDisabled() {
		binding(Map.of()).run(context -> assertThat(context.getBean(AlbProxyProperties.class).enabled()).isFalse());
		binding(Map.of("GATEWAY_ALB_ENABLED", "true", "GATEWAY_ALB_TRUSTED_CIDRS", "10.42.1.0/24,10.42.2.0/24",
				"GATEWAY_ALB_PUBLIC_ORIGIN", ORIGIN.toString())).run(context -> {
			var properties = context.getBean(AlbProxyProperties.class);
			assertThat(properties.enabled()).isTrue();
			var configured = new AlbProxyFilter(properties, errors, "none");
			assertThat(apply(configured, exchange("10.42.2.10", "/api/v1/identity/sellers", "198.51.100.2")))
					.isNotNull();
		});
	}

	@Test
	void cloudfrontViewerHopIgnoresForgedPrefixesAndTheCloudfrontConnectionIp() {
		var filter = new AlbProxyFilter(new AlbProxyProperties(true, List.of("10.42.11.0/24"), ORIGIN, true, false), errors, "none");
		var request = apply(filter, exchange("10.42.11.10", "/api/v1/products", "forged, 198.51.100.7, 10.42.11.200"));
		assertThat(request.getRemoteAddress().getAddress().getHostAddress()).isEqualTo("198.51.100.7");
		var untrusted = exchange("192.0.2.1", "/api/v1/products", "198.51.100.7, 10.42.11.200");
		assertThat(apply(filter, untrusted)).isNull();
		assertThat(untrusted.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
	}

	@Test
	void cloudfrontViewerHopAcceptsIpv6AndRepeatedHeaderLines() {
		var filter = new AlbProxyFilter(new AlbProxyProperties(true, List.of("10.42.11.0/24"), ORIGIN, true, false), errors, "none");
		var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("http://private.example/api/v1/products")
				.remoteAddress(new InetSocketAddress("10.42.11.10", 1234))
				.header("X-Forwarded-For", "forged, 2001:db8::42", "10.42.11.200").build());
		assertThat(apply(filter, exchange).getRemoteAddress().getAddress())
				.isEqualTo(new InetSocketAddress("2001:db8::42", 0).getAddress());
	}

	@ParameterizedTest
	@ValueSource(strings = { "198.51.100.7", "198.51.100.7, forged", "forged, 10.42.11.200", ", 10.42.11.200" })
	void cloudfrontModeRejectsMissingOrMalformedTrustedHops(String xff) {
		var filter = new AlbProxyFilter(new AlbProxyProperties(true, List.of("10.42.11.0/24"), ORIGIN, true, false), errors, "none");
		var exchange = exchange("10.42.11.10", "/api/v1/products", xff);
		assertThat(apply(filter, exchange)).isNull();
		assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
	}

	@Test
	void cloudfrontModeRequiresAlbTrustAndBindsExplicitly() {
		assertThatThrownBy(() -> new AlbProxyFilter(new AlbProxyProperties(false, null, null, true, false), errors, "none"))
				.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("requires gateway.alb.enabled");
		binding(Map.of("GATEWAY_ALB_ENABLED", "true", "GATEWAY_ALB_CLOUDFRONT_ENABLED", "true",
				"GATEWAY_ALB_TRUSTED_CIDRS", "10.42.11.0/24", "GATEWAY_ALB_PUBLIC_ORIGIN", ORIGIN.toString()))
				.run(context -> assertThat(context.getBean(AlbProxyProperties.class).cloudfrontEnabled()).isTrue());
	}

	@ParameterizedTest
	@ValueSource(strings = { "198.51.100.7", "2001:db8::42" })
	void apiGatewayUsesOnlyOverwrittenSourceIpAndStripsItsTransportHeader(String client) {
		var filter = new AlbProxyFilter(new AlbProxyProperties(true, List.of("10.42.11.0/24"), ORIGIN, false, true), errors, "none");
		var request = MockServerHttpRequest.get("http://private.example/api/v1/products")
				.remoteAddress(new InetSocketAddress("10.42.11.10", 1234))
				.header("X-Ecommerce-Client-Ip", client).header("X-Forwarded-For", "forged, 203.0.113.99").build();
		var forwarded = apply(filter, MockServerWebExchange.from(request));
		assertThat(forwarded.getRemoteAddress().getAddress()).isEqualTo(new InetSocketAddress(client, 0).getAddress());
		assertThat(forwarded.getHeaders().getFirst("X-Ecommerce-Client-Ip")).isNull();
		assertThat(forwarded.getHeaders().getFirst("X-Forwarded-For")).isNull();
		assertThat(forwarded.getURI().getScheme()).isEqualTo("https");
		var untrusted = MockServerWebExchange.from(MockServerHttpRequest.get("http://private.example/api/v1/products")
				.remoteAddress(new InetSocketAddress("192.0.2.1", 1234))
				.header("X-Ecommerce-Client-Ip", client).build());
		assertThat(apply(filter, untrusted)).isNull();
		assertThat(untrusted.getResponse().getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
	}

	@Test
	void apiGatewayRejectsMissingRepeatedAndMalformedSourceIpWithoutFallingBackToXff() {
		var filter = new AlbProxyFilter(new AlbProxyProperties(true, List.of("10.42.11.0/24"), ORIGIN, false, true), errors, "none");
		for (List<String> values : List.of(List.<String>of(), List.of("forged"), List.of("198.51.100.7, 203.0.113.1"),
				List.of("198.51.100.7", "203.0.113.1"))) {
			var builder = MockServerHttpRequest.get("http://private.example/api/v1/products")
					.remoteAddress(new InetSocketAddress("10.42.11.10", 1234)).header("X-Forwarded-For", "198.51.100.7");
			if (!values.isEmpty()) {
				builder.header("X-Ecommerce-Client-Ip", values.toArray(String[]::new));
			}
			var exchange = MockServerWebExchange.from(builder.build());
			assertThat(apply(filter, exchange)).isNull();
			assertThat(exchange.getResponse().getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST);
		}
	}

	@Test
	void apiGatewayModeRequiresExclusiveAlbTrustAndExplicitBinding() {
		for (var properties : List.of(new AlbProxyProperties(false, null, null, false, true),
				new AlbProxyProperties(true, List.of("10.42.11.0/24"), ORIGIN, true, true))) {
			assertThatThrownBy(() -> new AlbProxyFilter(properties, errors, "none"))
					.isInstanceOf(IllegalArgumentException.class).hasMessageContaining("api-gateway-enabled");
		}
		binding(Map.of("GATEWAY_ALB_ENABLED", "true", "GATEWAY_ALB_API_GATEWAY_ENABLED", "true",
				"GATEWAY_ALB_TRUSTED_CIDRS", "10.42.11.0/24", "GATEWAY_ALB_PUBLIC_ORIGIN", ORIGIN.toString()))
				.run(context -> assertThat(context.getBean(AlbProxyProperties.class).apiGatewayEnabled()).isTrue());
	}

	private AlbProxyFilter filter(String... cidrs) {
		return new AlbProxyFilter(new AlbProxyProperties(true, List.of(cidrs), ORIGIN, false, false), errors, "none");
	}

	private static ServerHttpRequest apply(AlbProxyFilter filter, MockServerWebExchange exchange) {
		AtomicReference<ServerHttpRequest> forwarded = new AtomicReference<>();
		filter.filter(exchange, next -> {
			forwarded.set(next.getRequest());
			return Mono.empty();
		}).block();
		return forwarded.get();
	}

	private static MockServerWebExchange exchange(String peer, String path, String xff) {
		var builder = MockServerHttpRequest.get("http://private.example:8081" + path)
				.remoteAddress(new InetSocketAddress(peer, 1234));
		if (xff != null) {
			builder.header("X-Forwarded-For", xff);
		}
		return MockServerWebExchange.from(builder.build());
	}

	private static ApplicationContextRunner binding(Map<String, Object> environment) {
		return new ApplicationContextRunner().withUserConfiguration(Binding.class)
				.withInitializer(context -> context.getEnvironment().getPropertySources().replace(
						StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
						new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, environment)));
	}

	@Configuration(proxyBeanMethods = false)
	@EnableConfigurationProperties(AlbProxyProperties.class)
	@PropertySource("classpath:application.properties")
	static class Binding {
	}
}
