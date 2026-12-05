package com.example.simulator;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

import com.example.simulator.SimulatorModels.CreatePaymentRequest;
import com.example.simulator.SimulatorModels.CreateRefundRequest;
import com.example.simulator.SimulatorModels.FaultMode;
import com.example.simulator.SimulatorModels.GatewayStatus;
import com.example.simulator.SimulatorModels.PaymentRecord;
import com.example.simulator.SimulatorModels.RefundAttemptAbsence;
import com.example.simulator.SimulatorModels.RefundAttemptRecord;
import com.example.simulator.SimulatorModels.SnapshotState;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

public final class JsonStateStore implements SimulatorStore {
    private static final String REFUND_ATTEMPT_NOT_FOUND = "REFUND_ATTEMPT_NOT_FOUND";

    private final Path stateFile;
    private final ObjectMapper mapper;
    private final Map<UUID, PaymentRecord> paymentsById = new LinkedHashMap<>();
    private final Map<String, UUID> paymentIdsByToken = new LinkedHashMap<>();
    private final Map<AttemptKey, RefundAttemptRecord> refundsByAttempt = new LinkedHashMap<>();
    private final Map<AttemptKey, RefundAttemptAbsence> closedMissingAttempts = new LinkedHashMap<>();
    private FaultMode nextPaymentFault = FaultMode.NONE;
    private FaultMode nextRefundFault = FaultMode.NONE;
    private long lateSuccessDelayMs = 5000L;

    public JsonStateStore(Path stateFile) {
        this.stateFile = stateFile;
        this.mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        load();
    }

    @Override
    public synchronized CreatePaymentTxResult createPayment(CreatePaymentRequest request, String generatedToken, Instant now) {
        PaymentRecord existing = paymentsById.get(request.paymentId());
        if (existing != null) {
            if (!samePaymentRequest(existing, request)) {
                throw new StoreHttpException(409);
            }
            boolean expired = expireIfDue(existing, now);
            return new CreatePaymentTxResult(copyPayment(existing), FaultMode.NONE, expired, 0L);
        }
        if (!now.isBefore(request.expiresAt())) {
            throw new StoreHttpException(409);
        }
        FaultMode fault = consumeNextPaymentFault();
        PaymentRecord created = new PaymentRecord(request, generatedToken);
        boolean dispatchWebhook = false;
        if (fault == FaultMode.REJECT) {
            created.status = GatewayStatus.FAILED;
            created.completedAt = now;
            created.errorCode = "DECLINED";
            created.lastEventId = UUID.randomUUID();
            dispatchWebhook = true;
        }
        paymentsById.put(created.paymentId, created);
        paymentIdsByToken.put(created.token, created.paymentId);
        persist();
        return new CreatePaymentTxResult(copyPayment(created), fault, dispatchWebhook, lateSuccessDelayMs);
    }

    @Override
    public synchronized PaymentTransitionResult queryPayment(UUID paymentId, Instant now) {
        PaymentRecord payment = paymentsById.get(paymentId);
        if (payment == null) {
            throw new StoreHttpException(404);
        }
        boolean expired = expireIfDue(payment, now);
        return new PaymentTransitionResult(copyPayment(payment), expired);
    }

    @Override
    public synchronized PaymentTransitionResult refreshExpirationByToken(String token, Instant now) {
        UUID paymentId = paymentIdsByToken.get(token);
        if (paymentId == null) {
            return new PaymentTransitionResult(null, false);
        }
        PaymentRecord payment = paymentsById.get(paymentId);
        if (payment == null) {
            return new PaymentTransitionResult(null, false);
        }
        boolean expired = expireIfDue(payment, now);
        return new PaymentTransitionResult(copyPayment(payment), expired);
    }

    @Override
    public synchronized ConfirmTxResult confirmPayment(String token, GatewayStatus requestedStatus, String requestedError, Instant now) {
        UUID paymentId = paymentIdsByToken.get(token);
        PaymentRecord payment = paymentId == null ? null : paymentsById.get(paymentId);
        if (payment == null) {
            return new ConfirmTxResult(null, false, false);
        }
        boolean expired = expireIfDue(payment, now);
        if (payment.status != GatewayStatus.PENDING) {
            return new ConfirmTxResult(copyPayment(payment), true, expired);
        }
        payment.status = requestedStatus == GatewayStatus.FAILED ? GatewayStatus.FAILED : GatewayStatus.SUCCESS;
        payment.completedAt = now;
        payment.errorCode = payment.status == GatewayStatus.FAILED
                ? (requestedError != null && !requestedError.isBlank() ? requestedError : "CUSTOMER_DECLINED")
                : null;
        payment.lastEventId = UUID.randomUUID();
        persist();
        return new ConfirmTxResult(copyPayment(payment), false, true);
    }

    @Override
    public synchronized PaymentTransitionResult completePaymentById(UUID paymentId, GatewayStatus status, String errorCode, Instant now) {
        PaymentRecord payment = paymentsById.get(paymentId);
        if (payment == null) {
            return new PaymentTransitionResult(null, false);
        }
        boolean expired = expireIfDue(payment, now);
        if (payment.status == GatewayStatus.PENDING) {
            payment.status = status == GatewayStatus.FAILED ? GatewayStatus.FAILED : GatewayStatus.SUCCESS;
            payment.completedAt = now;
            payment.errorCode = payment.status == GatewayStatus.FAILED ? errorCode : null;
            payment.lastEventId = UUID.randomUUID();
            persist();
            return new PaymentTransitionResult(copyPayment(payment), true);
        }
        return new PaymentTransitionResult(copyPayment(payment), expired);
    }

    @Override
    public synchronized CreateRefundTxResult createRefund(CreateRefundRequest request, Instant now) {
        AttemptKey key = new AttemptKey(request.refundId(), request.attemptId());
        if (closedMissingAttempts.containsKey(key)) {
            throw new StoreHttpException(409);
        }
        RefundAttemptRecord existing = refundsByAttempt.get(key);
        if (existing != null) {
            if (!sameRefundRequest(existing, request)) {
                throw new StoreHttpException(409);
            }
            return new CreateRefundTxResult(copyRefund(existing), FaultMode.NONE, false, 0L);
        }
        PaymentRecord payment = paymentsById.get(request.paymentId());
        if (payment == null || payment.status != GatewayStatus.SUCCESS
                || !payment.providerTransactionId.equals(request.providerTransactionId())) {
            throw new StoreHttpException(409);
        }
        for (RefundAttemptRecord prior : findRefundsByRefundId(request.refundId())) {
            if (!sameRefundObligation(prior, request) || prior.status != GatewayStatus.FAILED) {
                throw new StoreHttpException(409);
            }
        }
        long remaining = payment.amountVnd;
        for (RefundAttemptRecord attempt : findRefundsByPaymentId(request.paymentId())) {
            if (attempt.status == GatewayStatus.SUCCESS) {
                remaining -= attempt.amountVnd;
            }
        }
        if (request.amountVnd() > remaining) {
            throw new StoreHttpException(409);
        }

        FaultMode fault = consumeNextRefundFault();
        GatewayStatus status;
        Instant completedAt;
        String errorCode;
        if (fault == FaultMode.REJECT) {
            status = GatewayStatus.FAILED;
            completedAt = now;
            errorCode = "REFUND_DECLINED";
        } else if (fault == FaultMode.PENDING || fault == FaultMode.LATE_SUCCESS) {
            status = GatewayStatus.PENDING;
            completedAt = null;
            errorCode = null;
        } else {
            status = GatewayStatus.SUCCESS;
            completedAt = now;
            errorCode = null;
        }
        RefundAttemptRecord created = new RefundAttemptRecord(request, status, completedAt, errorCode);
        boolean dispatchWebhook = status == GatewayStatus.SUCCESS || status == GatewayStatus.FAILED;
        if (dispatchWebhook) {
            created.lastEventId = UUID.randomUUID();
        }
        refundsByAttempt.put(key, created);
        persist();
        return new CreateRefundTxResult(copyRefund(created), fault, dispatchWebhook, lateSuccessDelayMs);
    }

    @Override
    public synchronized Object queryRefund(UUID refundId, UUID attemptId, Instant now) {
        AttemptKey key = new AttemptKey(refundId, attemptId);
        RefundAttemptRecord existing = refundsByAttempt.get(key);
        if (existing != null) {
            return existing.toResponse();
        }
        RefundAttemptAbsence absence = closedMissingAttempts.get(key);
        if (absence != null) {
            return absence;
        }
        RefundAttemptAbsence created = new RefundAttemptAbsence(
                refundId,
                attemptId,
                "refund-" + attemptId,
                now,
                REFUND_ATTEMPT_NOT_FOUND
        );
        closedMissingAttempts.put(key, created);
        persist();
        return created;
    }

    @Override
    public synchronized RefundTransitionResult completeRefundAttempt(UUID refundId, UUID attemptId, GatewayStatus status, String errorCode, Instant now) {
        RefundAttemptRecord attempt = refundsByAttempt.get(new AttemptKey(refundId, attemptId));
        if (attempt == null) {
            return new RefundTransitionResult(null, false);
        }
        if (attempt.status == GatewayStatus.PENDING) {
            attempt.status = status == GatewayStatus.FAILED ? GatewayStatus.FAILED : GatewayStatus.SUCCESS;
            attempt.completedAt = now;
            attempt.errorCode = attempt.status == GatewayStatus.FAILED ? errorCode : null;
            attempt.lastEventId = UUID.randomUUID();
            persist();
            return new RefundTransitionResult(copyRefund(attempt), true);
        }
        return new RefundTransitionResult(copyRefund(attempt), false);
    }

    @Override
    public synchronized SnapshotState configureScenario(FaultMode paymentFault, FaultMode refundFault, Long delayMs) {
        if (paymentFault != null) {
            this.nextPaymentFault = paymentFault;
        }
        if (refundFault != null) {
            this.nextRefundFault = refundFault;
        }
        if (delayMs != null && delayMs > 0) {
            this.lateSuccessDelayMs = delayMs;
        }
        persist();
        return snapshot();
    }

    @Override
    public synchronized SnapshotState snapshot() {
        List<PaymentRecord> payments = new ArrayList<>(paymentsById.size());
        for (PaymentRecord payment : paymentsById.values()) {
            payments.add(copyPayment(payment));
        }
        List<RefundAttemptRecord> refunds = new ArrayList<>(refundsByAttempt.size());
        for (RefundAttemptRecord attempt : refundsByAttempt.values()) {
            refunds.add(copyRefund(attempt));
        }
        return new SnapshotState(
                payments,
                refunds,
                new ArrayList<>(closedMissingAttempts.values()),
                nextPaymentFault,
                nextRefundFault,
                lateSuccessDelayMs
        );
    }

    private boolean expireIfDue(PaymentRecord payment, Instant now) {
        if (payment.status == GatewayStatus.PENDING && !now.isBefore(payment.expiresAt)) {
            payment.status = GatewayStatus.FAILED;
            payment.completedAt = now;
            payment.errorCode = "LINK_EXPIRED";
            payment.lastEventId = UUID.randomUUID();
            persist();
            return true;
        }
        return false;
    }

    private FaultMode consumeNextPaymentFault() {
        FaultMode fault = this.nextPaymentFault;
        if (fault != FaultMode.NONE) {
            this.nextPaymentFault = FaultMode.NONE;
        }
        return fault;
    }

    private FaultMode consumeNextRefundFault() {
        FaultMode fault = this.nextRefundFault;
        if (fault != FaultMode.NONE) {
            this.nextRefundFault = FaultMode.NONE;
        }
        return fault;
    }

    private List<RefundAttemptRecord> findRefundsByRefundId(UUID refundId) {
        List<RefundAttemptRecord> list = new ArrayList<>();
        for (RefundAttemptRecord attempt : refundsByAttempt.values()) {
            if (refundId.equals(attempt.refundId)) {
                list.add(attempt);
            }
        }
        return list;
    }

    private List<RefundAttemptRecord> findRefundsByPaymentId(UUID paymentId) {
        List<RefundAttemptRecord> list = new ArrayList<>();
        for (RefundAttemptRecord attempt : refundsByAttempt.values()) {
            if (paymentId.equals(attempt.paymentId)) {
                list.add(attempt);
            }
        }
        return list;
    }

    private void load() {
        if (stateFile == null || !Files.exists(stateFile)) {
            return;
        }
        try {
            byte[] bytes = Files.readAllBytes(stateFile);
            if (bytes.length == 0) {
                return;
            }
            SnapshotState loaded = mapper.readValue(bytes, SnapshotState.class);
            if (loaded.payments() != null) {
                for (PaymentRecord payment : loaded.payments()) {
                    paymentsById.put(payment.paymentId, payment);
                    if (payment.token != null) {
                        paymentIdsByToken.put(payment.token, payment.paymentId);
                    }
                }
            }
            if (loaded.refunds() != null) {
                for (RefundAttemptRecord attempt : loaded.refunds()) {
                    refundsByAttempt.put(new AttemptKey(attempt.refundId, attempt.attemptId), attempt);
                }
            }
            if (loaded.closedMissingAttempts() != null) {
                for (RefundAttemptAbsence absence : loaded.closedMissingAttempts()) {
                    closedMissingAttempts.put(new AttemptKey(absence.refundId(), absence.attemptId()), absence);
                }
            }
            if (loaded.nextPaymentFault() != null) {
                this.nextPaymentFault = loaded.nextPaymentFault();
            }
            if (loaded.nextRefundFault() != null) {
                this.nextRefundFault = loaded.nextRefundFault();
            }
            if (loaded.lateSuccessDelayMs() > 0) {
                this.lateSuccessDelayMs = loaded.lateSuccessDelayMs();
            }
        } catch (IOException ignored) {
        }
    }

    private void persist() {
        if (stateFile == null) {
            return;
        }
        try {
            Path parent = stateFile.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path temp = Files.createTempFile(parent, "sim-state-", ".tmp");
            byte[] bytes = mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(snapshot());
            Files.write(temp, bytes);
            try {
                Files.move(temp, stateFile, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(temp, stateFile, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ignored) {
        }
    }

    private static PaymentRecord copyPayment(PaymentRecord src) {
        PaymentRecord copy = new PaymentRecord();
        copy.paymentId = src.paymentId;
        copy.checkoutSessionId = src.checkoutSessionId;
        copy.amountVnd = src.amountVnd;
        copy.currency = src.currency;
        copy.expiresAt = src.expiresAt;
        copy.providerTransactionId = src.providerTransactionId;
        copy.token = src.token;
        copy.status = src.status;
        copy.completedAt = src.completedAt;
        copy.errorCode = src.errorCode;
        copy.lastEventId = src.lastEventId;
        return copy;
    }

    private static RefundAttemptRecord copyRefund(RefundAttemptRecord src) {
        RefundAttemptRecord copy = new RefundAttemptRecord();
        copy.refundId = src.refundId;
        copy.attemptId = src.attemptId;
        copy.paymentId = src.paymentId;
        copy.providerTransactionId = src.providerTransactionId;
        copy.amountVnd = src.amountVnd;
        copy.currency = src.currency;
        copy.providerRefundId = src.providerRefundId;
        copy.status = src.status;
        copy.completedAt = src.completedAt;
        copy.errorCode = src.errorCode;
        copy.lastEventId = src.lastEventId;
        return copy;
    }

    private static boolean samePaymentRequest(PaymentRecord existing, CreatePaymentRequest req) {
        return Objects.equals(existing.paymentId, req.paymentId())
                && Objects.equals(existing.checkoutSessionId, req.checkoutSessionId())
                && existing.amountVnd == req.amountVnd()
                && Objects.equals(existing.currency, req.currency())
                && Objects.equals(existing.expiresAt, req.expiresAt());
    }

    private static boolean sameRefundRequest(RefundAttemptRecord existing, CreateRefundRequest req) {
        return Objects.equals(existing.refundId, req.refundId())
                && Objects.equals(existing.attemptId, req.attemptId())
                && sameRefundObligation(existing, req);
    }

    private static boolean sameRefundObligation(RefundAttemptRecord existing, CreateRefundRequest req) {
        return Objects.equals(existing.paymentId, req.paymentId())
                && Objects.equals(existing.providerTransactionId, req.providerTransactionId())
                && existing.amountVnd == req.amountVnd()
                && Objects.equals(existing.currency, req.currency());
    }

    private record AttemptKey(UUID refundId, UUID attemptId) {
    }
}
