package com.example.notification_service.service;

import com.example.notification_service.repository.NotificationEventTransaction;

import com.example.notification_service.common.error.ApiException;
import com.example.notification_service.common.error.ErrorCode;
import java.time.Clock;
import java.time.Instant;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Unusable events retain only a digest and an actionable error code, never a payload or secret. */
@Service
public class NotificationEventHandler {
    private final JsonMapper json;
    private final NotificationEventMapper mapper;
    private final NotificationApplication application;
    private final NotificationEventTransaction transactions;
    private final Clock clock;
    private final String financeTopic;
    private final String orderTopic;
    private final String paymentTopic;

    public NotificationEventHandler(JsonMapper json, NotificationEventMapper mapper, NotificationApplication application,
            NotificationEventTransaction transactions, Clock clock,
            @Value("${notification.events.kafka.finance-topic}") String financeTopic,
            @Value("${notification.events.kafka.order-topic}") String orderTopic,
            @Value("${notification.events.kafka.payment-topic}") String paymentTopic) {
        this.json = json;
        this.mapper = mapper;
        this.application = application;
        this.transactions = transactions;
        this.clock = clock;
        this.financeTopic = financeTopic;
        this.orderTopic = orderTopic;
        this.paymentTopic = paymentTopic;
    }

    public void handle(String topic, String body) {
        Instant now = clock.instant();
        String hash = NotificationApplication.hash(body);
        String id = "unreadable:" + hash;
        String type = NotificationEventMapper.SOURCES.containsKey(topic) ? topic : "unknown";
        JsonNode envelope;
        try {
            envelope = json.readTree(body);
            if (envelope == null || !envelope.isObject()) { throw new IllegalArgumentException(); }
            hash = application.canonicalHash(json.convertValue(envelope, Object.class));
            JsonNode eventId = envelope.path("eventId");
            if (!eventId.isString() || eventId.stringValue().isBlank() || eventId.stringValue().length() > 160) {
                throw new IllegalArgumentException();
            }
            id = eventId.stringValue();
        } catch (RuntimeException ex) {
            transactions.failed(id, hash, type, "INVALID_EVENT_ENVELOPE", now);
            return;
        }
        if (transactions.applied(id, hash)) { return; }
        String eventType = envelope.path("eventType").asString("");
        String producer = NotificationEventMapper.SOURCES.get(eventType);
        boolean matchesTopic = matchesTopic(topic, eventType, producer);
        if (matchesTopic) {
            type = eventType;
        }
        try {
            if (producer == null || !matchesTopic || !producer.equals(envelope.path("producer").asString())
                    || !envelope.path("version").isIntegralNumber() || envelope.path("version").longValue() < 1
                    || !envelope.path("aggregateId").isString()) {
                throw new IllegalArgumentException();
            }
            Instant occurredAt = Instant.parse(envelope.path("occurredAt").asString());
            var requests = mapper.map(id, type, envelope.path("payload"));
            var rendered = application.prepare(producer, requests, occurredAt);
            transactions.apply(id, hash, type, rendered, now);
        } catch (ApiException ex) {
            if (ex.code() == ErrorCode.SERVICE_UNAVAILABLE || ex.code() == ErrorCode.IDEMPOTENCY_KEY_REUSED) {
                throw ex;
            }
            transactions.failed(id, hash, type, ex.code().name(), now);
        } catch (IllegalArgumentException ex) {
            transactions.failed(id, hash, type, "INVALID_EVENT_ENVELOPE", now);
        }
    }

    private boolean matchesTopic(String topic, String eventType, String producer) {
        if (producer == null) { return false; }
        if (orderTopic.equals(topic)) { return "order-service".equals(producer); }
        if (financeTopic.equals(topic)) { return "finance-service".equals(producer); }
        if (paymentTopic.equals(topic)) { return "payment-service".equals(producer); }
        return switch (producer) {
            case "order-service", "finance-service", "payment-service" -> false;
            default -> topic.equals(eventType);
        };
    }
}
