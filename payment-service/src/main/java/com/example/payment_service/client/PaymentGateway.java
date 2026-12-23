package com.example.payment_service.client;

import java.util.UUID;

import com.example.payment_service.client.ProviderContracts.CreatePaymentRequest;
import com.example.payment_service.client.ProviderContracts.CreatePaymentResponse;
import com.example.payment_service.client.ProviderContracts.CreateRefundRequest;
import com.example.payment_service.client.ProviderContracts.PaymentProviderContext;
import com.example.payment_service.client.ProviderContracts.PaymentQueryRequest;
import com.example.payment_service.client.ProviderContracts.PaymentQueryResponse;
import com.example.payment_service.client.ProviderContracts.RefundProviderContext;
import com.example.payment_service.client.ProviderContracts.RefundResponse;

public interface PaymentGateway {
    String DEMO_PROVIDER = "DEMO_PROVIDER";
    String VNPAY = "VNPAY";

    default String providerName() {
        return DEMO_PROVIDER;
    }

    default boolean isSimulated() {
        return true;
    }

    default boolean supportsAttemptQuery() {
        return true;
    }

    default int[] pollBackoffSeconds() {
        return new int[] {5, 15, 30, 60};
    }

    CreatePaymentResponse createPayment(CreatePaymentRequest request);

    default CreatePaymentResponse createPayment(CreatePaymentRequest request, PaymentProviderContext context) {
        return createPayment(request);
    }

    PaymentQueryResponse queryPayment(UUID paymentId);

    default PaymentQueryResponse queryPayment(PaymentQueryRequest request) {
        return queryPayment(request.paymentId());
    }

    RefundResponse createRefund(CreateRefundRequest request);

    default RefundResponse createRefund(CreateRefundRequest request, RefundProviderContext context) {
        return createRefund(request);
    }

    RefundResponse queryRefund(UUID refundId, UUID attemptId);
}

