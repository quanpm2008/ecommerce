package com.example.gateway_service.warmup;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import com.example.gateway_service.security.JwtProperties;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.http.HttpStatusCode;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;

/** Read-only AWS startup probes; readiness remains down until dependencies answer successfully. */
@Component
@EnableScheduling
public class GatewayWarmup implements HealthIndicator {

    private static final Logger log = LoggerFactory.getLogger(GatewayWarmup.class);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(3);
    private static final List<Probe> PUBLIC_PROBES = List.of(
            new Probe("identity-service", "/api/v1/identity/regions/provinces"),
            new Probe("product-service", "/categories"));

    private final boolean enabled;
    private final DiscoveryClient discovery;
    private final WebClient client;
    private final String jwksUri;
    private final AtomicBoolean ready;

    public GatewayWarmup(org.springframework.core.env.Environment environment, DiscoveryClient discovery,
            JwtProperties jwtProperties) {
        this.enabled = environment.getProperty("gateway.warmup.enabled", Boolean.class, false);
        this.discovery = discovery;
        this.client = WebClient.builder().build();
        this.jwksUri = jwtProperties.jwkSetUri().toString();
        this.ready = new AtomicBoolean(!enabled);
    }

    @Scheduled(fixedDelayString = "${gateway.warmup.retry-delay:5000}", initialDelay = 0)
    public void warmUp() {
        if (!enabled || ready.get()) {
            return;
        }
        try {
            for (Probe probe : PUBLIC_PROBES) {
                getService(probe);
            }
            get(jwksUri);
            ready.set(true);
            log.info("Gateway read-only warm-up completed");
        }
        catch (RuntimeException failure) {
            log.info("Gateway warm-up is waiting for dependencies: {}", failure.getMessage());
        }
    }

    @Override
    public Health health() {
        if (!enabled || ready.get()) {
            return Health.up().build();
        }
        return Health.down().withDetail("warmup", "waiting-for-dependencies").build();
    }

    private void getService(Probe probe) {
        List<org.springframework.cloud.client.ServiceInstance> instances = discovery.getInstances(probe.serviceId());
        if (instances.isEmpty()) {
            throw new IllegalStateException("No instance for " + probe.serviceId());
        }
        RuntimeException lastFailure = null;
        for (var instance : instances) {
            try {
                get(instance.getUri().resolve(probe.path()).toString());
                return;
            }
            catch (RuntimeException failure) {
                lastFailure = failure;
            }
        }
        throw lastFailure;
    }

    private void get(String uri) {
        HttpStatusCode status = client.get().uri(uri).retrieve()
                .onStatus(code -> !code.is2xxSuccessful(), response -> response.createException())
                .toBodilessEntity().timeout(REQUEST_TIMEOUT).map(response -> response.getStatusCode()).block();
        if (status == null || !status.is2xxSuccessful()) {
            throw new IllegalStateException("Warm-up GET did not succeed");
        }
    }

    private record Probe(String serviceId, String path) { }
}
