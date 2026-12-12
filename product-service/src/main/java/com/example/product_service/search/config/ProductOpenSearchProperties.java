package com.example.product_service.search.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * Configuration properties for product search engine selection, OpenSearch connectivity, outbox, and Kafka sync.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "product.search")
public class ProductOpenSearchProperties {

    /**
     * Active search engine backend: {@code postgres} or {@code opensearch}.
     */
    private String engine = "postgres";

    /**
     * When {@code true}, temporary OpenSearch read failures fall back to PostgreSQL catalog search.
     */
    private boolean fallbackToPostgresOnError = true;

    private OpenSearch opensearch = new OpenSearch();
    private Kafka kafka = new Kafka();
    private Outbox outbox = new Outbox();

    public boolean isOpenSearchEnabled() {
        return "opensearch".equalsIgnoreCase(engine);
    }

    @Getter
    @Setter
    public static class OpenSearch {
        private List<String> uris = new ArrayList<>(List.of("http://localhost:9200"));
        private String username = "";
        private String password = "";
        private String indexName = "products_v1";
        private String indexAliasRead = "products_read";
        private String indexAliasWrite = "products_write";
        private int numberOfShards = 1;
        private int numberOfReplicas = 0;
        private boolean bootstrapOnStartup = true;
        private boolean autoReindexOnEmpty = false;
        private int connectTimeoutMs = 1500;
        private int socketTimeoutMs = 2000;
    }

    @Getter
    @Setter
    public static class Kafka {
        private boolean enabled = false;
        private String bootstrapServers = "localhost:9092";
        private String productTopic = "ecommerce.product.events.v1";
        private String productGroup = "product-service-search-sync";
        private String identityTopic = "ecommerce.identity.events.v1";
        private String identityGroup = "product-service-identity-sync";
    }

    @Getter
    @Setter
    public static class Outbox {
        private long pollMs = 1000L;
        private int batchSize = 100;
    }
}
