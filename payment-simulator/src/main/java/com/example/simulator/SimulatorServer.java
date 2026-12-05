package com.example.simulator;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import com.example.simulator.SimulatorModels.CompleteRequest;
import com.example.simulator.SimulatorModels.CreatePaymentRequest;
import com.example.simulator.SimulatorModels.CreatePaymentResponse;
import com.example.simulator.SimulatorModels.CreateRefundRequest;
import com.example.simulator.SimulatorModels.FaultMode;
import com.example.simulator.SimulatorModels.GatewayStatus;
import com.example.simulator.SimulatorModels.PaymentQueryResponse;
import com.example.simulator.SimulatorModels.PaymentRecord;
import com.example.simulator.SimulatorModels.RefundAttemptAbsence;
import com.example.simulator.SimulatorModels.RefundAttemptRecord;
import com.example.simulator.SimulatorModels.ScenarioControlRequest;
import com.example.simulator.SimulatorStore.ConfirmTxResult;
import com.example.simulator.SimulatorStore.CreatePaymentTxResult;
import com.example.simulator.SimulatorStore.CreateRefundTxResult;
import com.example.simulator.SimulatorStore.PaymentTransitionResult;
import com.example.simulator.SimulatorStore.RefundTransitionResult;
import com.example.simulator.SimulatorStore.StoreHttpException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

public final class SimulatorServer implements AutoCloseable {
    private final SimulatorConfig config;
    private final SimulatorStore store;
    private final WebhookDispatcher webhooks;
    private final Clock clock;
    private final HttpServer server;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);
    private final ObjectMapper mapper;

    public SimulatorServer(SimulatorConfig config, Clock clock) throws IOException {
        this.config = config;
        this.clock = clock;
        this.store = config.usesDatabase() ? new PostgresStateStore(config) : new JsonStateStore(config.stateFile());
        this.webhooks = new WebhookDispatcher(config.webhookUrl(), config.webhookSecret(), clock);
        this.mapper = new ObjectMapper()
                .registerModule(new JavaTimeModule())
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        this.server = HttpServer.create(new InetSocketAddress("0.0.0.0", config.port()), 0);
        this.server.setExecutor(executor);
        this.server.createContext("/", this::handle);
    }

    public void start() {
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            try {
                if (path.startsWith("/pay/")) {
                    handleCustomerPay(exchange, method, path);
                    return;
                }
                if (path.startsWith("/__sim/")) {
                    handleControl(exchange, method, path);
                    return;
                }
                if (!isAuthorizedProviderRequest(exchange)) {
                    exchange.sendResponseHeaders(401, -1);
                    return;
                }
                handleProviderApi(exchange, method, path);
            } catch (StoreHttpException error) {
                exchange.sendResponseHeaders(error.status(), -1);
            } catch (HttpError error) {
                exchange.sendResponseHeaders(error.status, -1);
            } catch (IllegalArgumentException invalid) {
                exchange.sendResponseHeaders(400, -1);
            }
        }
    }

    private boolean isAuthorizedProviderRequest(HttpExchange exchange) {
        String presented = exchange.getRequestHeaders().getFirst(config.credentialHeader());
        return config.credential().equals(presented);
    }

    private void handleProviderApi(HttpExchange exchange, String method, String path) throws IOException {
        String[] parts = path.split("/");
        if ("POST".equals(method) && "/v1/payments".equals(path)) {
            CreatePaymentRequest request = readJson(exchange, CreatePaymentRequest.class);
            if (request.paymentId() == null || request.checkoutSessionId() == null || request.expiresAt() == null
                    || request.amountVnd() <= 0 || !"VND".equals(request.currency())) {
                throw new HttpError(400);
            }
            CreatePaymentTxResult result = store.createPayment(request, UUID.randomUUID().toString(), clock.instant());
            if (result.dispatchWebhook()) {
                webhooks.dispatchPaymentResultAsync(result.payment());
            }
            if (result.fault() == FaultMode.LATE_SUCCESS) {
                UUID paymentId = result.payment().paymentId;
                scheduler.schedule(
                        () -> completePaymentAndNotify(paymentId, GatewayStatus.SUCCESS, null),
                        result.lateSuccessDelayMs(),
                        TimeUnit.MILLISECONDS
                );
            }
            applyFaultAndReply(exchange, result.fault(), 200, toCreateResponse(result.payment()));
            return;
        }
        if ("GET".equals(method) && parts.length == 4 && "v1".equals(parts[1]) && "payments".equals(parts[2])) {
            UUID paymentId = UUID.fromString(parts[3]);
            PaymentTransitionResult result = store.queryPayment(paymentId, clock.instant());
            if (result.dispatchWebhook()) {
                webhooks.dispatchPaymentResultAsync(result.payment());
            }
            PaymentRecord payment = result.payment();
            String paymentUrl = payment.status == GatewayStatus.PENDING ? paymentUrlFor(payment.token) : null;
            writeJson(exchange, 200, new PaymentQueryResponse(
                    payment.providerTransactionId,
                    payment.amountVnd,
                    payment.currency,
                    payment.status,
                    payment.expiresAt,
                    paymentUrl,
                    payment.completedAt,
                    payment.errorCode
            ));
            return;
        }
        if ("POST".equals(method) && "/v1/refunds".equals(path)) {
            CreateRefundRequest request = readJson(exchange, CreateRefundRequest.class);
            if (request.refundId() == null || request.attemptId() == null || request.paymentId() == null
                    || request.providerTransactionId() == null || request.providerTransactionId().isBlank()
                    || request.amountVnd() <= 0 || !"VND".equals(request.currency())) {
                throw new HttpError(400);
            }
            CreateRefundTxResult result = store.createRefund(request, clock.instant());
            if (result.dispatchWebhook()) {
                webhooks.dispatchRefundResultAsync(result.attempt());
            } else if (result.fault() == FaultMode.LATE_SUCCESS) {
                UUID refundId = result.attempt().refundId;
                UUID attemptId = result.attempt().attemptId;
                scheduler.schedule(
                        () -> completeRefundAndNotify(refundId, attemptId, GatewayStatus.SUCCESS, null),
                        result.lateSuccessDelayMs(),
                        TimeUnit.MILLISECONDS
                );
            }
            applyFaultAndReply(exchange, result.fault(), 200, result.attempt().toResponse());
            return;
        }
        if ("GET".equals(method) && parts.length == 6 && "v1".equals(parts[1])
                && "refunds".equals(parts[2]) && "attempts".equals(parts[4])) {
            UUID refundId = UUID.fromString(parts[3]);
            UUID attemptId = UUID.fromString(parts[5]);
            Object response = store.queryRefund(refundId, attemptId, clock.instant());
            int status = response instanceof RefundAttemptAbsence ? 404 : 200;
            writeJson(exchange, status, response);
            return;
        }
        throw new HttpError(404);
    }

    private void handleCustomerPay(HttpExchange exchange, String method, String path) throws IOException {
        String[] parts = path.split("/");
        if ("GET".equals(method) && parts.length == 3 && "pay".equals(parts[1])) {
            PaymentTransitionResult result = store.refreshExpirationByToken(parts[2], clock.instant());
            if (result.payment() == null) {
                writeHtml(exchange, 404, PaymentPageRenderer.renderNotFound());
                return;
            }
            if (result.dispatchWebhook()) {
                webhooks.dispatchPaymentResultAsync(result.payment());
            }
            writeHtml(exchange, 200, PaymentPageRenderer.renderPaymentPage(result.payment(), null, config.frontendReturnBaseUrl()));
            return;
        }
        if ("POST".equals(method) && parts.length == 4 && "pay".equals(parts[1]) && "confirm".equals(parts[3])) {
            String token = parts[2];
            ConfirmInput input = readConfirmInput(exchange);
            ConfirmTxResult outcome = store.confirmPayment(token, input.status(), input.errorCode(), clock.instant());
            if (outcome.payment() == null) {
                writeHtml(exchange, 404, PaymentPageRenderer.renderNotFound());
                return;
            }
            if (outcome.dispatchWebhook()) {
                webhooks.dispatchPaymentResultAsync(outcome.payment());
            }
            String accept = exchange.getRequestHeaders().getFirst("Accept");
            if (accept != null && accept.contains("application/json")) {
                writeJson(exchange, 200, Map.of(
                        "paymentId", outcome.payment().paymentId,
                        "status", outcome.payment().status,
                        "completedAt", String.valueOf(outcome.payment().completedAt),
                        "alreadyFinalized", outcome.alreadyFinalized()
                ));
            } else {
                String notice = outcome.alreadyFinalized()
                        ? "Giao dịch đã được xử lý trước đó, không thu tiền lần hai."
                        : "Đã ghi nhận kết quả thanh toán và gửi webhook về hệ thống.";
                writeHtml(exchange, 200, PaymentPageRenderer.renderPaymentPage(outcome.payment(), notice, config.frontendReturnBaseUrl()));
            }
            return;
        }
        throw new HttpError(404);
    }

    private void handleControl(HttpExchange exchange, String method, String path) throws IOException {
        if ("GET".equals(method) && "/__sim/health".equals(path)) {
            writeJson(exchange, 200, Map.of("status", "UP", "storage", config.usesDatabase() ? "postgres" : "json"));
            return;
        }
        if ("GET".equals(method) && "/__sim/state".equals(path)) {
            writeJson(exchange, 200, store.snapshot());
            return;
        }
        if ("POST".equals(method) && "/__sim/scenario".equals(path)) {
            ScenarioControlRequest req = readJson(exchange, ScenarioControlRequest.class);
            writeJson(exchange, 200, store.configureScenario(req.nextPaymentFault(), req.nextRefundFault(), req.lateSuccessDelayMs()));
            return;
        }
        String[] parts = path.split("/");
        if ("POST".equals(method) && parts.length == 5 && "__sim".equals(parts[1])
                && "payments".equals(parts[2]) && "complete".equals(parts[4])) {
            UUID paymentId = UUID.fromString(parts[3]);
            CompleteRequest req = readOptionalJson(exchange, CompleteRequest.class);
            GatewayStatus status = req != null && req.status() != null ? req.status() : GatewayStatus.SUCCESS;
            String errorCode = status == GatewayStatus.FAILED
                    ? (req != null && req.errorCode() != null ? req.errorCode() : "DECLINED")
                    : null;
            PaymentRecord completed = completePaymentAndNotify(paymentId, status, errorCode);
            if (completed == null) {
                throw new HttpError(404);
            }
            writeJson(exchange, 200, completed);
            return;
        }
        if ("POST".equals(method) && parts.length == 7 && "__sim".equals(parts[1])
                && "refunds".equals(parts[2]) && "attempts".equals(parts[4]) && "complete".equals(parts[6])) {
            UUID refundId = UUID.fromString(parts[3]);
            UUID attemptId = UUID.fromString(parts[5]);
            CompleteRequest req = readOptionalJson(exchange, CompleteRequest.class);
            GatewayStatus status = req != null && req.status() != null ? req.status() : GatewayStatus.SUCCESS;
            String errorCode = status == GatewayStatus.FAILED
                    ? (req != null && req.errorCode() != null ? req.errorCode() : "REFUND_DECLINED")
                    : null;
            RefundAttemptRecord completed = completeRefundAndNotify(refundId, attemptId, status, errorCode);
            if (completed == null) {
                throw new HttpError(404);
            }
            writeJson(exchange, 200, completed.toResponse());
            return;
        }
        throw new HttpError(404);
    }

    private PaymentRecord completePaymentAndNotify(UUID paymentId, GatewayStatus status, String errorCode) {
        PaymentTransitionResult result = store.completePaymentById(paymentId, status, errorCode, clock.instant());
        if (result.payment() != null && result.dispatchWebhook()) {
            webhooks.dispatchPaymentResultAsync(result.payment());
        }
        return result.payment();
    }

    private RefundAttemptRecord completeRefundAndNotify(UUID refundId, UUID attemptId, GatewayStatus status, String errorCode) {
        RefundTransitionResult result = store.completeRefundAttempt(refundId, attemptId, status, errorCode, clock.instant());
        if (result.attempt() != null && result.dispatchWebhook()) {
            webhooks.dispatchRefundResultAsync(result.attempt());
        }
        return result.attempt();
    }

    private CreatePaymentResponse toCreateResponse(PaymentRecord payment) {
        String url = payment.status == GatewayStatus.PENDING ? paymentUrlFor(payment.token) : null;
        return new CreatePaymentResponse(payment.providerTransactionId, payment.status, payment.expiresAt, url);
    }

    private String paymentUrlFor(String token) {
        return config.publicOrigin().resolve("/pay/" + token).toString();
    }

    private void applyFaultAndReply(HttpExchange exchange, FaultMode fault, int status, Object body) throws IOException {
        if (fault == FaultMode.DROP_AFTER_COMMIT) {
            return;
        }
        if (fault == FaultMode.DELAY_AFTER_COMMIT) {
            try {
                Thread.sleep(3500L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
        }
        writeJson(exchange, status, body);
    }

    private ConfirmInput readConfirmInput(HttpExchange exchange) throws IOException {
        byte[] raw = exchange.getRequestBody().readAllBytes();
        if (raw.length == 0) {
            return new ConfirmInput(GatewayStatus.SUCCESS, null);
        }
        String contentType = exchange.getRequestHeaders().getFirst("Content-Type");
        if (contentType != null && contentType.contains("application/json")) {
            CompleteRequest req = mapper.readValue(raw, CompleteRequest.class);
            GatewayStatus status = req.status() != null ? req.status() : GatewayStatus.SUCCESS;
            return new ConfirmInput(status, req.errorCode());
        }
        Map<String, String> form = parseForm(new String(raw, StandardCharsets.UTF_8));
        String action = form.getOrDefault("action", "SUCCESS").trim().toUpperCase();
        GatewayStatus status = "FAILED".equals(action) ? GatewayStatus.FAILED : GatewayStatus.SUCCESS;
        return new ConfirmInput(status, form.get("errorCode"));
    }

    private static Map<String, String> parseForm(String body) {
        Map<String, String> result = new LinkedHashMap<>();
        for (String pair : body.split("&")) {
            int idx = pair.indexOf('=');
            if (idx > 0) {
                String key = URLDecoder.decode(pair.substring(0, idx), StandardCharsets.UTF_8);
                String val = URLDecoder.decode(pair.substring(idx + 1), StandardCharsets.UTF_8);
                result.put(key, val);
            }
        }
        return result;
    }

    private <T> T readJson(HttpExchange exchange, Class<T> type) throws IOException {
        try {
            return mapper.readValue(exchange.getRequestBody(), type);
        } catch (IOException ex) {
            throw new HttpError(400);
        }
    }

    private <T> T readOptionalJson(HttpExchange exchange, Class<T> type) {
        try {
            byte[] raw = exchange.getRequestBody().readAllBytes();
            if (raw.length == 0) {
                return null;
            }
            return mapper.readValue(raw, type);
        } catch (IOException ex) {
            throw new HttpError(400);
        }
    }

    private void writeJson(HttpExchange exchange, int status, Object body) throws IOException {
        byte[] bytes = mapper.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private void writeHtml(HttpExchange exchange, int status, String html) throws IOException {
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=UTF-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @Override
    public void close() {
        server.stop(0);
        scheduler.shutdownNow();
        executor.shutdownNow();
        webhooks.close();
        store.close();
    }

    private record ConfirmInput(GatewayStatus status, String errorCode) {
    }

    private static final class HttpError extends RuntimeException {
        private final int status;

        private HttpError(int status) {
            this.status = status;
        }
    }
}
