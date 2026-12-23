package com.example.payment_service;

import static com.example.payment_service.client.GatewayStatus.FAILED;
import static com.example.payment_service.client.GatewayStatus.PENDING;
import static com.example.payment_service.client.GatewayStatus.SUCCESS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.example.payment_service.client.PaymentGateway;
import com.example.payment_service.client.ProviderContracts.CreatePaymentRequest;
import com.example.payment_service.client.ProviderContracts.CreateRefundRequest;
import com.example.payment_service.client.ProviderContracts.PaymentProviderContext;
import com.example.payment_service.client.ProviderContracts.PaymentQueryRequest;
import com.example.payment_service.client.ProviderContracts.RefundProviderContext;
import com.example.payment_service.client.ProviderHttpGateway.ProviderHttpException;
import com.example.payment_service.client.ProviderHttpGateway.UncertainResultException;
import com.example.payment_service.client.vnpay.VnpayPaymentGateway;
import com.example.payment_service.client.vnpay.VnpayProperties;
import com.example.payment_service.client.vnpay.VnpaySigner;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class VnpayGatewayContractTests {
    private static final String TMN = "DEMOV210";
    private static final String SECRET = "SANDBOXSECRET0123456789ABCDEF0123456789";
    private static final Instant NOW = Instant.parse("2026-12-23T03:00:00Z"); // 10:00:00 GMT+7
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Test
    void buildsSignedSandboxPaymentUrlWithVietnamTimezoneAndRejectsOutOfRangeAmounts() {
        var props = properties(URI.create("http://127.0.0.1:19999/merchant_webapi/api/transaction"));
        var gateway = new VnpayPaymentGateway(props, Clock.fixed(NOW, ZoneOffset.UTC));
        UUID paymentId = UUID.randomUUID();
        UUID checkoutId = UUID.randomUUID();
        Instant expiresAt = NOW.plusSeconds(900); // 10:15:00 GMT+7

        var response = gateway.createPayment(
                new CreatePaymentRequest(paymentId, checkoutId, 55_000L, "VND", expiresAt),
                new PaymentProviderContext("orderref123", "20261223100000", null));

        assertThat(gateway.providerName()).isEqualTo(PaymentGateway.VNPAY);
        assertThat(gateway.isSimulated()).isTrue();
        assertThat(gateway.supportsAttemptQuery()).isFalse();
        assertThat(response.providerTransactionId()).isNull();
        assertThat(response.status()).isEqualTo(PENDING);
        assertThat(response.paymentUrl()).startsWith("https://sandbox.vnpayment.vn/paymentv2/vpcpay.html?");

        Map<String, String> params = VnpaySigner.parseRawQueryParams(URI.create(response.paymentUrl()).getRawQuery());
        assertThat(VnpaySigner.verifyQueryParams(params, SECRET)).isTrue();
        assertThat(params.get("vnp_TmnCode")).isEqualTo(TMN);
        assertThat(params.get("vnp_Amount")).isEqualTo("5500000");
        assertThat(params.get("vnp_TxnRef")).isEqualTo("orderref123");
        assertThat(params.get("vnp_CreateDate")).isEqualTo("20261223100000");
        assertThat(params.get("vnp_ExpireDate")).isEqualTo("20261223101500");
        assertThat(params.get("vnp_ReturnUrl")).isEqualTo("http://localhost:5173/checkout/" + checkoutId);

        assertThatThrownBy(() -> gateway.createPayment(
                new CreatePaymentRequest(UUID.randomUUID(), checkoutId, 4_999L, "VND", expiresAt), null))
                .isInstanceOf(ProviderHttpException.class);
    }

    @Test
    void queryDrMaps91Pending00Success02FailedAndRejectsInvalidSignature() throws Exception {
        AtomicReference<Map<String, String>> nextReply = new AtomicReference<>();
        AtomicReference<JsonNode> lastRequest = new AtomicReference<>();
        HttpServer server = startMockApi(lastRequest, nextReply);
        try {
            var gateway = new VnpayPaymentGateway(properties(apiUri(server)), Clock.fixed(NOW, ZoneOffset.UTC));
            UUID paymentId = UUID.randomUUID();
            var query = new PaymentQueryRequest(paymentId, "txnref01", "20261223100000", NOW.plusSeconds(900), 55_000L, "VND");

            // 91 -> PENDING
            nextReply.set(signedQueryReply("r1", "91", "Not found", "txnref01", "5500000", "", "", "0", "01", "01"));
            var notFound = gateway.queryPayment(query);
            assertThat(notFound.status()).isEqualTo(PENDING);
            assertThat(notFound.providerTransactionId()).isNull();
            assertThat(lastRequest.get().path("vnp_Command").asString()).isEqualTo("querydr");
            assertThat(lastRequest.get().path("vnp_TransactionDate").asString()).isEqualTo("20261223100000");

            // 00 / 00 -> SUCCESS
            nextReply.set(signedQueryReply("r2", "00", "Success", "txnref01", "5500000", "NCB", "20261223100530", "14555001", "01", "00"));
            var succeeded = gateway.queryPayment(query);
            assertThat(succeeded.status()).isEqualTo(SUCCESS);
            assertThat(succeeded.providerTransactionId()).isEqualTo("14555001");
            assertThat(succeeded.amountVnd()).isEqualTo(55_000L);
            assertThat(succeeded.completedAt()).isEqualTo(Instant.parse("2026-12-23T03:05:30Z"));

            // 00 / 02 -> FAILED
            nextReply.set(signedQueryReply("r3", "00", "Failed", "txnref01", "5500000", "NCB", "20261223100600", "0", "01", "02"));
            var failed = gateway.queryPayment(query);
            assertThat(failed.status()).isEqualTo(FAILED);
            assertThat(failed.providerTransactionId()).isNull();
            assertThat(failed.errorCode()).isEqualTo("VNPAY_STATUS_02");

            // Bad signature -> UncertainResultException
            var bad = new LinkedHashMap<>(signedQueryReply("r4", "00", "Success", "txnref01", "5500000", "NCB", "20261223100530", "14555001", "01", "00"));
            bad.put("vnp_SecureHash", "0".repeat(128));
            nextReply.set(bad);
            assertThatThrownBy(() -> gateway.queryPayment(query)).isInstanceOf(UncertainResultException.class);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void refundSelects02Or03AndMapsSuccessDefiniteFailAnd94Uncertain() throws Exception {
        AtomicReference<Map<String, String>> nextReply = new AtomicReference<>();
        AtomicReference<JsonNode> lastRequest = new AtomicReference<>();
        HttpServer server = startMockApi(lastRequest, nextReply);
        try {
            var gateway = new VnpayPaymentGateway(properties(apiUri(server)), Clock.fixed(NOW, ZoneOffset.UTC));
            UUID paymentId = UUID.randomUUID();
            UUID refundId = UUID.randomUUID();
            UUID attemptId = UUID.randomUUID();

            // Partial ORDER refund -> vnp_TransactionType = 03
            nextReply.set(signedRefundReply("rf1", "00", "Success", "txnref02", "2000000", "14999001", "03", "05"));
            var partial = gateway.createRefund(
                    new CreateRefundRequest(refundId, attemptId, paymentId, "14555001", 20_000L, "VND"),
                    new RefundProviderContext(55_000L, "ORDER", "txnref02", "20261223100000", "req01", "20261223101000", "system"));
            assertThat(partial.status()).isEqualTo(SUCCESS);
            assertThat(partial.providerRefundId()).isEqualTo("14999001");
            assertThat(lastRequest.get().path("vnp_TransactionType").asString()).isEqualTo("03");
            assertThat(lastRequest.get().path("vnp_Amount").asString()).isEqualTo("2000000");

            // FULL_CHECKOUT refund -> vnp_TransactionType = 02, response 95 -> FAILED
            nextReply.set(signedRefundReply("rf2", "95", "Rejected", "txnref02", "5500000", "0", "02", "09"));
            var failed = gateway.createRefund(
                    new CreateRefundRequest(refundId, UUID.randomUUID(), paymentId, "14555001", 55_000L, "VND"),
                    new RefundProviderContext(55_000L, "FULL_CHECKOUT", "txnref02", "20261223100000", "req02", "20261223101100", "system"));
            assertThat(failed.status()).isEqualTo(FAILED);
            assertThat(failed.errorCode()).isEqualTo("VNPAY_REFUND_09");
            assertThat(lastRequest.get().path("vnp_TransactionType").asString()).isEqualTo("02");

            // 94 duplicate/processing -> UncertainResultException
            nextReply.set(signedRefundReply("rf3", "94", "Duplicate", "txnref02", "2000000", "0", "03", "05"));
            assertThatThrownBy(() -> gateway.createRefund(
                    new CreateRefundRequest(refundId, UUID.randomUUID(), paymentId, "14555001", 20_000L, "VND"),
                    new RefundProviderContext(55_000L, "ORDER", "txnref02", "20261223100000", "req03", "20261223101200", "system")))
                    .isInstanceOf(UncertainResultException.class);
        } finally {
            server.stop(0);
        }
    }

    private static VnpayProperties properties(URI apiUrl) {
        return new VnpayProperties(TMN, SECRET, VnpayProperties.DEFAULT_SANDBOX_PAY_URL, apiUrl,
                "http://localhost:5173/checkout", null, "2.1.0", "other", "vn", "127.0.0.1",
                Duration.ofSeconds(3), true, true);
    }

    private static URI apiUri(HttpServer server) {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/merchant_webapi/api/transaction");
    }

    private static HttpServer startMockApi(AtomicReference<JsonNode> lastRequest,
            AtomicReference<Map<String, String>> nextReply) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/merchant_webapi/api/transaction", exchange -> {
            try (exchange) {
                byte[] body = exchange.getRequestBody().readAllBytes();
                lastRequest.set(JSON.readTree(body));
                byte[] response = JSON.writeValueAsBytes(nextReply.get());
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        return server;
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
}
