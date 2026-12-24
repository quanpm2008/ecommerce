package com.example.product_service.client.order;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration properties for short-TTL in-memory caching of product stock availability.
 */
@Getter
@Setter
@ConfigurationProperties(prefix = "product.inventory.availability-cache")
public class InventoryAvailabilityCacheProperties {

    /**
     * Enables short-TTL in-memory caching for public display inventory availability lookups.
     */
    private boolean enabled = false;

    /**
     * Time-to-live in milliseconds for each cached product availability entry.
     */
    private long ttlMs = 5_000L;

    /**
     * Soft upper bound on distinct product entries retained in memory.
     */
    private int maxEntries = 10_000;

    /**
     * When true, public product detail reads also use the cached availability path; false keeps detail reads live.
     */
    private boolean includeDetail = false;

}
