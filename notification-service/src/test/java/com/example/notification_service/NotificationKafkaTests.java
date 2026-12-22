package com.example.notification_service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.kafka.core.KafkaTemplate;
import org.testcontainers.kafka.KafkaContainer;
import tools.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "eureka.client.enabled=false", "spring.cloud.discovery.enabled=false", "notification.retention.enabled=false",
        "notification.events.kafka.enabled=true",
        "notification.events.kafka.finance-topic=finance-wallet-events",
        "notification.events.kafka.order-topic=checkout-order-events",
        "notification.events.kafka.payment-topic=payment-refund-events",
        "notification.internal.service-token=notification-outgoing-test-0123456789abcdef",
        "spring.kafka.producer.key-serializer=org.apache.kafka.common.serialization.StringSerializer",
        "spring.kafka.producer.value-serializer=org.apache.kafka.common.serialization.StringSerializer"})
@Import(NotificationKafkaTests.Broker.class)
@ExtendWith(OutputCaptureExtension.class)
class NotificationKafkaTests extends IntegrationTestSupport {
    @Autowired KafkaTemplate<String,String> kafka;
    @Autowired JsonMapper json;

    @Test
    void brokerRedeliveryCommitsOneInAppNotificationAndDurableInbox() throws Exception {
        UUID seller = UUID.randomUUID();
        RECIPIENTS.put(seller, "SELLER");
        String eventId = UUID.randomUUID().toString();
        String body = json.writeValueAsString(Map.of("eventId", eventId, "eventType", "seller.approved",
                "producer", "identity-service", "aggregateId", seller, "version", 1,
                "occurredAt", NOW.toString(), "payload", Map.of("userId", seller, "sellerId", seller)));
        kafka.send("seller.approved", seller.toString(), body).get(30, TimeUnit.SECONDS);
        kafka.send("seller.approved", seller.toString(), body).get(30, TimeUnit.SECONDS);
        long deadline = System.nanoTime() + Duration.ofSeconds(45).toNanos();
        while (System.nanoTime() < deadline && jdbc.queryForObject(
                "SELECT count(*) FROM notification_inbox WHERE event_id=? AND state='APPLIED'", Long.class, eventId) == 0) {
            Thread.sleep(100);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notifications WHERE recipient_user_id=?", Long.class, seller)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT state FROM notification_inbox WHERE event_id=?", String.class, eventId)).isEqualTo("APPLIED");
        assertThat(jdbc.queryForObject("SELECT content FROM notifications WHERE recipient_user_id=?", String.class, seller))
                .contains("đăng nhập tài khoản người bán");
    }

    @Test
    void financeWalletEventsCreateOneReceiptEachForTheSellerOnly() throws Exception {
        UUID seller = UUID.randomUUID(), other = UUID.randomUUID();
        UUID order = UUID.randomUUID(), withdrawal = UUID.randomUUID();
        String fundsEvent = UUID.randomUUID().toString(), withdrawalEvent = UUID.randomUUID().toString();
        String rejectedEvent = UUID.randomUUID().toString();
        RECIPIENTS.put(seller, "SELLER");
        session("wallet-owner", seller, "SELLER", "ACTIVE", "ACTIVE", true, true);
        session("other-seller", other, "SELLER", "ACTIVE", "ACTIVE", true, true);
        var funds = Map.<String,Object>of("orderId", order, "sellerId", seller, "sellerAmountVnd", 30_000);
        var receipt = Map.<String,Object>of("withdrawalId", withdrawal, "sellerId", seller,
                "withdrawalCode", "RT-123", "amountVnd", 20_000, "availableAfterVnd", 10_000);

        String paid = wire(fundsEvent, "funds.available", "finance-service", order, funds);
        String completed = wire(withdrawalEvent, "withdrawal.completed", "finance-service", withdrawal, receipt);
        for (String body : new String[] {paid, paid, completed, completed,
                wire(rejectedEvent, "withdrawal.completed", "order-service", withdrawal, receipt)}) {
            kafka.send("finance-wallet-events", seller.toString(), body).get(30, TimeUnit.SECONDS);
        }
        // The final record shares the partition, so its inbox entry proves the replays were consumed too.
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline && jdbc.queryForObject(
                "SELECT count(*) FROM notification_inbox WHERE event_id=?", Long.class, rejectedEvent) == 0) {
            Thread.sleep(100);
        }
        assertThat(jdbc.queryForObject("SELECT state FROM notification_inbox WHERE event_id=?", String.class, rejectedEvent))
                .isEqualTo("FAILED_REVIEW");
        var mine = mvc.perform(get("/api/v1/notifications/me").header("Authorization", "Bearer wallet-owner"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.meta.totalItems").value(2)).andReturn();
        assertThat(mine.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                .contains("RT-123", order.toString(), "Giả lập");
        mvc.perform(get("/api/v1/notifications/me").header("Authorization", "Bearer other-seller"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    void checkoutTopicDeliversPaidSummaryNewOrdersAndCloseReasons() throws Exception {
        UUID customer = UUID.randomUUID(), seller = UUID.randomUUID(), secondSeller = UUID.randomUUID();
        UUID checkout = UUID.randomUUID(), order = UUID.randomUUID(), secondOrder = UUID.randomUUID();
        UUID expired = UUID.randomUUID(), failed = UUID.randomUUID();
        session("checkout-customer", customer, "CUSTOMER", "ACTIVE", "ACTIVE", true, true);
        session("checkout-seller", seller, "SELLER", "ACTIVE", "ACTIVE", true, true);
        session("checkout-other-seller", secondSeller, "SELLER", "ACTIVE", "ACTIVE", true, true);

        String paid = wire(UUID.randomUUID().toString(), "checkout.paid", "order-service", checkout,
                Map.of("checkoutSessionId", checkout, "paymentId", UUID.randomUUID(), "customerId", customer,
                        "source", "CART", "orders", List.of(
                                Map.of("orderId", order, "sellerId", seller, "sellerName", "Shop A", "totalAmountVnd", 100),
                                Map.of("orderId", secondOrder, "sellerId", secondSeller, "sellerName", "Shop B", "totalAmountVnd", 200))));
        String failedId = UUID.randomUUID().toString();
        for (String body : List.of(paid, paid,
                wire(UUID.randomUUID().toString(), "order.packing", "order-service", order,
                        Map.of("orderId", order, "sellerId", seller)),
                wire(UUID.randomUUID().toString(), "checkout.closed", "order-service", expired,
                        Map.of("checkoutSessionId", expired, "customerId", customer, "closeReason", "EXPIRED")),
                wire(failedId, "checkout.closed", "order-service", failed,
                        Map.of("checkoutSessionId", failed, "customerId", customer, "closeReason", "PAYMENT_FAILED")))) {
            kafka.send("checkout-order-events", customer.toString(), body).get(30, TimeUnit.SECONDS);
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline && jdbc.queryForObject(
                "SELECT count(*) FROM notification_inbox WHERE event_id=? AND state='APPLIED'", Long.class, failedId) == 0) {
            Thread.sleep(100);
        }
        var customerResponse = mvc.perform(get("/api/v1/notifications/me")
                        .header("Authorization", "Bearer checkout-customer"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.meta.totalItems").value(3)).andReturn();
        assertThat(customerResponse.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                .contains("CHECKOUT_PAID", "CHECKOUT_EXPIRED", "PAYMENT_FAILED", "Shop A", "Shop B", "300đ");
        var sellerResponse = mvc.perform(get("/api/v1/notifications/me")
                        .header("Authorization", "Bearer checkout-seller"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.meta.totalItems").value(1)).andReturn();
        assertThat(sellerResponse.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                .contains("NEW_ORDER", order.toString(), "Shop A").doesNotContain(secondOrder.toString(), "Shop B");
        var secondSellerResponse = mvc.perform(get("/api/v1/notifications/me")
                        .header("Authorization", "Bearer checkout-other-seller"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.meta.totalItems").value(1)).andReturn();
        assertThat(secondSellerResponse.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                .contains("NEW_ORDER", secondOrder.toString(), "Shop B").doesNotContain(order.toString(), "Shop A");
    }

    @Test
    void paymentTopicNotifiesOnlyTheOwnerForSuccessAndExhaustedRefunds() throws Exception {
        UUID customer = UUID.randomUUID(), order = UUID.randomUUID(), checkout = UUID.randomUUID();
        UUID payment = UUID.randomUUID(), orderRefund = UUID.randomUUID(), fullRefund = UUID.randomUUID();
        session("refund-owner", customer, "CUSTOMER", "ACTIVE", "ACTIVE", true, true);
        session("refund-other", UUID.randomUUID(), "CUSTOMER", "ACTIVE", "ACTIVE", true, true);
        Map<String,Object> orderResult = Map.of("refundId", orderRefund, "paymentId", payment,
                "checkoutSessionId", checkout, "customerId", customer, "orderId", order, "scope", "ORDER", "amountVnd", 200);
        var failure = new HashMap<String,Object>(Map.of("refundId", fullRefund, "paymentId", UUID.randomUUID(),
                "checkoutSessionId", UUID.randomUUID(), "customerId", customer, "scope", "FULL_CHECKOUT",
                "amountVnd", 900, "retryCycle", 0, "retryCount", 0, "retryExhausted", false));
        failure.put("orderId", null);
        String early = wire(UUID.randomUUID().toString(), "refund.failed", "payment-service", fullRefund, failure);
        failure.put("retryExhausted", true);
        failure.put("retryCount", 3);
        String exhausted = wire(UUID.randomUUID().toString(), "refund.failed", "payment-service", fullRefund, failure);
        String success = wire(UUID.randomUUID().toString(), "refund.succeeded", "payment-service", orderRefund, orderResult);
        String last = UUID.randomUUID().toString();
        for (String body : List.of(early, exhausted,
                wire(UUID.randomUUID().toString(), "refund.failed", "payment-service", fullRefund, failure),
                success, success, wire(last, "payment.succeeded", "payment-service", payment, Map.of("paymentId", payment)))) {
            kafka.send("payment-refund-events", customer.toString(), body).get(30, TimeUnit.SECONDS);
        }
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline && jdbc.queryForObject(
                "SELECT count(*) FROM notification_inbox WHERE event_id=? AND state='APPLIED'", Long.class, last) == 0) {
            Thread.sleep(100);
        }
        var response = mvc.perform(get("/api/v1/notifications/me").header("Authorization", "Bearer refund-owner"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.meta.totalItems").value(2)).andReturn();
        assertThat(response.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                .contains("REFUND_SUCCEEDED", order.toString(), "REFUND_RETRY_REQUIRED", fullRefund.toString(),
                        "chu kỳ 1", "Giả lập");
        mvc.perform(get("/api/v1/notifications/me").header("Authorization", "Bearer refund-other"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
    }

    private String wire(String id, String type, String producer, UUID aggregate, Map<String,Object> payload) {
        return json.writeValueAsString(Map.of("eventId", id, "eventType", type, "producer", producer,
                "aggregateId", aggregate, "version", 1, "occurredAt", NOW.toString(), "payload", payload));
    }

    @Test
    void identityFailureRetainsMessageUntilRecoveryWithoutLoggingPayload(CapturedOutput output) throws Exception {
        UUID seller = UUID.randomUUID();
        RECIPIENTS.put(seller, "UNAVAILABLE_ACCOUNT_TYPE");
        String eventId = UUID.randomUUID().toString();
        String marker = "do-not-log-" + UUID.randomUUID();
        String body = json.writeValueAsString(Map.of("eventId", eventId, "eventType", "seller.approved",
                "producer", "identity-service", "aggregateId", seller, "version", 1,
                "occurredAt", NOW.toString(),
                "payload", Map.of("userId", seller, "sellerId", seller, "reason", marker)));
        kafka.send("seller.approved", seller.toString(), body).get(30, TimeUnit.SECONDS);
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline && !output.getAll().contains("Notification delivery awaiting retry")) {
            Thread.sleep(100);
        }
        assertThat(output.getAll()).contains("Notification delivery awaiting retry").doesNotContain(marker);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notifications WHERE recipient_user_id=?",
                Long.class, seller)).isZero();
        RECIPIENTS.put(seller, "SELLER");
        deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline && jdbc.queryForObject(
                "SELECT count(*) FROM notification_inbox WHERE event_id=? AND state='APPLIED'", Long.class, eventId) == 0) {
            Thread.sleep(100);
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notifications WHERE recipient_user_id=?",
                Long.class, seller)).isEqualTo(1);
        assertThat(output.getAll()).doesNotContain(marker);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class Broker {
        @Bean @ServiceConnection
        KafkaContainer kafkaContainer() { return new KafkaContainer("apache/kafka-native:3.8.0"); }
    }
}
