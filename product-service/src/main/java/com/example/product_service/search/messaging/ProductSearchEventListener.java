package com.example.product_service.search.messaging;

import com.example.product_service.search.config.ProductOpenSearchProperties;
import com.example.product_service.search.dto.ProductSearchEventPayload;
import com.example.product_service.search.service.ProductSearchIndexer;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.context.annotation.Conditional;
import org.springframework.kafka.listener.KafkaMessageListenerContainer;
import org.springframework.kafka.support.Acknowledgment;
import org.springframework.stereotype.Component;

/**
 * Consumes product catalog change events from Kafka and indexes updated projections into OpenSearch.
 */
@Slf4j
@Component
@Conditional(OpenSearchKafkaEnabledCondition.class)
public class ProductSearchEventListener {

    private final ProductSearchIndexer indexer;
    private final KafkaMessageListenerContainer<String, String> container;

    public ProductSearchEventListener(
            ProductSearchIndexer indexer,
            ProductOpenSearchProperties properties) {
        this.indexer = indexer;
        ProductOpenSearchProperties.Kafka kafka = properties.getKafka();
        this.container = SearchKafkaSupport.buildManualAckListener(
                kafka.getBootstrapServers(),
                kafka.getProductTopic(),
                kafka.getProductGroup(),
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
        ProductSearchEventPayload payload;
        try {
            payload = SearchKafkaSupport.JSON.readValue(record.value(), ProductSearchEventPayload.class);
        } catch (Exception malformed) {
            log.warn("Skipped malformed product search event at partition {} offset {}",
                    record.partition(), record.offset());
            ack.acknowledge();
            return;
        }
        if (payload == null || payload.productId() == null) {
            ack.acknowledge();
            return;
        }
        indexer.indexProduct(payload.productId(), payload.version());
        ack.acknowledge();
    }
}
