package com.example.product_service.ai;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Throwaway PostgreSQL 16 with pgvector extension for integration tests.
 */
@TestConfiguration(proxyBeanMethods = false)
public class PgvectorTestcontainersConfiguration {

    @Bean
    @ServiceConnection
    PostgreSQLContainer pgvectorContainer() {
        DockerImageName image = DockerImageName.parse("pgvector/pgvector:pg16")
                .asCompatibleSubstituteFor("postgres");
        return new PostgreSQLContainer(image)
                .withInitScript("test-base-schema.sql");
    }
}
