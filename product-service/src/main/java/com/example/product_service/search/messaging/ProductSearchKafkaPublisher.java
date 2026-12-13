package com.example.product_service.search.messaging;

import com.example.product_service.search.config.ProductOpenSearchProperties;
import com.example.product_service.search.dto.ProductSearchEventPayload;
import jakarta.annotation.PreDestroy;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Publishes product search outbox events to Kafka keyed by {@code productId}.
 */
@Component
@ConditionalOnProperty(name = "product.search.kafka.enabled", havingValue = "true")
public class ProductSearchKafkaPublisher {

    private final KafkaProducer<String, String> producer;
    private final String topic;

    public ProductSearchKafkaPublisher(ProductOpenSearchProperties properties) {
        ProductOpenSearchProperties.Kafka kafka = properties.getKafka();
        this.topic = kafka.getProductTopic();
        this.producer = new KafkaProducer<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, kafka.getBootstrapServers(),
                ProducerConfig.ACKS_CONFIG, "all",
                ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true,
                ProducerConfig.MAX_BLOCK_MS_CONFIG, 2000,
                ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 2000,
                ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 4000,
                ProducerConfig.LINGER_MS_CONFIG, 0,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class
        ));
    }

    public void publish(ProductSearchEventPayload payload) {
        try {
            String value = SearchKafkaSupport.JSON.writeValueAsString(payload);
            producer.send(new ProducerRecord<>(topic, payload.productId().toString(), value))
                    .get(4, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while publishing product search event", interrupted);
        } catch (ExecutionException | TimeoutException | RuntimeException | Error failure) {
            if (failure instanceof Error err) {
                throw err;
            }
            throw new IllegalStateException("Failed to publish product search event to Kafka", failure);
        } catch (Exception jsonFailure) {
            throw new IllegalStateException("Failed to serialize product search event", jsonFailure);
        }
    }

    @PreDestroy
    void close() {
        producer.close(Duration.ofSeconds(2));
    }
}
