package com.example.gateway_service.warmup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.net.URI;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import com.example.gateway_service.security.JwtProperties;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.mock.env.MockEnvironment;

class GatewayWarmupTests {

    private HttpServer server;
    private final AtomicInteger identityCalls = new AtomicInteger();
    private final AtomicInteger productCalls = new AtomicInteger();
    private final AtomicInteger jwksCalls = new AtomicInteger();
    private DiscoveryClient discovery;
    private JwtProperties jwtProperties;

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/v1/identity/regions/provinces", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            int attempt = identityCalls.incrementAndGet();
            respond(exchange, attempt == 1 ? 503 : 200);
        });
        server.createContext("/categories", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            productCalls.incrementAndGet();
            respond(exchange, 200);
        });
        server.createContext("/.well-known/jwks.json", exchange -> {
            assertThat(exchange.getRequestMethod()).isEqualTo("GET");
            jwksCalls.incrementAndGet();
            respond(exchange, 200);
        });
        server.start();
        discovery = org.mockito.Mockito.mock(DiscoveryClient.class);
        for (String name : List.of("identity-service", "product-service")) {
            when(discovery.getInstances(name)).thenReturn(List.of(new DefaultServiceInstance(name, name,
                    "127.0.0.1", server.getAddress().getPort(), false)));
        }
        jwtProperties = new JwtProperties("issuer", "audience",
                URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/.well-known/jwks.json"),
                java.time.Duration.ZERO, java.time.Duration.ofSeconds(1));
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void retriesTemporaryDependencyFailureAndOnlyWarmsWithGet() {
        GatewayWarmup warmup = new GatewayWarmup(new MockEnvironment().withProperty("gateway.warmup.enabled", "true"),
                discovery, jwtProperties);

        assertThat(warmup.health().getStatus().getCode()).isEqualTo("DOWN");
        warmup.warmUp();
        assertThat(warmup.health().getStatus().getCode()).isEqualTo("DOWN");
        assertThat(productCalls).hasValue(0);
        warmup.warmUp();

        assertThat(warmup.health().getStatus().getCode()).isEqualTo("UP");
        assertThat(identityCalls).hasValue(2);
        assertThat(productCalls).hasValue(1);
        assertThat(jwksCalls).hasValue(1);
    }

    @Test
    void disabledWarmupIsReadyWithoutCallingDownstreams() {
        GatewayWarmup warmup = new GatewayWarmup(new MockEnvironment(), discovery, jwtProperties);

        warmup.warmUp();

        assertThat(warmup.health().getStatus().getCode()).isEqualTo("UP");
        assertThat(identityCalls).hasValue(0);
        assertThat(productCalls).hasValue(0);
        assertThat(jwksCalls).hasValue(0);
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, int status) throws java.io.IOException {
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }
}
