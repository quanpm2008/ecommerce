package com.example.product_service.search.messaging;

import com.example.product_service.client.identity.IdentityClientAdapter;
import com.example.product_service.product.repository.ProductRepository;
import com.example.product_service.search.config.ProductOpenSearchProperties;
import com.example.product_service.search.service.ProductSearchIndexer;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.context.annotation.Conditional;
import org.springframework.kafka.listener.KafkaMessageListenerContainer;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Consumes Identity G-06 lifecycle events and refreshes {@code sellerSellable} and {@code sellerName} in OpenSearch.
 */
@Slf4j
@Component
@Conditional(OpenSearchKafkaEnabledCondition.class)
public class IdentitySellerEventListener {

    private static final Set<String> RELEVANT_EVENT_TYPES = Set.of(
            "seller.approved",
            "seller.rejected",
            "seller.banned",
            "seller.unbanned",
            "user.disabled",
            "user.enabled",
            "user.roles_changed"
    );

    private final ProductRepository productRepository;
    private final IdentityClientAdapter identityClientAdapter;
    private final ProductSearchIndexer indexer;
    private final KafkaMessageListenerContainer<String, String> container;

    public IdentitySellerEventListener(
            ProductRepository productRepository,
            IdentityClientAdapter identityClientAdapter,
            ProductSearchIndexer indexer,
            ProductOpenSearchProperties properties) {
        this.productRepository = productRepository;
        this.identityClientAdapter = identityClientAdapter;
        this.indexer = indexer;
        ProductOpenSearchProperties.Kafka kafka = properties.getKafka();
        this.container = SearchKafkaSupport.buildManualAckListener(
                kafka.getBootstrapServers(),
                kafka.getIdentityTopic(),
                kafka.getIdentityGroup(),
                this::onMessage);
    }

    @PostConstruct
    void start() {
        container.start();
    }

    @PreDestroy
    void stop() {
        container.stop();
    }

    private void onMessage(ConsumerRecord<String, String> record, Acknowledgment ack) {
        JsonNode root;
        try {
            root = SearchKafkaSupport.JSON.readTree(record.value());
        } catch (Exception malformed) {
            log.warn("Skipped malformed identity event at partition {} offset {}",
                    record.partition(), record.offset());
            ack.acknowledge();
            return;
        }

        String eventType = textOrNull(root, "eventType");
        if (eventType == null || !RELEVANT_EVENT_TYPES.contains(eventType)) {
            ack.acknowledge();
            return;
        }

        UUID sellerId = extractSellerId(root);
        if (sellerId == null || !productRepository.existsBySellerId(sellerId)) {
            ack.acknowledge();
            return;
        }

        boolean sellable = identityClientAdapter.requireCurrentSellability(sellerId);
        Map<UUID, String> names = identityClientAdapter.getSellerNames(List.of(sellerId));
        indexer.updateSellerProjection(sellerId, sellable, names.get(sellerId));
        ack.acknowledge();
    }

    private static UUID extractSellerId(JsonNode root) {
        String candidate = textOrNull(root, "aggregateId");
        if (candidate == null && root.hasNonNull("payload")) {
            JsonNode payload = root.get("payload");
            candidate = textOrNull(payload, "sellerId");
            if (candidate == null) {
                candidate = textOrNull(payload, "userId");
            }
        }
        if (candidate == null) {
            return null;
        }
        try {
            return UUID.fromString(candidate);
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.asText() : null;
    }
}
