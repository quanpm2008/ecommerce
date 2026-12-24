package com.example.product_service.config;

import com.netflix.appinfo.ApplicationInfoManager;
import com.netflix.appinfo.InstanceInfo;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.boot.health.contributor.Status;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.support.GenericApplicationContext;

import java.net.InetSocketAddress;
import java.sql.ResultSet;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class ProductStartupLifecycleTests {

    @Test
    void successfulCatalogAndCapacityWarmupOpensGateAndPublishesUp() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/categories", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            ApplicationInfoManager eureka = mock(ApplicationInfoManager.class);
            ProductStartupLifecycle lifecycle = lifecycle(true, 10, server.getAddress().getPort(), eureka, capacity(300, 20, 10, 4, 100), new GenericApplicationContext());

            lifecycle.run(null);

            assertEquals(Status.UP, lifecycle.health().getStatus());
            verify(eureka).setInstanceStatus(InstanceInfo.InstanceStatus.UP);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void insufficientNonreservedCapacityFailsBeforeCatalogRequestOrEurekaUp() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
        try {
            ApplicationInfoManager eureka = mock(ApplicationInfoManager.class);
            ProductStartupLifecycle lifecycle = lifecycle(true, 270, server.getAddress().getPort(), eureka, capacity(300, 20, 10, 4, 180), new GenericApplicationContext());

            assertThrows(IllegalStateException.class, () -> lifecycle.run(null));

            assertEquals(Status.DOWN, lifecycle.health().getStatus());
            verify(eureka, never()).setInstanceStatus(InstanceInfo.InstanceStatus.UP);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void disabledWarmupRegistersUpWithoutDatabaseOrCatalogRequests() {
        ApplicationInfoManager eureka = mock(ApplicationInfoManager.class);
        ProductStartupLifecycle lifecycle = lifecycle(false, 0, -1, eureka, capacity(0, 0, 0, 0, 0), new GenericApplicationContext());

        assertDoesNotThrow(() -> lifecycle.run(null));

        assertEquals(Status.UP, lifecycle.health().getStatus());
        verify(eureka).setInstanceStatus(InstanceInfo.InstanceStatus.UP);
    }

    @Test
    void shutdownMarksEurekaOutOfServiceBeforeDrainWait() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/categories", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        try {
            ApplicationInfoManager eureka = mock(ApplicationInfoManager.class);
            GenericApplicationContext applicationContext = new GenericApplicationContext();
            ProductStartupLifecycle lifecycle = lifecycle(true, 0, server.getAddress().getPort(), eureka, capacity(300, 20, 10, 4, 100), applicationContext);
            lifecycle.run(null);
            lifecycle.onApplicationEvent(new ContextClosedEvent(new GenericApplicationContext()));
            verify(eureka, never()).setInstanceStatus(InstanceInfo.InstanceStatus.OUT_OF_SERVICE);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread closing = new Thread(() -> {
                try {
                    lifecycle.onApplicationEvent(new ContextClosedEvent(applicationContext));
            } catch (Throwable throwable) {
                    failure.set(throwable);
                }
            });

            closing.start();
            verify(eureka, timeout(1_000)).setInstanceStatus(InstanceInfo.InstanceStatus.OUT_OF_SERVICE);
            closing.interrupt();
            closing.join(1_000);

            assertFalse(closing.isAlive());
            assertNull(failure.get());
            lifecycle.onApplicationEvent(new ContextClosedEvent(applicationContext));
            verify(eureka, times(1)).setInstanceStatus(InstanceInfo.InstanceStatus.OUT_OF_SERVICE);
        } finally {
            server.stop(0);
        }
    }

    private static ProductStartupLifecycle lifecycle(boolean enabled, int required, int port,
                                                     ApplicationInfoManager eureka, DbCapacityFixture capacity, GenericApplicationContext applicationContext) {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), any(RowMapper.class))).thenAnswer(invocation -> {
            RowMapper<?> mapper = invocation.getArgument(1);
            ResultSet resultSet = mock(ResultSet.class);
            when(resultSet.getInt("max_connections")).thenReturn(capacity.maxConnections());
            when(resultSet.getInt("superuser_reserved")).thenReturn(capacity.superuserReserved());
            when(resultSet.getInt("reserved")).thenReturn(capacity.reserved());
            when(resultSet.getInt("rds_reserved")).thenReturn(capacity.rdsReserved());
            when(resultSet.getInt("current_connections")).thenReturn(capacity.currentConnections());
            return mapper.mapRow(resultSet, 0);
        });
        StaticListableBeanFactory beanFactory = new StaticListableBeanFactory();
        beanFactory.addBean("eureka", eureka);
        return new ProductStartupLifecycle(enabled, required, port, jdbc,
                beanFactory.getBeanProvider(ApplicationInfoManager.class), applicationContext);
    }

    private static DbCapacityFixture capacity(int max, int superuserReserved, int reserved,
                                              int rdsReserved, int current) {
        return new DbCapacityFixture(max, superuserReserved, reserved, rdsReserved, current);
    }

    private record DbCapacityFixture(int maxConnections, int superuserReserved, int reserved,
                                     int rdsReserved, int currentConnections) {
    }
}
