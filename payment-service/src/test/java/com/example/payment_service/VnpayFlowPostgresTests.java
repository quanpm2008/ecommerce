package com.example.payment_service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.example.payment_service.client.OrderCheckoutPayableClient.Envelope;
import com.example.payment_service.client.OrderCheckoutPayableClient.Order;
import com.example.payment_service.client.OrderCheckoutPayableClient.Payable;
import com.example.payment_service.client.PaymentGateway;
import com.example.payment_service.client.vnpay.VnpaySigner;
import com.example.payment_service.entity.Payment;
import com.example.payment_service.entity.PaymentStatus;
import com.example.payment_service.entity.Refund;
import com.example.payment_service.entity.RefundReason;
import com.example.payment_service.entity.RefundScope;
import com.example.payment_service.entity.RefundStatus;
import com.example.payment_service.repository.PaymentRepository;
import com.example.payment_service.repository.RefundAttemptRepository;
import com.example.payment_service.repository.RefundRepository;
import com.example.payment_service.repository.RefundWorkRepository;
import com.example.payment_service.service.FullCheckoutRefundService;
import com.example.payment_service.service.PaymentCollectionJob;
import com.example.payment_service.service.PaymentCollectionService;
import com.example.payment_service.service.PaymentOutcomeService;
import com.sun.net.httpserver.HttpServer;

import org.testcontainers.containers.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "eureka.client.enabled=false",
        "payment.provider.type=vnpay",
        "payment.provider.environment=SANDBOX",
        "payment.vnpay.tmn-code=DEMOV210",
        "payment.vnpay.hash-secret=VNPAYTESTSECRET0123456789ABCDEF0123456789",
        "payment.vnpay.return-url-base=http://localhost:5173/checkout",
        "payment.vnpay.simulated=true",
        "payment.vnpay.allow-insecure-http=true",
        "payment.internal.order-token=test-order",
        "payment.order.credential=test-payment",
        "payment.collection.initial-delay=3600000",
        "payment.refund.initial-delay=3600000",
        "payment.refund.query-interval=60s"
})
class VnpayFlowPostgresTests {
    private static final String TMN = "DEMOV210";
    private static final String SECRET = "VNPAYTESTSECRET0123456789ABCDEF0123456789";
    private static final Instant START = Instant.parse("2026-12-23T03:00:00Z"); // 10:00:00 GMT+7
    private static final MutableClock CLOCK = new MutableClock(START);
    private static final JsonMapper JSON = JsonMapper.builder().findAndAddModules().build();
    private static final HttpClient HTTP = HttpClient.newHttpClient();
    private static final ConcurrentHashMap<UUID, Payable> PAYABLES = new ConcurrentHashMap<>();
    private static final AtomicReference<Map<String, String>> NEXT_VNPAY_API_REPLY = new AtomicReference<>();
    private static final AtomicReference<JsonNode> LAST_VNPAY_API_REQUEST = new AtomicReference<>();

    private static final PostgreSQLContainer<?> POSTGRES;
    private static final HttpServer ORDER_SERVER;
    private static final HttpServer VNPAY_API_SERVER;

    static {
        POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine");
        POSTGRES.start();
        try {
            ORDER_SERVER = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            ORDER_SERVER.createContext("/internal/v1/orders/checkout-sessions/", exchange -> {
                try (exchange) {
                    String path = exchange.getRequestURI().getPath();
                    String id = path.substring("/internal/v1/orders/checkout-sessions/".length(), path.length() - "/payable".length());
                    Payable payable = PAYABLES.get(UUID.fromString(id));
                    if (payable == null) {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    byte[] body = JSON.writeValueAsBytes(new Envelope(payable));
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            ORDER_SERVER.start();

            VNPAY_API_SERVER = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            VNPAY_API_SERVER.createContext("/merchant_webapi/api/transaction", exchange -> {
                try (exchange) {
                    LAST_VNPAY_API_REQUEST.set(JSON.readTree(exchange.getRequestBody().readAllBytes()));
                    Map<String, String> reply = NEXT_VNPAY_API_REPLY.get();
                    if (reply == null) {
                        exchange.sendResponseHeaders(500, -1);
                        return;
                    }
                    byte[] body = JSON.writeValueAsBytes(reply);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                }
            });
            VNPAY_API_SERVER.start();
        } catch (IOException failure) {
            throw new UncheckedIOException(failure);
        }
    }

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("payment.order.base-url", () -> "http://127.0.0.1:" + ORDER_SERVER.getAddress().getPort());
        registry.add("payment.vnpay.api-url", () -> "http://127.0.0.1:" + VNPAY_API_SERVER.getAddress().getPort()
                + "/merchant_webapi/api/transaction");
    }

    @AfterAll
    static void stopServers() {
        ORDER_SERVER.stop(0);
        VNPAY_API_SERVER.stop(0);
        POSTGRES.stop();
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class ClockConfig {
        @Bean
        @Primary
        Clock testClock() {
            return CLOCK;
        }
    }

    @LocalServerPort int port;
    @Autowired PaymentCollectionService collections;
    @Autowired PaymentCollectionJob collectionJob;
    @Autowired PaymentOutcomeService outcomes;
    @Autowired FullCheckoutRefundService refundService;
    @Autowired PaymentRepository payments;
    @Autowired RefundRepository refunds;
    @Autowired RefundAttemptRepository attempts;
    @Autowired RefundWorkRepository refundWork;
    @Autowired JdbcClient jdbc;

    @BeforeEach
    void reset() {
        CLOCK.set(START);
        PAYABLES.clear();
        NEXT_VNPAY_API_REPLY.set(null);
        LAST_VNPAY_API_REQUEST.set(null);
        jdbc.sql("""
                TRUNCATE payment_refund_attempt_queries, payment_refund_attempts, payment_refund_work,
                         payment_refund_retry_request, refunds, payment_collection_observation,
                         payment_collection_work, payment_checkout_guard, payment_checkout_inbox,
                         provider_webhook_inbox, outbox_events, payments CASCADE
                """).update();
    }

    @Test
    void createsSignedVnpayUrlValidatesIpnMatrixAndHandlesIdempotentSuccess() throws Exception {
        UUID checkoutId = createPayableCheckout(65_000L);
        var view = collections.createOrGet(checkoutId);

        assertThat(view).isNotNull();
        assertThat(view.status()).isEqualTo(PaymentStatus.PENDING);
        assertThat(view.isSimulated()).isTrue();
        assertThat(view.providerTransactionId()).isNull();
        assertThat(view.paymentUrl()).startsWith("https://sandbox.vnpayment.vn/paymentv2/vpcpay.html?");

        Payment saved = payments.findByCheckoutSessionId(checkoutId).orElseThrow();
        assertThat(saved.getProvider()).isEqualTo(PaymentGateway.VNPAY);
        assertThat(saved.getProviderOrderRef()).isEqualTo(saved.getPaymentId().toString().replace("-", ""));
        assertThat(saved.getProviderCreateDate()).isEqualTo("20261223100000");

        // Invalid signature -> 97
        assertThat(callIpnRaw("vnp_TmnCode=" + TMN + "&vnp_TxnRef=" + saved.getProviderOrderRef()
                + "&vnp_Amount=6500000&vnp_ResponseCode=00&vnp_TransactionStatus=00&vnp_SecureHash=" + "0".repeat(128)))
                .isEqualTo("97");

        // Order not found -> 01
        assertThat(callSignedIpn(ipnParams("missingref", 65_000L, "00", "00", "14000001", "20261223100300")))
                .isEqualTo("01");

        // Invalid amount -> 04
        assertThat(callSignedIpn(ipnParams(saved.getProviderOrderRef(), 64_000L, "00", "00", "14000001", "20261223100300")))
                .isEqualTo("04");

        // Valid SUCCESS -> 00
        Map<String, String> validSuccess = ipnParams(saved.getProviderOrderRef(), 65_000L, "00", "00", "14000001", "20261223100300");
        assertThat(callSignedIpn(validSuccess)).isEqualTo("00");

        // Duplicate IPN -> 02, single outbox event
        assertThat(callSignedIpn(validSuccess)).isEqualTo("02");

        Payment updated = payments.findByCheckoutSessionId(checkoutId).orElseThrow();
        assertThat(updated.getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(updated.getProviderTransactionId()).isEqualTo("14000001");
        assertThat(updated.getPaymentUrl()).isNull();
        assertThat(outboxCount(updated.getPaymentId(), "payment.succeeded")).isEqualTo(1L);
    }

    @Test
    void signedBrowserReturnAppliesSuccessAndRedirectsToFrontendCheckoutPage() throws Exception {
        UUID checkoutId = createPayableCheckout(75_000L);
        collections.createOrGet(checkoutId);
        Payment saved = payments.findByCheckoutSessionId(checkoutId).orElseThrow();

        String query = VnpaySigner.buildSignedQuery(
                ipnParams(saved.getProviderOrderRef(), 75_000L, "00", "00", "14005555", "20261223100400"), SECRET);
        URI uri = URI.create("http://127.0.0.1:" + port + "/api/v1/payments/webhooks/vnpay/return?" + query);
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(uri).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(302);
        assertThat(response.headers().firstValue("Location"))
                .hasValue("http://localhost:5173/checkout/" + checkoutId);
        Payment updated = payments.findByCheckoutSessionId(checkoutId).orElseThrow();
        assertThat(updated.getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(updated.getProviderTransactionId()).isEqualTo("14005555");
        assertThat(outboxCount(updated.getPaymentId(), "payment.succeeded")).isEqualTo(1L);
    }

    @Test
    void multipleCancelledVnpayPaymentsWithZeroTransactionNoDoNotViolateUniqueConstraint() throws Exception {
        UUID firstCheckout = createPayableCheckout(25_000L);
        UUID secondCheckout = createPayableCheckout(30_000L);
        collections.createOrGet(firstCheckout);
        collections.createOrGet(secondCheckout);

        Payment first = payments.findByCheckoutSessionId(firstCheckout).orElseThrow();
        Payment second = payments.findByCheckoutSessionId(secondCheckout).orElseThrow();

        assertThat(callSignedIpn(ipnParams(first.getProviderOrderRef(), 25_000L, "24", "02", "0", "20261223100200")))
                .isEqualTo("00");
        assertThat(callSignedIpn(ipnParams(second.getProviderOrderRef(), 30_000L, "24", "02", "0", "20261223100205")))
                .isEqualTo("00");

        Payment firstReloaded = payments.findByCheckoutSessionId(firstCheckout).orElseThrow();
        Payment secondReloaded = payments.findByCheckoutSessionId(secondCheckout).orElseThrow();
        assertThat(firstReloaded.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(firstReloaded.getProviderTransactionId()).isNull();
        assertThat(firstReloaded.getErrorCode()).isEqualTo("VNPAY_24");
        assertThat(secondReloaded.getStatus()).isEqualTo(PaymentStatus.FAILED);
        assertThat(secondReloaded.getProviderTransactionId()).isNull();
        assertThat(outboxCount(firstReloaded.getPaymentId(), "payment.failed")).isEqualTo(1L);
        assertThat(outboxCount(secondReloaded.getPaymentId(), "payment.failed")).isEqualTo(1L);
    }

    @Test
    void queryDrFallbackKeepsPendingOn91AndRecoversSuccessWhenIpnIsMissed() {
        UUID checkoutId = createPayableCheckout(80_000L);
        collections.createOrGet(checkoutId);
        Payment payment = payments.findByCheckoutSessionId(checkoutId).orElseThrow();

        // Advance past initial 30s VNPay backoff; VNPay returns 91 (customer hasn't paid yet)
        CLOCK.set(START.plusSeconds(31));
        NEXT_VNPAY_API_REPLY.set(signedQueryReply("q1", "91", "Not found", payment.getProviderOrderRef(),
                "8000000", "", "", "0", "01", "01"));
        collectionJob.runOnce();
        assertThat(payments.findById(payment.getPaymentId()).orElseThrow().getStatus()).isEqualTo(PaymentStatus.PENDING);

        // Next backoff (+60s): VNPay returns 00/00 -> Payment becomes SUCCESS
        CLOCK.set(START.plusSeconds(95));
        NEXT_VNPAY_API_REPLY.set(signedQueryReply("q2", "00", "Success", payment.getProviderOrderRef(),
                "8000000", "NCB", "20261223100120", "14008888", "01", "00"));
        collectionJob.runOnce();

        Payment updated = payments.findById(payment.getPaymentId()).orElseThrow();
        assertThat(updated.getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(updated.getProviderTransactionId()).isEqualTo("14008888");
        assertThat(outboxCount(updated.getPaymentId(), "payment.succeeded")).isEqualTo(1L);
    }

    @Test
    void lateSuccessAfterCheckoutClosedSchedulesFullCheckoutRefundEvenAfterExpiresAt() throws Exception {
        UUID checkoutId = createPayableCheckout(90_000L);
        collections.createOrGet(checkoutId);
        Payment payment = payments.findByCheckoutSessionId(checkoutId).orElseThrow();

        outcomes.checkoutClosed(UUID.randomUUID(), checkoutId, payment.getCustomerId(), 1L, START.plusSeconds(901));
        // vnp_PayDate = 10:15:05 GMT+7 (5 seconds past expiresAt 10:15:00)
        assertThat(callSignedIpn(ipnParams(payment.getProviderOrderRef(), 90_000L, "00", "00", "14007777", "20261223101505")))
                .isEqualTo("00");

        Payment updated = payments.findById(payment.getPaymentId()).orElseThrow();
        assertThat(updated.getStatus()).isEqualTo(PaymentStatus.SUCCESS);
        assertThat(outboxCount(updated.getPaymentId(), "payment.succeeded")).isZero();
        var fullRefund = refunds.findByPaymentIdAndScope(updated.getPaymentId(), RefundScope.FULL_CHECKOUT).orElseThrow();
        assertThat(fullRefund.getAmountVnd()).isEqualTo(90_000L);
        assertThat(fullRefund.getStatus()).isEqualTo(RefundStatus.PENDING);
    }

    @Test
    void vnpayRefundSupportsPartialSuccessDefiniteFailureRetryAndHoldForReviewOn94() throws Exception {
        UUID checkoutId = createPayableCheckout(100_000L);
        collections.createOrGet(checkoutId);
        Payment payment = payments.findByCheckoutSessionId(checkoutId).orElseThrow();
        assertThat(callSignedIpn(ipnParams(payment.getProviderOrderRef(), 100_000L, "00", "00", "14006666", "20261223100200")))
                .isEqualTo("00");

        // Order 1: definite failure (95) -> retry after 1 min -> success (00) with partial type 03
        UUID order1 = UUID.randomUUID();
        Refund refund1 = refunds.saveAndFlush(Refund.createOrderRefund(
                payment.getPaymentId(), order1, 40_000L, RefundReason.CUSTOMER_CANCEL, "order:" + order1));
        jdbc.sql("INSERT INTO payment_refund_work(refund_id, next_run_at) VALUES (?, ?)")
                .params(refund1.getRefundId(), java.sql.Timestamp.from(START)).update();

        NEXT_VNPAY_API_REPLY.set(signedRefundReply("rf-fail", "95", "Rejected", payment.getProviderOrderRef(),
                "4000000", "0", "03", "09"));
        refundService.process(refund1.getRefundId());
        Refund afterFail = refunds.findById(refund1.getRefundId()).orElseThrow();
        assertThat(afterFail.getStatus()).isEqualTo(RefundStatus.FAILED);
        assertThat(refundWork.isHeldForReview(refund1.getRefundId())).isFalse();

        CLOCK.set(START.plusSeconds(61));
        NEXT_VNPAY_API_REPLY.set(signedRefundReply("rf-ok", "00", "Success", payment.getProviderOrderRef(),
                "4000000", "14990001", "03", "05"));
        refundService.process(refund1.getRefundId());
        Refund afterSuccess = refunds.findById(refund1.getRefundId()).orElseThrow();
        assertThat(afterSuccess.getStatus()).isEqualTo(RefundStatus.SUCCESS);
        assertThat(afterSuccess.getProviderRefundId()).isEqualTo("14990001");
        assertThat(LAST_VNPAY_API_REQUEST.get().path("vnp_TransactionType").asString()).isEqualTo("03");
        assertThat(outboxCount(refund1.getRefundId(), "refund.succeeded")).isEqualTo(1L);

        // Order 2: VNPay returns 94 (uncertain/duplicate) -> held for MANUAL_REVIEW, no auto retry!
        UUID order2 = UUID.randomUUID();
        Refund refund2 = refunds.saveAndFlush(Refund.createOrderRefund(
                payment.getPaymentId(), order2, 60_000L, RefundReason.SELLER_REJECT, "order:" + order2));
        jdbc.sql("INSERT INTO payment_refund_work(refund_id, next_run_at) VALUES (?, ?)")
                .params(refund2.getRefundId(), java.sql.Timestamp.from(CLOCK.instant())).update();

        NEXT_VNPAY_API_REPLY.set(signedRefundReply("rf-94", "94", "Duplicate", payment.getProviderOrderRef(),
                "6000000", "0", "03", "05"));
        refundService.process(refund2.getRefundId());
        assertThat(refundWork.isHeldForReview(refund2.getRefundId())).isTrue();
        assertThat(refundWork.due(CLOCK.instant().plusSeconds(3600))).doesNotContain(refund2.getRefundId());
        assertThat(attempts.findFirstByRefundIdOrderByRetryCycleDescAttemptNumberDesc(refund2.getRefundId()))
                .isPresent();
    }

    private UUID createPayableCheckout(long amountVnd) {
        UUID checkoutId = UUID.randomUUID();
        UUID customerId = UUID.randomUUID();
        PAYABLES.put(checkoutId, new Payable(customerId, "AWAITING_PAYMENT",
                START.plusSeconds(900), amountVnd, List.of(new Order(UUID.randomUUID(), "AWAITING_PAYMENT"))));
        return checkoutId;
    }

    private String callSignedIpn(Map<String, String> params) throws Exception {
        return callIpnRaw(VnpaySigner.buildSignedQuery(params, SECRET));
    }

    private String callIpnRaw(String rawQuery) throws Exception {
        URI uri = URI.create("http://127.0.0.1:" + port + "/api/v1/payments/webhooks/vnpay/ipn?" + rawQuery);
        HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(uri).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        return JSON.readTree(response.body()).path("RspCode").asString();
    }

    private long outboxCount(UUID aggregateId, String eventType) {
        return jdbc.sql("SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND event_type = ?")
                .params(aggregateId, eventType).query(Long.class).single();
    }

    private static Map<String, String> ipnParams(String txnRef, long amountVnd, String responseCode,
            String txStatus, String txNo, String payDate) {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("vnp_TmnCode", TMN);
        map.put("vnp_Amount", String.valueOf(amountVnd * 100L));
        map.put("vnp_BankCode", "NCB");
        map.put("vnp_OrderInfo", "Thanh toan phien test");
        map.put("vnp_PayDate", payDate);
        map.put("vnp_ResponseCode", responseCode);
        map.put("vnp_TransactionNo", txNo);
        map.put("vnp_TransactionStatus", txStatus);
        map.put("vnp_TxnRef", txnRef);
        return map;
    }

    private static Map<String, String> signedQueryReply(String respId, String respCode, String msg, String txnRef,
            String amount, String bankCode, String payDate, String txNo, String txType, String txStatus) {
        String orderInfo = "Truy van " + txnRef;
        String hash = VnpaySigner.signPipe(SECRET,
                respId, "querydr", respCode, msg, TMN, txnRef, amount, bankCode, payDate, txNo, txType, txStatus, orderInfo, "", "");
        Map<String, String> map = new LinkedHashMap<>();
        map.put("vnp_ResponseId", respId);
        map.put("vnp_Command", "querydr");
        map.put("vnp_ResponseCode", respCode);
        map.put("vnp_Message", msg);
        map.put("vnp_TmnCode", TMN);
        map.put("vnp_TxnRef", txnRef);
        map.put("vnp_Amount", amount);
        map.put("vnp_BankCode", bankCode);
        map.put("vnp_PayDate", payDate);
        map.put("vnp_TransactionNo", txNo);
        map.put("vnp_TransactionType", txType);
        map.put("vnp_TransactionStatus", txStatus);
        map.put("vnp_OrderInfo", orderInfo);
        map.put("vnp_PromotionCode", "");
        map.put("vnp_PromotionAmount", "");
        map.put("vnp_SecureHash", hash);
        return map;
    }

    private static Map<String, String> signedRefundReply(String respId, String respCode, String msg, String txnRef,
            String amount, String txNo, String txType, String txStatus) {
        String orderInfo = "Hoan tien " + txnRef;
        String hash = VnpaySigner.signPipe(SECRET,
                respId, "refund", respCode, msg, TMN, txnRef, amount, txNo, txType, txStatus, orderInfo);
        Map<String, String> map = new LinkedHashMap<>();
        map.put("vnp_ResponseId", respId);
        map.put("vnp_Command", "refund");
        map.put("vnp_ResponseCode", respCode);
        map.put("vnp_Message", msg);
        map.put("vnp_TmnCode", TMN);
        map.put("vnp_TxnRef", txnRef);
        map.put("vnp_Amount", amount);
        map.put("vnp_TransactionNo", txNo);
        map.put("vnp_TransactionType", txType);
        map.put("vnp_TransactionStatus", txStatus);
        map.put("vnp_OrderInfo", orderInfo);
        map.put("vnp_SecureHash", hash);
        return map;
    }

    private static final class MutableClock extends Clock {
        private volatile Instant current;

        MutableClock(Instant initial) {
            this.current = initial;
        }

        void set(Instant next) {
            this.current = next;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }
}
