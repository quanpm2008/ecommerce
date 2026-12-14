package com.example.product_service.search.messaging;

import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * Activates OpenSearch Kafka listeners only when both {@code product.search.engine=opensearch}
 * and {@code product.search.kafka.enabled=true} are set.
 */
public class OpenSearchKafkaEnabledCondition implements Condition {

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        Environment env = context.getEnvironment();
        String engine = env.getProperty("product.search.engine", "postgres");
        boolean kafkaEnabled = env.getProperty("product.search.kafka.enabled", Boolean.class, false);
        return "opensearch".equalsIgnoreCase(engine) && kafkaEnabled;
    }
}
