package com.example.payment_service.client.vnpay;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import com.example.payment_service.client.GatewayStatus;
import com.example.payment_service.client.PaymentGateway;
import com.example.payment_service.client.ProviderContracts.CreatePaymentRequest;
import com.example.payment_service.client.ProviderContracts.CreatePaymentResponse;
import com.example.payment_service.client.ProviderContracts.CreateRefundRequest;
import com.example.payment_service.client.ProviderContracts.PaymentProviderContext;
import com.example.payment_service.client.ProviderContracts.PaymentQueryRequest;
import com.example.payment_service.client.ProviderContracts.PaymentQueryResponse;
import com.example.payment_service.client.ProviderContracts.RefundProviderContext;
import com.example.payment_service.client.ProviderContracts.RefundResponse;
import com.example.payment_service.client.ProviderHttpGateway.ProviderHttpException;
import com.example.payment_service.client.ProviderHttpGateway.UncertainResultException;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

public final class VnpayPaymentGateway implements PaymentGateway {
    public static final ZoneId VIETNAM_ZONE = ZoneId.of("Asia/Ho_Chi_Minh");
    public static final DateTimeFormatter VNPAY_DATE = DateTimeFormatter.ofPattern("yyyyMMddHHmmss").withZone(VIETNAM_ZONE);
    public static final long MIN_AMOUNT_VND = 5_000L;
    public static final long MAX_AMOUNT_VND_EXCLUSIVE = 1_000_000_000L;

    private static final int[] VNPAY_POLL_BACKOFF_SECONDS = {30, 60, 120, 180};
    private static final Set<String> QUERY_FAILED_STATUSES = Set.of("02", "04", "07");
    private static final Set<String> REFUND_DEFINITE_FAIL_CODES = Set.of("02", "03", "04", "91", "95", "97", "99");

    private final VnpayProperties properties;
    private final Clock clock;
    private final RestClient apiClient;
    private final JsonMapper json = JsonMapper.builder().build();

    public VnpayPaymentGateway(VnpayProperties properties, Clock clock) {
        this.properties = Objects.requireNonNull(properties, "properties");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.properties.validateConfigured();
        var requestFactory = new JdkClientHttpRequestFactory(HttpClient.newBuilder()
                .connectTimeout(properties.timeout())
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
        requestFactory.setReadTimeout(properties.timeout());
        this.apiClient = RestClient.builder()
                .requestFactory(requestFactory)
                .build();
    }

    @Override
    public String providerName() {
        return PaymentGateway.VNPAY;
    }

    @Override
    public boolean isSimulated() {
        return properties.isSimulated();
    }

    @Override
    public boolean supportsAttemptQuery() {
        return false;
    }

    @Override
    public int[] pollBackoffSeconds() {
        return VNPAY_POLL_BACKOFF_SECONDS.clone();
    }

    @Override
    public CreatePaymentResponse createPayment(CreatePaymentRequest request) {
        return createPayment(request, null);
    }

    @Override
    public CreatePaymentResponse createPayment(CreatePaymentRequest request, PaymentProviderContext context) {
        if (request.amountVnd() < MIN_AMOUNT_VND || request.amountVnd() >= MAX_AMOUNT_VND_EXCLUSIVE) {
            throw new ProviderHttpException(400);
        }
        String txnRef = context != null && !isBlank(context.providerOrderRef())
                ? context.providerOrderRef()
                : request.paymentId().toString().replace("-", "");
        String createDate = context != null && !isBlank(context.providerCreateDate())
                ? context.providerCreateDate()
                : VNPAY_DATE.format(clock.instant());
        String expireDate = VNPAY_DATE.format(request.expiresAt());
        String ipAddr = context != null && !isBlank(context.clientIp()) ? context.clientIp() : properties.defaultIp();
        String returnUrl = !isBlank(properties.returnHandlerUrl())
                ? properties.returnHandlerUrl()
                : properties.returnUrlBase() + "/" + request.checkoutSessionId();

        Map<String, String> params = new LinkedHashMap<>();
        params.put("vnp_Version", properties.version());
        params.put("vnp_Command", "pay");
        params.put("vnp_TmnCode", properties.tmnCode());
        params.put("vnp_Amount", String.valueOf(Math.multiplyExact(request.amountVnd(), 100L)));
        params.put("vnp_CurrCode", "VND");
        params.put("vnp_TxnRef", txnRef);
        params.put("vnp_OrderInfo", "Thanh toan phien " + request.checkoutSessionId());
        params.put("vnp_OrderType", properties.orderType());
        params.put("vnp_Locale", properties.locale());
        params.put("vnp_ReturnUrl", returnUrl);
        params.put("vnp_IpAddr", ipAddr);
        params.put("vnp_CreateDate", createDate);
        params.put("vnp_ExpireDate", expireDate);

        String base = properties.payUrl().toString();
        String separator = base.contains("?") ? "&" : "?";
        String paymentUrl = base + separator + VnpaySigner.buildSignedQuery(params, properties.hashSecret());
        return new CreatePaymentResponse(null, GatewayStatus.PENDING, request.expiresAt(), paymentUrl);
    }

    @Override
    public PaymentQueryResponse queryPayment(UUID paymentId) {
        throw new UnsupportedOperationException("Use queryPayment(PaymentQueryRequest) for VNPay");
    }

    @Override
    public PaymentQueryResponse queryPayment(PaymentQueryRequest request) {
        String txnRef = !isBlank(request.providerOrderRef())
                ? request.providerOrderRef()
                : request.paymentId().toString().replace("-", "");
        String transactionDate = request.providerCreateDate();
        if (isBlank(transactionDate)) {
            throw new UncertainResultException("VNPay transaction create date is missing");
        }
        String requestId = UUID.randomUUID().toString().replace("-", "");
        String createDate = VNPAY_DATE.format(clock.instant());
        String orderInfo = "Truy van giao dich " + txnRef;
        String ipAddr = properties.defaultIp();
        String secureHash = VnpaySigner.signPipe(properties.hashSecret(),
                requestId, properties.version(), "querydr", properties.tmnCode(),
                txnRef, transactionDate, createDate, ipAddr, orderInfo);

        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("vnp_RequestId", requestId);
        payload.put("vnp_Version", properties.version());
        payload.put("vnp_Command", "querydr");
        payload.put("vnp_TmnCode", properties.tmnCode());
        payload.put("vnp_TxnRef", txnRef);
        payload.put("vnp_OrderInfo", orderInfo);
        payload.put("vnp_TransactionDate", transactionDate);
        payload.put("vnp_CreateDate", createDate);
        payload.put("vnp_IpAddr", ipAddr);
        payload.put("vnp_SecureHash", secureHash);

        JsonNode response = postTransaction(payload);
        String rawResponseCode = text(response, "vnp_ResponseCode");
        if (text(response, "vnp_SecureHash").isEmpty() && !rawResponseCode.isEmpty() && !"00".equals(rawResponseCode)) {
            throw new UncertainResultException("VNPay querydr returned unsigned error code: " + rawResponseCode);
        }
        if (!VnpaySigner.verifyQueryDrResponse(response, properties.hashSecret())) {
            throw new UncertainResultException("Invalid VNPay querydr signature");
        }
        String tmnCode = text(response, "vnp_TmnCode");
        if (!tmnCode.isEmpty() && !properties.tmnCode().equals(tmnCode)) {
            throw new UncertainResultException("VNPay querydr tmnCode mismatch");
        }
        String returnedTxnRef = text(response, "vnp_TxnRef");
        if (!returnedTxnRef.isEmpty() && !txnRef.equals(returnedTxnRef)) {
            throw new UncertainResultException("VNPay querydr txnRef mismatch");
        }

        String responseCode = text(response, "vnp_ResponseCode");
        if ("91".equals(responseCode)) {
            return new PaymentQueryResponse(null, request.amountVnd(), "VND", GatewayStatus.PENDING,
                    request.expiresAt(), null, null, null);
        }
        if (!"00".equals(responseCode)) {
            throw new UncertainResultException("VNPay querydr returned non-zero code: " + responseCode);
        }

        long amountVnd = parseAmountVnd(text(response, "vnp_Amount"), request.amountVnd());
        String txStatus = text(response, "vnp_TransactionStatus");
        String txNo = normalizeTransactionNo(text(response, "vnp_TransactionNo"));
        Instant completedAt = parseVnpayTimestamp(text(response, "vnp_PayDate"), clock.instant());

        if ("00".equals(txStatus)) {
            if (txNo == null) {
                throw new UncertainResultException("VNPay querydr SUCCESS missing vnp_TransactionNo");
            }
            return new PaymentQueryResponse(txNo, amountVnd, "VND", GatewayStatus.SUCCESS,
                    request.expiresAt(), null, completedAt, null);
        }
        if ("01".equals(txStatus) || txStatus.isEmpty()) {
            return new PaymentQueryResponse(txNo, amountVnd, "VND", GatewayStatus.PENDING,
                    request.expiresAt(), null, null, null);
        }
        if (QUERY_FAILED_STATUSES.contains(txStatus)) {
            return new PaymentQueryResponse(txNo, amountVnd, "VND", GatewayStatus.FAILED,
                    request.expiresAt(), null, completedAt, "VNPAY_STATUS_" + txStatus);
        }
        throw new UncertainResultException("Unexpected VNPay querydr transaction status: " + txStatus);
    }

    @Override
    public RefundResponse createRefund(CreateRefundRequest request) {
        return createRefund(request, null);
    }

    @Override
    public RefundResponse createRefund(CreateRefundRequest request, RefundProviderContext context) {
        if (context == null || isBlank(context.providerOrderRef()) || isBlank(context.providerTransactionDate())) {
            throw new UncertainResultException("VNPay refund metadata is missing");
        }
        String requestId = !isBlank(context.providerRequestId())
                ? context.providerRequestId()
                : request.attemptId().toString().replace("-", "");
        String createDate = !isBlank(context.providerCreateDate())
                ? context.providerCreateDate()
                : VNPAY_DATE.format(clock.instant());
        String transactionType = ("FULL_CHECKOUT".equals(context.scope())
                || request.amountVnd() == context.paymentAmountVnd()) ? "02" : "03";
        String txnRef = context.providerOrderRef();
        String amount = String.valueOf(Math.multiplyExact(request.amountVnd(), 100L));
        String transactionNo = request.providerTransactionId();
        String transactionDate = context.providerTransactionDate();
        String createBy = !isBlank(context.createdBy()) ? context.createdBy() : "system";
        String ipAddr = properties.defaultIp();
        String orderInfo = "Hoan tien " + request.refundId();

        String secureHash = VnpaySigner.signPipe(properties.hashSecret(),
                requestId, properties.version(), "refund", properties.tmnCode(),
                transactionType, txnRef, amount, transactionNo, transactionDate,
                createBy, createDate, ipAddr, orderInfo);

        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("vnp_RequestId", requestId);
        payload.put("vnp_Version", properties.version());
        payload.put("vnp_Command", "refund");
        payload.put("vnp_TmnCode", properties.tmnCode());
        payload.put("vnp_TransactionType", transactionType);
        payload.put("vnp_TxnRef", txnRef);
        payload.put("vnp_Amount", amount);
        payload.put("vnp_OrderInfo", orderInfo);
        payload.put("vnp_TransactionNo", transactionNo);
        payload.put("vnp_TransactionDate", transactionDate);
        payload.put("vnp_CreateBy", createBy);
        payload.put("vnp_CreateDate", createDate);
        payload.put("vnp_IpAddr", ipAddr);
        payload.put("vnp_SecureHash", secureHash);

        JsonNode response = postTransaction(payload);
        if (!VnpaySigner.verifyRefundResponse(response, properties.hashSecret())) {
            throw new UncertainResultException("Invalid VNPay refund signature");
        }
        String tmnCode = text(response, "vnp_TmnCode");
        if (!tmnCode.isEmpty() && !properties.tmnCode().equals(tmnCode)) {
            throw new UncertainResultException("VNPay refund tmnCode mismatch");
        }
        String returnedTxnRef = text(response, "vnp_TxnRef");
        if (!returnedTxnRef.isEmpty() && !txnRef.equals(returnedTxnRef)) {
            throw new UncertainResultException("VNPay refund txnRef mismatch");
        }

        String responseCode = text(response, "vnp_ResponseCode");
        String txStatus = text(response, "vnp_TransactionStatus");
        String responseId = text(response, "vnp_ResponseId");
        String refundTxNo = normalizeTransactionNo(text(response, "vnp_TransactionNo"));
        Instant completedAt = clock.instant();

        if ("94".equals(responseCode)) {
            throw new UncertainResultException("VNPay refund duplicate/processing (94)");
        }
        if ("00".equals(responseCode) && !"09".equals(txStatus)) {
            String providerRefundId = firstNonBlank(refundTxNo, responseId, "vnpay-refund-" + requestId);
            return new RefundResponse(providerRefundId, GatewayStatus.SUCCESS, request.amountVnd(),
                    "VND", completedAt, null);
        }
        if ("09".equals(txStatus) || REFUND_DEFINITE_FAIL_CODES.contains(responseCode)) {
            String providerRefundId = firstNonBlank(responseId, "vnpay-fail-" + request.attemptId());
            String errorCode = "09".equals(txStatus) ? "VNPAY_REFUND_09" : "VNPAY_REFUND_" + responseCode;
            return new RefundResponse(providerRefundId, GatewayStatus.FAILED, request.amountVnd(),
                    "VND", completedAt, errorCode);
        }
        throw new UncertainResultException("Unexpected VNPay refund response code: " + responseCode);
    }

    @Override
    public RefundResponse queryRefund(UUID refundId, UUID attemptId) {
        throw new UnsupportedOperationException("VNPay does not support per-attempt refund query");
    }

    private JsonNode postTransaction(Map<String, String> payload) {
        try {
            String raw = apiClient.post()
                    .uri(properties.apiUrl())
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON)
                    .body(payload)
                    .retrieve()
                    .onStatus(status -> !status.is2xxSuccessful(), (sent, response) -> {
                        throw new ProviderHttpException(response.getStatusCode().value());
                    })
                    .body(String.class);
            if (isBlank(raw)) {
                throw new UncertainResultException("Empty VNPay transaction response");
            }
            return json.readTree(raw);
        } catch (RestClientResponseException failure) {
            throw new UncertainResultException("VNPay HTTP error: " + failure.getStatusCode().value());
        } catch (RestClientException | ProviderHttpException failure) {
            throw new UncertainResultException("VNPay transaction call failed");
        } catch (RuntimeException malformed) {
            throw new UncertainResultException("Malformed VNPay transaction response");
        }
    }

    public static String normalizeTransactionNo(String value) {
        if (value == null || value.isBlank() || "0".equals(value.trim())) {
            return null;
        }
        return value.trim();
    }

    public static Instant parseVnpayTimestamp(String value, Instant fallback) {
        if (value == null || !value.matches("[0-9]{14}")) {
            return fallback;
        }
        try {
            return LocalDateTime.parse(value, DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
                    .atZone(VIETNAM_ZONE)
                    .toInstant();
        } catch (DateTimeParseException invalid) {
            return fallback;
        }
    }

    public static long parseAmountVnd(String rawAmount, long fallback) {
        if (rawAmount == null || rawAmount.isBlank()) {
            return fallback;
        }
        try {
            long scaled = Long.parseLong(rawAmount.trim());
            if (scaled <= 0 || scaled % 100 != 0) {
                throw new UncertainResultException("Invalid VNPay amount scaling");
            }
            return scaled / 100L;
        } catch (NumberFormatException invalid) {
            throw new UncertainResultException("Invalid VNPay amount format");
        }
    }

    private static String firstNonBlank(String... candidates) {
        for (String candidate : candidates) {
            if (!isBlank(candidate)) {
                return candidate.trim();
            }
        }
        return null;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isMissingNode() || value.isNull()) {
            return "";
        }
        return value.asString("").trim();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
