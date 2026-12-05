package com.example.simulator;

import java.time.Instant;
import java.util.UUID;

import com.example.simulator.SimulatorModels.CreatePaymentRequest;
import com.example.simulator.SimulatorModels.CreateRefundRequest;
import com.example.simulator.SimulatorModels.FaultMode;
import com.example.simulator.SimulatorModels.GatewayStatus;
import com.example.simulator.SimulatorModels.PaymentRecord;
import com.example.simulator.SimulatorModels.RefundAttemptRecord;
import com.example.simulator.SimulatorModels.SnapshotState;

public interface SimulatorStore extends AutoCloseable {
    CreatePaymentTxResult createPayment(CreatePaymentRequest request, String generatedToken, Instant now);

    PaymentTransitionResult queryPayment(UUID paymentId, Instant now);

    PaymentTransitionResult refreshExpirationByToken(String token, Instant now);

    ConfirmTxResult confirmPayment(String token, GatewayStatus requestedStatus, String requestedError, Instant now);

    PaymentTransitionResult completePaymentById(UUID paymentId, GatewayStatus status, String errorCode, Instant now);

    CreateRefundTxResult createRefund(CreateRefundRequest request, Instant now);

    Object queryRefund(UUID refundId, UUID attemptId, Instant now);

    RefundTransitionResult completeRefundAttempt(UUID refundId, UUID attemptId, GatewayStatus status, String errorCode, Instant now);

    SnapshotState configureScenario(FaultMode paymentFault, FaultMode refundFault, Long delayMs);

    SnapshotState snapshot();

    @Override
    default void close() {
    }

    record CreatePaymentTxResult(PaymentRecord payment, FaultMode fault, boolean dispatchWebhook, long lateSuccessDelayMs) {
    }

    record PaymentTransitionResult(PaymentRecord payment, boolean dispatchWebhook) {
    }

    record ConfirmTxResult(PaymentRecord payment, boolean alreadyFinalized, boolean dispatchWebhook) {
    }

    record CreateRefundTxResult(RefundAttemptRecord attempt, FaultMode fault, boolean dispatchWebhook, long lateSuccessDelayMs) {
    }

    record RefundTransitionResult(RefundAttemptRecord attempt, boolean dispatchWebhook) {
    }

    final class StoreHttpException extends RuntimeException {
        private final int status;

        public StoreHttpException(int status) {
            this.status = status;
        }

        public int status() {
            return status;
        }
    }
}
