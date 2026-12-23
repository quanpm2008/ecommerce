package com.example.simulator;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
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
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

public final class PostgresStateStore implements SimulatorStore {
    private static final String REFUND_ATTEMPT_NOT_FOUND = "REFUND_ATTEMPT_NOT_FOUND";

    private final HikariDataSource dataSource;
    private final String schema;

    public PostgresStateStore(SimulatorConfig config) {
        this.schema = config.dbSchema();
        if (this.schema == null || !this.schema.matches("^[a-zA-Z_][a-zA-Z0-9_]*$")) {
            throw new IllegalArgumentException("Invalid database schema name: " + this.schema);
        }
        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl(config.dbUrl());
        if (config.dbUsername() != null) {
            hikari.setUsername(config.dbUsername());
        }
        if (config.dbPassword() != null) {
            hikari.setPassword(config.dbPassword());
        }
        hikari.setMaximumPoolSize(Math.max(2, config.dbPoolSize()));
        hikari.setPoolName("payment-simulator-pool");
        hikari.setConnectionInitSql("SET search_path TO " + this.schema);
        this.dataSource = new HikariDataSource(hikari);
        ensureSchema();
    }

    private void ensureSchema() {
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            boolean schemaExists;
            try (ResultSet schemas = stmt.executeQuery(
                    "SELECT 1 FROM pg_namespace WHERE nspname = '" + schema + "'")) {
                schemaExists = schemas.next();
            }
            if (!schemaExists) {
                stmt.execute("CREATE SCHEMA " + schema);
            }
            stmt.execute("SET search_path TO " + schema);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS sim_payments (
                        payment_id UUID PRIMARY KEY,
                        checkout_session_id UUID NOT NULL,
                        amount_vnd BIGINT NOT NULL,
                        currency VARCHAR(3) NOT NULL,
                        expires_at TIMESTAMPTZ NOT NULL,
                        provider_transaction_id VARCHAR(255) NOT NULL UNIQUE,
                        token VARCHAR(255) NOT NULL UNIQUE,
                        status VARCHAR(20) NOT NULL,
                        completed_at TIMESTAMPTZ,
                        error_code VARCHAR(100),
                        last_event_id UUID
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS sim_refund_attempts (
                        refund_id UUID NOT NULL,
                        attempt_id UUID NOT NULL,
                        payment_id UUID NOT NULL,
                        provider_transaction_id VARCHAR(255) NOT NULL,
                        amount_vnd BIGINT NOT NULL,
                        currency VARCHAR(3) NOT NULL,
                        provider_refund_id VARCHAR(255) NOT NULL,
                        status VARCHAR(20) NOT NULL,
                        completed_at TIMESTAMPTZ,
                        error_code VARCHAR(100),
                        last_event_id UUID,
                        PRIMARY KEY (refund_id, attempt_id)
                    )
                    """);
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_sim_refund_attempts_payment_id ON sim_refund_attempts (payment_id)");
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS sim_closed_missing_attempts (
                        refund_id UUID NOT NULL,
                        attempt_id UUID NOT NULL,
                        provider_refund_id VARCHAR(255) NOT NULL,
                        completed_at TIMESTAMPTZ NOT NULL,
                        error_code VARCHAR(100) NOT NULL,
                        PRIMARY KEY (refund_id, attempt_id)
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS sim_control_state (
                        id INT PRIMARY KEY,
                        next_payment_fault VARCHAR(40) NOT NULL,
                        next_refund_fault VARCHAR(40) NOT NULL,
                        late_success_delay_ms BIGINT NOT NULL
                    )
                    """);
            stmt.execute("""
                    INSERT INTO sim_control_state (id, next_payment_fault, next_refund_fault, late_success_delay_ms)
                    VALUES (1, 'NONE', 'NONE', 5000)
                    ON CONFLICT (id) DO NOTHING
                    """);
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to initialize simulator database schema", ex);
        }
    }

    @Override
    public CreatePaymentTxResult createPayment(CreatePaymentRequest request, String generatedToken, Instant now) {
        return inTransaction(conn -> {
            PaymentRecord existing = findPaymentForUpdate(conn, request.paymentId());
            if (existing != null) {
                if (!samePaymentRequest(existing, request)) {
                    throw new StoreHttpException(409);
                }
                boolean expired = expireIfDue(conn, existing, now);
                return new CreatePaymentTxResult(existing, FaultMode.NONE, expired, 0L);
            }
            if (!now.isBefore(request.expiresAt())) {
                throw new StoreHttpException(409);
            }

            ControlSnapshot control = consumePaymentFault(conn);
            FaultMode fault = control.paymentFault();
            PaymentRecord created = new PaymentRecord(request, generatedToken);
            boolean dispatchWebhook = false;
            if (fault == FaultMode.REJECT) {
                created.status = GatewayStatus.FAILED;
                created.completedAt = now;
                created.errorCode = "DECLINED";
                created.lastEventId = UUID.randomUUID();
                dispatchWebhook = true;
            }
            try {
                insertPayment(conn, created);
                return new CreatePaymentTxResult(created, fault, dispatchWebhook, control.lateSuccessDelayMs());
            } catch (SQLException ex) {
                if ("23505".equals(ex.getSQLState())) {
                    conn.rollback();
                    PaymentRecord raced = findPaymentForUpdate(conn, request.paymentId());
                    if (raced != null) {
                        if (!samePaymentRequest(raced, request)) {
                            throw new StoreHttpException(409);
                        }
                        boolean expired = expireIfDue(conn, raced, now);
                        return new CreatePaymentTxResult(raced, FaultMode.NONE, expired, 0L);
                    }
                }
                throw ex;
            }
        });
    }

    @Override
    public PaymentTransitionResult queryPayment(UUID paymentId, Instant now) {
        return inTransaction(conn -> {
            PaymentRecord payment = findPaymentForUpdate(conn, paymentId);
            if (payment == null) {
                throw new StoreHttpException(404);
            }
            boolean expired = expireIfDue(conn, payment, now);
            return new PaymentTransitionResult(payment, expired);
        });
    }

    @Override
    public PaymentTransitionResult refreshExpirationByToken(String token, Instant now) {
        return inTransaction(conn -> {
            PaymentRecord payment = findPaymentByTokenForUpdate(conn, token);
            if (payment == null) {
                return new PaymentTransitionResult(null, false);
            }
            boolean expired = expireIfDue(conn, payment, now);
            return new PaymentTransitionResult(payment, expired);
        });
    }

    @Override
    public ConfirmTxResult confirmPayment(String token, GatewayStatus requestedStatus, String requestedError, Instant now) {
        return inTransaction(conn -> {
            PaymentRecord payment = findPaymentByTokenForUpdate(conn, token);
            if (payment == null) {
                return new ConfirmTxResult(null, false, false);
            }
            boolean expired = expireIfDue(conn, payment, now);
            if (payment.status != GatewayStatus.PENDING) {
                return new ConfirmTxResult(payment, true, expired);
            }
            payment.status = requestedStatus == GatewayStatus.FAILED ? GatewayStatus.FAILED : GatewayStatus.SUCCESS;
            payment.completedAt = now;
            payment.errorCode = payment.status == GatewayStatus.FAILED
                    ? (requestedError != null && !requestedError.isBlank() ? requestedError : "CUSTOMER_DECLINED")
                    : null;
            payment.lastEventId = UUID.randomUUID();
            updatePaymentOutcome(conn, payment);
            return new ConfirmTxResult(payment, false, true);
        });
    }

    @Override
    public PaymentTransitionResult completePaymentById(UUID paymentId, GatewayStatus status, String errorCode, Instant now) {
        return inTransaction(conn -> {
            PaymentRecord payment = findPaymentForUpdate(conn, paymentId);
            if (payment == null) {
                return new PaymentTransitionResult(null, false);
            }
            boolean expired = expireIfDue(conn, payment, now);
            if (payment.status == GatewayStatus.PENDING) {
                payment.status = status == GatewayStatus.FAILED ? GatewayStatus.FAILED : GatewayStatus.SUCCESS;
                payment.completedAt = now;
                payment.errorCode = payment.status == GatewayStatus.FAILED ? errorCode : null;
                payment.lastEventId = UUID.randomUUID();
                updatePaymentOutcome(conn, payment);
                return new PaymentTransitionResult(payment, true);
            }
            return new PaymentTransitionResult(payment, expired);
        });
    }

    @Override
    public CreateRefundTxResult createRefund(CreateRefundRequest request, Instant now) {
        return inTransaction(conn -> {
            if (isAttemptClosedMissing(conn, request.refundId(), request.attemptId())) {
                throw new StoreHttpException(409);
            }
            PaymentRecord payment = findPaymentForUpdate(conn, request.paymentId());
            RefundAttemptRecord existing = findRefundAttempt(conn, request.refundId(), request.attemptId());
            if (existing != null) {
                if (!sameRefundRequest(existing, request)) {
                    throw new StoreHttpException(409);
                }
                return new CreateRefundTxResult(existing, FaultMode.NONE, false, 0L);
            }
            if (payment == null || payment.status != GatewayStatus.SUCCESS
                    || !payment.providerTransactionId.equals(request.providerTransactionId())) {
                throw new StoreHttpException(409);
            }
            for (RefundAttemptRecord prior : findRefundsByRefundId(conn, request.refundId())) {
                if (!sameRefundObligation(prior, request) || prior.status != GatewayStatus.FAILED) {
                    throw new StoreHttpException(409);
                }
            }
            long refunded = sumSuccessfulRefunds(conn, request.paymentId());
            long remaining = payment.amountVnd - refunded;
            if (request.amountVnd() > remaining) {
                throw new StoreHttpException(409);
            }

            ControlSnapshot control = consumeRefundFault(conn);
            FaultMode fault = control.refundFault();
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
            insertRefundAttempt(conn, created);
            return new CreateRefundTxResult(created, fault, dispatchWebhook, control.lateSuccessDelayMs());
        });
    }

    @Override
    public Object queryRefund(UUID refundId, UUID attemptId, Instant now) {
        return inTransaction(conn -> {
            RefundAttemptRecord existing = findRefundAttempt(conn, refundId, attemptId);
            if (existing != null) {
                return existing.toResponse();
            }
            try (PreparedStatement insert = conn.prepareStatement("""
                    INSERT INTO sim_closed_missing_attempts (refund_id, attempt_id, provider_refund_id, completed_at, error_code)
                    VALUES (?, ?, ?, ?, ?)
                    ON CONFLICT (refund_id, attempt_id) DO NOTHING
                    """)) {
                insert.setObject(1, refundId);
                insert.setObject(2, attemptId);
                insert.setString(3, "refund-" + attemptId);
                insert.setTimestamp(4, Timestamp.from(now));
                insert.setString(5, REFUND_ATTEMPT_NOT_FOUND);
                insert.executeUpdate();
            }
            try (PreparedStatement select = conn.prepareStatement("""
                    SELECT refund_id, attempt_id, provider_refund_id, completed_at, error_code
                    FROM sim_closed_missing_attempts
                    WHERE refund_id = ? AND attempt_id = ?
                    """)) {
                select.setObject(1, refundId);
                select.setObject(2, attemptId);
                try (ResultSet rs = select.executeQuery()) {
                    rs.next();
                    return new RefundAttemptAbsence(
                            rs.getObject("refund_id", UUID.class),
                            rs.getObject("attempt_id", UUID.class),
                            rs.getString("provider_refund_id"),
                            rs.getTimestamp("completed_at").toInstant(),
                            rs.getString("error_code")
                    );
                }
            }
        });
    }

    @Override
    public RefundTransitionResult completeRefundAttempt(UUID refundId, UUID attemptId, GatewayStatus status, String errorCode, Instant now) {
        return inTransaction(conn -> {
            RefundAttemptRecord attempt = findRefundAttemptForUpdate(conn, refundId, attemptId);
            if (attempt == null) {
                return new RefundTransitionResult(null, false);
            }
            if (attempt.status == GatewayStatus.PENDING) {
                attempt.status = status == GatewayStatus.FAILED ? GatewayStatus.FAILED : GatewayStatus.SUCCESS;
                attempt.completedAt = now;
                attempt.errorCode = attempt.status == GatewayStatus.FAILED ? errorCode : null;
                attempt.lastEventId = UUID.randomUUID();
                updateRefundOutcome(conn, attempt);
                return new RefundTransitionResult(attempt, true);
            }
            return new RefundTransitionResult(attempt, false);
        });
    }

    @Override
    public SnapshotState configureScenario(FaultMode paymentFault, FaultMode refundFault, Long delayMs) {
        return inTransaction(conn -> {
            try (PreparedStatement lock = conn.prepareStatement(
                    "SELECT next_payment_fault, next_refund_fault, late_success_delay_ms FROM sim_control_state WHERE id = 1 FOR UPDATE");
                 ResultSet rs = lock.executeQuery()) {
                rs.next();
                FaultMode nextPay = paymentFault != null ? paymentFault : FaultMode.valueOf(rs.getString("next_payment_fault"));
                FaultMode nextRef = refundFault != null ? refundFault : FaultMode.valueOf(rs.getString("next_refund_fault"));
                long delay = delayMs != null && delayMs > 0 ? delayMs : rs.getLong("late_success_delay_ms");
                try (PreparedStatement update = conn.prepareStatement(
                        "UPDATE sim_control_state SET next_payment_fault = ?, next_refund_fault = ?, late_success_delay_ms = ? WHERE id = 1")) {
                    update.setString(1, nextPay.name());
                    update.setString(2, nextRef.name());
                    update.setLong(3, delay);
                    update.executeUpdate();
                }
            }
            return readSnapshot(conn);
        });
    }

    @Override
    public SnapshotState snapshot() {
        return inTransaction(this::readSnapshot);
    }

    @Override
    public void close() {
        dataSource.close();
    }

    private SnapshotState readSnapshot(Connection conn) throws SQLException {
        List<PaymentRecord> payments = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM sim_payments ORDER BY payment_id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                payments.add(mapPayment(rs));
            }
        }
        List<RefundAttemptRecord> refunds = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM sim_refund_attempts ORDER BY refund_id, attempt_id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                refunds.add(mapRefund(rs));
            }
        }
        List<RefundAttemptAbsence> absences = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM sim_closed_missing_attempts ORDER BY refund_id, attempt_id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                absences.add(new RefundAttemptAbsence(
                        rs.getObject("refund_id", UUID.class),
                        rs.getObject("attempt_id", UUID.class),
                        rs.getString("provider_refund_id"),
                        rs.getTimestamp("completed_at").toInstant(),
                        rs.getString("error_code")
                ));
            }
        }
        FaultMode nextPay = FaultMode.NONE;
        FaultMode nextRef = FaultMode.NONE;
        long delay = 5000L;
        try (PreparedStatement ps = conn.prepareStatement("SELECT next_payment_fault, next_refund_fault, late_success_delay_ms FROM sim_control_state WHERE id = 1");
             ResultSet rs = ps.executeQuery()) {
            if (rs.next()) {
                nextPay = FaultMode.valueOf(rs.getString("next_payment_fault"));
                nextRef = FaultMode.valueOf(rs.getString("next_refund_fault"));
                delay = rs.getLong("late_success_delay_ms");
            }
        }
        return new SnapshotState(payments, refunds, absences, nextPay, nextRef, delay);
    }

    private ControlSnapshot consumePaymentFault(Connection conn) throws SQLException {
        try (PreparedStatement fast = conn.prepareStatement(
                "SELECT next_payment_fault, late_success_delay_ms FROM sim_control_state WHERE id = 1");
             ResultSet rs = fast.executeQuery()) {
            rs.next();
            FaultMode current = FaultMode.valueOf(rs.getString("next_payment_fault"));
            long delay = rs.getLong("late_success_delay_ms");
            if (current == FaultMode.NONE) {
                return new ControlSnapshot(FaultMode.NONE, FaultMode.NONE, delay);
            }
        }
        try (PreparedStatement lock = conn.prepareStatement(
                "SELECT next_payment_fault, late_success_delay_ms FROM sim_control_state WHERE id = 1 FOR UPDATE");
             ResultSet rs = lock.executeQuery()) {
            rs.next();
            FaultMode fault = FaultMode.valueOf(rs.getString("next_payment_fault"));
            long delay = rs.getLong("late_success_delay_ms");
            if (fault != FaultMode.NONE) {
                try (PreparedStatement reset = conn.prepareStatement(
                        "UPDATE sim_control_state SET next_payment_fault = 'NONE' WHERE id = 1")) {
                    reset.executeUpdate();
                }
            }
            return new ControlSnapshot(fault, FaultMode.NONE, delay);
        }
    }

    private ControlSnapshot consumeRefundFault(Connection conn) throws SQLException {
        try (PreparedStatement fast = conn.prepareStatement(
                "SELECT next_refund_fault, late_success_delay_ms FROM sim_control_state WHERE id = 1");
             ResultSet rs = fast.executeQuery()) {
            rs.next();
            FaultMode current = FaultMode.valueOf(rs.getString("next_refund_fault"));
            long delay = rs.getLong("late_success_delay_ms");
            if (current == FaultMode.NONE) {
                return new ControlSnapshot(FaultMode.NONE, FaultMode.NONE, delay);
            }
        }
        try (PreparedStatement lock = conn.prepareStatement(
                "SELECT next_refund_fault, late_success_delay_ms FROM sim_control_state WHERE id = 1 FOR UPDATE");
             ResultSet rs = lock.executeQuery()) {
            rs.next();
            FaultMode fault = FaultMode.valueOf(rs.getString("next_refund_fault"));
            long delay = rs.getLong("late_success_delay_ms");
            if (fault != FaultMode.NONE) {
                try (PreparedStatement reset = conn.prepareStatement(
                        "UPDATE sim_control_state SET next_refund_fault = 'NONE' WHERE id = 1")) {
                    reset.executeUpdate();
                }
            }
            return new ControlSnapshot(FaultMode.NONE, fault, delay);
        }
    }

    private boolean expireIfDue(Connection conn, PaymentRecord payment, Instant now) throws SQLException {
        if (payment.status == GatewayStatus.PENDING && !now.isBefore(payment.expiresAt)) {
            payment.status = GatewayStatus.FAILED;
            payment.completedAt = now;
            payment.errorCode = "LINK_EXPIRED";
            payment.lastEventId = UUID.randomUUID();
            updatePaymentOutcome(conn, payment);
            return true;
        }
        return false;
    }

    private PaymentRecord findPaymentForUpdate(Connection conn, UUID paymentId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM sim_payments WHERE payment_id = ? FOR UPDATE")) {
            ps.setObject(1, paymentId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapPayment(rs) : null;
            }
        }
    }

    private PaymentRecord findPaymentByTokenForUpdate(Connection conn, String token) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM sim_payments WHERE token = ? FOR UPDATE")) {
            ps.setString(1, token);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapPayment(rs) : null;
            }
        }
    }

    private void insertPayment(Connection conn, PaymentRecord p) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO sim_payments (
                    payment_id, checkout_session_id, amount_vnd, currency, expires_at,
                    provider_transaction_id, token, status, completed_at, error_code, last_event_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, p.paymentId);
            ps.setObject(2, p.checkoutSessionId);
            ps.setLong(3, p.amountVnd);
            ps.setString(4, p.currency);
            ps.setTimestamp(5, Timestamp.from(p.expiresAt.truncatedTo(ChronoUnit.MICROS)));
            ps.setString(6, p.providerTransactionId);
            ps.setString(7, p.token);
            ps.setString(8, p.status.name());
            ps.setTimestamp(9, p.completedAt != null ? Timestamp.from(p.completedAt) : null);
            ps.setString(10, p.errorCode);
            ps.setObject(11, p.lastEventId);
            ps.executeUpdate();
        }
    }

    private void updatePaymentOutcome(Connection conn, PaymentRecord p) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE sim_payments
                SET status = ?, completed_at = ?, error_code = ?, last_event_id = ?
                WHERE payment_id = ?
                """)) {
            ps.setString(1, p.status.name());
            ps.setTimestamp(2, p.completedAt != null ? Timestamp.from(p.completedAt) : null);
            ps.setString(3, p.errorCode);
            ps.setObject(4, p.lastEventId);
            ps.setObject(5, p.paymentId);
            ps.executeUpdate();
        }
    }

    private boolean isAttemptClosedMissing(Connection conn, UUID refundId, UUID attemptId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM sim_closed_missing_attempts WHERE refund_id = ? AND attempt_id = ?")) {
            ps.setObject(1, refundId);
            ps.setObject(2, attemptId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private RefundAttemptRecord findRefundAttempt(Connection conn, UUID refundId, UUID attemptId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT * FROM sim_refund_attempts WHERE refund_id = ? AND attempt_id = ?")) {
            ps.setObject(1, refundId);
            ps.setObject(2, attemptId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapRefund(rs) : null;
            }
        }
    }

    private RefundAttemptRecord findRefundAttemptForUpdate(Connection conn, UUID refundId, UUID attemptId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT * FROM sim_refund_attempts WHERE refund_id = ? AND attempt_id = ? FOR UPDATE")) {
            ps.setObject(1, refundId);
            ps.setObject(2, attemptId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? mapRefund(rs) : null;
            }
        }
    }

    private List<RefundAttemptRecord> findRefundsByRefundId(Connection conn, UUID refundId) throws SQLException {
        List<RefundAttemptRecord> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM sim_refund_attempts WHERE refund_id = ?")) {
            ps.setObject(1, refundId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    list.add(mapRefund(rs));
                }
            }
        }
        return list;
    }

    private long sumSuccessfulRefunds(Connection conn, UUID paymentId) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT COALESCE(SUM(amount_vnd), 0) FROM sim_refund_attempts WHERE payment_id = ? AND status = 'SUCCESS'")) {
            ps.setObject(1, paymentId);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private void insertRefundAttempt(Connection conn, RefundAttemptRecord r) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                INSERT INTO sim_refund_attempts (
                    refund_id, attempt_id, payment_id, provider_transaction_id, amount_vnd, currency,
                    provider_refund_id, status, completed_at, error_code, last_event_id
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, r.refundId);
            ps.setObject(2, r.attemptId);
            ps.setObject(3, r.paymentId);
            ps.setString(4, r.providerTransactionId);
            ps.setLong(5, r.amountVnd);
            ps.setString(6, r.currency);
            ps.setString(7, r.providerRefundId);
            ps.setString(8, r.status.name());
            ps.setTimestamp(9, r.completedAt != null ? Timestamp.from(r.completedAt) : null);
            ps.setString(10, r.errorCode);
            ps.setObject(11, r.lastEventId);
            ps.executeUpdate();
        }
    }

    private void updateRefundOutcome(Connection conn, RefundAttemptRecord r) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("""
                UPDATE sim_refund_attempts
                SET status = ?, completed_at = ?, error_code = ?, last_event_id = ?
                WHERE refund_id = ? AND attempt_id = ?
                """)) {
            ps.setString(1, r.status.name());
            ps.setTimestamp(2, r.completedAt != null ? Timestamp.from(r.completedAt) : null);
            ps.setString(3, r.errorCode);
            ps.setObject(4, r.lastEventId);
            ps.setObject(5, r.refundId);
            ps.setObject(6, r.attemptId);
            ps.executeUpdate();
        }
    }

    private static PaymentRecord mapPayment(ResultSet rs) throws SQLException {
        PaymentRecord p = new PaymentRecord();
        p.paymentId = rs.getObject("payment_id", UUID.class);
        p.checkoutSessionId = rs.getObject("checkout_session_id", UUID.class);
        p.amountVnd = rs.getLong("amount_vnd");
        p.currency = rs.getString("currency");
        p.expiresAt = rs.getTimestamp("expires_at").toInstant();
        p.providerTransactionId = rs.getString("provider_transaction_id");
        p.token = rs.getString("token");
        p.status = GatewayStatus.valueOf(rs.getString("status"));
        Timestamp completed = rs.getTimestamp("completed_at");
        p.completedAt = completed != null ? completed.toInstant() : null;
        p.errorCode = rs.getString("error_code");
        p.lastEventId = rs.getObject("last_event_id", UUID.class);
        return p;
    }

    private static RefundAttemptRecord mapRefund(ResultSet rs) throws SQLException {
        RefundAttemptRecord r = new RefundAttemptRecord();
        r.refundId = rs.getObject("refund_id", UUID.class);
        r.attemptId = rs.getObject("attempt_id", UUID.class);
        r.paymentId = rs.getObject("payment_id", UUID.class);
        r.providerTransactionId = rs.getString("provider_transaction_id");
        r.amountVnd = rs.getLong("amount_vnd");
        r.currency = rs.getString("currency");
        r.providerRefundId = rs.getString("provider_refund_id");
        r.status = GatewayStatus.valueOf(rs.getString("status"));
        Timestamp completed = rs.getTimestamp("completed_at");
        r.completedAt = completed != null ? completed.toInstant() : null;
        r.errorCode = rs.getString("error_code");
        r.lastEventId = rs.getObject("last_event_id", UUID.class);
        return r;
    }

    private <T> T inTransaction(SqlWork<T> work) {
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                T result = work.run(conn);
                conn.commit();
                return result;
            } catch (RuntimeException | SQLException failure) {
                try {
                    conn.rollback();
                } catch (SQLException suppressed) {
                    failure.addSuppressed(suppressed);
                }
                if (failure instanceof RuntimeException re) {
                    throw re;
                }
                throw new IllegalStateException("Simulator database operation failed", failure);
            } finally {
                try {
                    conn.setAutoCommit(originalAutoCommit);
                } catch (SQLException ignored) {
                }
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to acquire simulator database connection", ex);
        }
    }

    private static boolean samePaymentRequest(PaymentRecord existing, CreatePaymentRequest req) {
        return Objects.equals(existing.paymentId, req.paymentId())
                && Objects.equals(existing.checkoutSessionId, req.checkoutSessionId())
                && existing.amountVnd == req.amountVnd()
                && Objects.equals(existing.currency, req.currency())
                && Objects.equals(
                        existing.expiresAt == null ? null : existing.expiresAt.truncatedTo(ChronoUnit.MICROS),
                        req.expiresAt() == null ? null : req.expiresAt().truncatedTo(ChronoUnit.MICROS));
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

    private record ControlSnapshot(FaultMode paymentFault, FaultMode refundFault, long lateSuccessDelayMs) {
    }

    @FunctionalInterface
    private interface SqlWork<T> {
        T run(Connection conn) throws SQLException;
    }
}
