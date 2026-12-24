package com.example.product_service.config;

import com.netflix.appinfo.ApplicationInfoManager;
import com.netflix.appinfo.InstanceInfo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Component
public class ProductStartupLifecycle implements ApplicationRunner, HealthIndicator,
        ApplicationListener<ContextClosedEvent> {

    private static final Duration SHUTDOWN_DRAIN = Duration.ofSeconds(65);
    private final boolean warmupEnabled;
    private final int requiredDbSlots;
    private final int port;
    private final JdbcTemplate jdbc;
    private final ObjectProvider<ApplicationInfoManager> applicationInfoManager;
    private final ApplicationContext applicationContext;
    private final AtomicBoolean warmupComplete;
    private final AtomicBoolean shutdownStarted = new AtomicBoolean();

    public ProductStartupLifecycle(
            @Value("${product.warmup.enabled:false}") boolean warmupEnabled,
            @Value("${product.warmup.required-db-slots:0}") int requiredDbSlots,
            @Value("${server.port:8087}") int port,
            JdbcTemplate jdbc,
            ObjectProvider<ApplicationInfoManager> applicationInfoManager,
            ApplicationContext applicationContext) {
        this.warmupEnabled = warmupEnabled;
        this.requiredDbSlots = requiredDbSlots;
        this.port = port;
        this.jdbc = jdbc;
        this.applicationInfoManager = applicationInfoManager;
        this.applicationContext = applicationContext;
        this.warmupComplete = new AtomicBoolean(!warmupEnabled);
    }

    @Override
    public void run(ApplicationArguments args) {
        if (warmupEnabled) {
            verifyDatabaseCapacity();
            warmPublicCatalog();
        }
        warmupComplete.set(true);
        applicationInfoManager.ifAvailable(manager -> {
            manager.setInstanceStatus(InstanceInfo.InstanceStatus.UP);
            log.info("Product startup readiness established: warmupEnabled={}, Eureka status=UP", warmupEnabled);
        });
    }

    private void verifyDatabaseCapacity() {
        DbCapacity capacity = jdbc.queryForObject("""
                SELECT current_setting('max_connections')::int AS max_connections,
                       current_setting('superuser_reserved_connections')::int AS superuser_reserved,
                       COALESCE(current_setting('reserved_connections', true)::int, 0) AS reserved,
                       COALESCE(current_setting('rds.rds_reserved_connections', true)::int, 0) AS rds_reserved,
                       (SELECT count(*)::int FROM pg_stat_activity) AS current_connections
                """, (rs, rowNum) -> new DbCapacity(
                rs.getInt("max_connections"),
                rs.getInt("superuser_reserved"),
                rs.getInt("reserved"),
                rs.getInt("rds_reserved"),
                rs.getInt("current_connections")));
        int available = capacity.maxConnections() - capacity.superuserReserved()
                - capacity.reserved() - capacity.rdsReserved();
        log.info("Product PostgreSQL capacity: max_connections={}, superuser_reserved_connections={}, "
                        + "reserved_connections={}, rds.rds_reserved_connections={}, current_connections={}, "
                        + "available_nonreserved_connections={}, required_nonreserved_connections={}",
                capacity.maxConnections(), capacity.superuserReserved(), capacity.reserved(),
                capacity.rdsReserved(), capacity.currentConnections(), available, requiredDbSlots);
        if (available < requiredDbSlots) {
            throw new IllegalStateException("Insufficient PostgreSQL nonreserved connection slots for Product startup");
        }
    }

    private void warmPublicCatalog() {
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(2_000);
        requestFactory.setReadTimeout(5_000);
        RestClient.builder()
                .baseUrl("http://127.0.0.1:" + port)
                .requestFactory(requestFactory)
                .build()
                .get()
                .uri("/categories")
                .retrieve()
                .toBodilessEntity();
    }

    @Override
    public Health health() {
        if (warmupComplete.get()) {
            return Health.up().build();
        }
        return Health.down().withDetail("warmup", "public catalog startup warm-up has not completed").build();
    }

    @Override
    public void onApplicationEvent(ContextClosedEvent event) {
        if (event.getApplicationContext() != applicationContext || !warmupEnabled
                || !warmupComplete.get() || !shutdownStarted.compareAndSet(false, true)) {
            return;
        }
        applicationInfoManager.ifAvailable(manager -> manager.setInstanceStatus(InstanceInfo.InstanceStatus.OUT_OF_SERVICE));
        log.info("Product is OUT_OF_SERVICE in Eureka; retaining the HTTP listener for {} seconds", SHUTDOWN_DRAIN.toSeconds());
        try {
            Thread.sleep(SHUTDOWN_DRAIN.toMillis());
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    private record DbCapacity(int maxConnections, int superuserReserved, int reserved,
                              int rdsReserved, int currentConnections) {
    }
}
