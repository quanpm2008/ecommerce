package com.example.payment_service.controller;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.payment_service.client.GatewayStatus;
import com.example.payment_service.client.PaymentGateway;
import com.example.payment_service.client.vnpay.VnpayPaymentGateway;
import com.example.payment_service.client.vnpay.VnpayProperties;
import com.example.payment_service.client.vnpay.VnpaySigner;
import com.example.payment_service.repository.PaymentRepository;
import com.example.payment_service.service.PaymentOutcomeService;
import com.example.payment_service.service.PaymentOutcomeService.OutcomeConflict;
import com.example.payment_service.service.PaymentOutcomeService.VnpayIpnOutcome;
import com.fasterxml.jackson.annotation.JsonProperty;

import jakarta.servlet.http.HttpServletRequest;

@RestController
public class VnpayIpnController {
    private static final Logger logger = LoggerFactory.getLogger(VnpayIpnController.class);

    private final PaymentOutcomeService outcomes;
    private final PaymentRepository payments;
    private final VnpayProperties properties;
    private final Clock clock;

    public VnpayIpnController(PaymentOutcomeService outcomes, PaymentRepository payments,
            VnpayProperties properties, Clock clock) {
        this.outcomes = outcomes;
        this.payments = payments;
        this.properties = properties;
        this.clock = clock;
    }

    @GetMapping("/api/v1/payments/webhooks/vnpay/return")
    public ResponseEntity<Void> browserReturn(HttpServletRequest request) {
        Map<String, String> params = extractParams(request);
        String txnRef = trim(params.get("vnp_TxnRef"));
        UUID checkoutId = !txnRef.isEmpty() && txnRef.length() <= 100
                ? payments.findCheckoutIdByProviderAndProviderOrderRef(PaymentGateway.VNPAY, txnRef).orElse(null)
                : null;
        try {
            processSignedParams(params);
        } catch (RuntimeException ignored) {
            // Browser return still redirects cleanly to checkout page where FE polls authoritative status.
        }
        String redirect = checkoutId != null
                ? properties.returnUrlBase() + "/" + checkoutId
                : properties.returnUrlBase();
        return ResponseEntity.status(HttpStatus.FOUND).location(URI.create(redirect)).build();
    }

    @GetMapping(value = "/api/v1/payments/webhooks/vnpay/ipn", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<IpnResponse> receive(HttpServletRequest request) {
        return processSignedParams(extractParams(request));
    }

    private ResponseEntity<IpnResponse> processSignedParams(Map<String, String> params) {
        if (isBlank(properties.tmnCode()) || isBlank(properties.hashSecret())
                || !properties.tmnCode().equals(params.get("vnp_TmnCode"))
                || !VnpaySigner.verifyQueryParams(params, properties.hashSecret())) {
            return ipn("97", "Invalid Checksum");
        }

        String txnRef = trim(params.get("vnp_TxnRef"));
        if (txnRef.isEmpty() || txnRef.length() > 100) {
            return ipn("01", "Order not Found");
        }

        long amountVnd;
        try {
            amountVnd = parseRequiredAmountVnd(params.get("vnp_Amount"));
        } catch (IllegalArgumentException invalid) {
            return ipn("04", "Invalid Amount");
        }

        String responseCode = trim(params.get("vnp_ResponseCode"));
        String transactionStatus = trim(params.get("vnp_TransactionStatus"));
        if (responseCode.isEmpty()) {
            return ipn("99", "Unknown error");
        }

        boolean success = "00".equals(responseCode)
                && ("00".equals(transactionStatus) || transactionStatus.isEmpty());
        GatewayStatus status = success ? GatewayStatus.SUCCESS : GatewayStatus.FAILED;
        String providerTxNo = VnpayPaymentGateway.normalizeTransactionNo(params.get("vnp_TransactionNo"));
        if (success && providerTxNo == null) {
            return ipn("99", "Unknown error");
        }
        String errorCode = success ? null : formatErrorCode(responseCode, transactionStatus);
        Instant completedAt = VnpayPaymentGateway.parseVnpayTimestamp(params.get("vnp_PayDate"), clock.instant());
        String eventId = buildEventId(txnRef, providerTxNo, responseCode, transactionStatus);
        byte[] digest = VnpaySigner.canonicalDigestBytes(params);

        try {
            VnpayIpnOutcome outcome = outcomes.applyVnpayIpn(
                    txnRef, eventId, providerTxNo, amountVnd, status, completedAt, errorCode, digest);
            return switch (outcome) {
                case CONFIRMED -> ipn("00", "Confirm Success");
                case ORDER_NOT_FOUND -> ipn("01", "Order not Found");
                case INVALID_AMOUNT -> ipn("04", "Invalid Amount");
                case ALREADY_CONFIRMED -> ipn("02", "Order already confirmed");
            };
        } catch (OutcomeConflict conflict) {
            logger.warn("VNPay IPN conflict for txnRef={}", txnRef);
            return ipn("02", "Order already confirmed");
        } catch (RuntimeException unavailable) {
            logger.warn("VNPay IPN temporary error for txnRef={} ({})", txnRef, unavailable.getClass().getSimpleName());
            return ipn("99", "Unknown error");
        }
    }

    private static Map<String, String> extractParams(HttpServletRequest request) {
        String rawQuery = request.getQueryString();
        if (rawQuery != null && !rawQuery.isBlank()) {
            return VnpaySigner.parseRawQueryParams(rawQuery);
        }
        Map<String, String> result = new LinkedHashMap<>();
        request.getParameterMap().forEach((key, values) -> {
            if (key != null && values != null && values.length > 0 && values[0] != null) {
                result.put(key, values[0]);
            }
        });
        return result;
    }

    private static long parseRequiredAmountVnd(String rawAmount) {
        if (rawAmount == null || !rawAmount.trim().matches("[0-9]{1,18}")) {
            throw new IllegalArgumentException("Invalid amount");
        }
        long scaled = Long.parseLong(rawAmount.trim());
        if (scaled <= 0 || scaled % 100 != 0) {
            throw new IllegalArgumentException("Invalid amount");
        }
        return scaled / 100L;
    }

    private static String formatErrorCode(String responseCode, String transactionStatus) {
        String code = !"00".equals(responseCode) ? responseCode : transactionStatus;
        String formatted = "VNPAY_" + (code.isEmpty() ? "FAILED" : code);
        return formatted.length() <= 100 ? formatted : formatted.substring(0, 100);
    }

    private static String buildEventId(String txnRef, String providerTxNo, String responseCode, String transactionStatus) {
        String raw = "ipn:" + txnRef + ":" + (providerTxNo != null ? providerTxNo : "0")
                + ":" + responseCode + ":" + transactionStatus;
        return raw.length() <= 255 ? raw : raw.substring(0, 255);
    }

    private static ResponseEntity<IpnResponse> ipn(String code, String message) {
        return ResponseEntity.ok(new IpnResponse(code, message));
    }

    private static String trim(String value) {
        return value == null ? "" : value.trim();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    public record IpnResponse(
            @JsonProperty("RspCode") String rspCode,
            @JsonProperty("Message") String message
    ) { }
}
