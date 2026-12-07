package com.example.simulator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;


import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import com.example.simulator.SimulatorModels.CreatePaymentRequest;
import com.example.simulator.SimulatorModels.CreatePaymentResponse;
import com.example.simulator.SimulatorModels.CreateRefundRequest;
import com.example.simulator.SimulatorModels.GatewayStatus;
import com.example.simulator.SimulatorModels.PaymentQueryResponse;
import com.example.simulator.SimulatorModels.RefundAttemptAbsence;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sun.net.httpserver.HttpServer;

@Testcontainers
class PostgresSimulatorTests {
    private static final String CRED_HEADER = "X-Provider-Key";
    private static final String CRED_VALUE = "pg-test-key";

    @Container
    static PostgreSQLContainer postgres = new PostgreSQLContainer("postgres:16-alpine");

    private final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void handlesConcurrentPaymentsAndRefundsInDedicatedSchema() throws Exception {
        AtomicInteger webhookCount = new AtomicInteger();
        HttpServer webhookReceiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        webhookReceiver.createContext("/webhook", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                webhookCount.incrementAndGet();
                exchange.sendResponseHeaders(204, -1);
            }
        });
        webhookReceiver.start();

        try {
            URI webhookUrl = URI.create("http://127.0.0.1:" + webhookReceiver.getAddress().getPort() + "/webhook");
            SimulatorConfig config = new SimulatorConfig(
                    0,
                    URI.create("http://localhost:8089"),
                    URI.create("http://localhost:5173/checkout"),
                    CRED_HEADER,
                    CRED_VALUE,
                    webhookUrl,
                    "pg-webhook-secret",
                    postgres.getJdbcUrl(),
                    postgres.getUsername(),
                    postgres.getPassword(),
                    "payment_simulator",
                    20
            );

            UUID singleCapturePaymentId = UUID.randomUUID();
            String singleCaptureToken;

            try (SimulatorServer server = new SimulatorServer(config, Clock.systemUTC())) {
                server.start();
                URI base = URI.create("http://127.0.0.1:" + server.port());

                try (Connection conn = DriverManager.getConnection(
                        postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
                     Statement stmt = conn.createStatement();
                     ResultSet rs = stmt.executeQuery(
                             "SELECT schema_name FROM information_schema.schemata WHERE schema_name = 'payment_simulator'")) {
                    assertTrue(rs.next());
                }

                int parallelCount = 20;
                try (ExecutorService pool = Executors.newFixedThreadPool(parallelCount)) {
                    List<Callable<Integer>> tasks = new ArrayList<>();
                    for (int i = 0; i < parallelCount; i++) {
                        tasks.add(() -> {
                            UUID paymentId = UUID.randomUUID();
                            CreatePaymentRequest req = new CreatePaymentRequest(
                                    paymentId, UUID.randomUUID(), 50000L, "VND", Instant.now().plus(15, ChronoUnit.MINUTES));
                            HttpResponse<String> createRes = postProvider(base.resolve("/v1/payments"), req);
                            assertEquals(200, createRes.statusCode());
                            CreatePaymentResponse created = mapper.readValue(createRes.body(), CreatePaymentResponse.class);
                            String token = created.paymentUrl().substring(created.paymentUrl().lastIndexOf('/') + 1);
                            HttpResponse<String> confirmRes = http.send(
                                    HttpRequest.newBuilder(base.resolve("/pay/" + token + "/confirm"))
                                            .header("Accept", "application/json")
                                            .header("Content-Type", "application/x-www-form-urlencoded")
                                            .POST(HttpRequest.BodyPublishers.ofString("action=SUCCESS"))
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString());
                            return confirmRes.statusCode();
                        });
                    }
                    for (Future<Integer> future : pool.invokeAll(tasks)) {
                        assertEquals(200, future.get());
                    }
                }

                CreatePaymentRequest targetReq = new CreatePaymentRequest(
                        singleCapturePaymentId, UUID.randomUUID(), 100000L, "VND", Instant.now().plus(15, ChronoUnit.MINUTES));
                CreatePaymentResponse targetCreated = mapper.readValue(
                        postProvider(base.resolve("/v1/payments"), targetReq).body(), CreatePaymentResponse.class);
                singleCaptureToken = targetCreated.paymentUrl().substring(targetCreated.paymentUrl().lastIndexOf('/') + 1);

                http.send(
                        HttpRequest.newBuilder(base.resolve("/pay/" + singleCaptureToken + "/confirm"))
                                .header("Accept", "application/json")
                                .header("Content-Type", "application/x-www-form-urlencoded")
                                .POST(HttpRequest.BodyPublishers.ofString("action=SUCCESS"))
                                .build(),
                        HttpResponse.BodyHandlers.discarding());

                int refundThreads = 10;
                AtomicInteger refundSuccesses = new AtomicInteger();
                AtomicInteger refundConflicts = new AtomicInteger();
                try (ExecutorService pool = Executors.newFixedThreadPool(refundThreads)) {
                    List<Callable<Void>> refundTasks = new ArrayList<>();
                    for (int i = 0; i < refundThreads; i++) {
                        refundTasks.add(() -> {
                            CreateRefundRequest refundReq = new CreateRefundRequest(
                                    UUID.randomUUID(),
                                    UUID.randomUUID(),
                                    singleCapturePaymentId,
                                    targetCreated.providerTransactionId(),
                                    60000L,
                                    "VND"
                            );
                            HttpResponse<String> res = postProvider(base.resolve("/v1/refunds"), refundReq);
                            if (res.statusCode() == 200) {
                                refundSuccesses.incrementAndGet();
                            } else if (res.statusCode() == 409) {
                                refundConflicts.incrementAndGet();
                            }
                            return null;
                        });
                    }
                    for (Future<Void> future : pool.invokeAll(refundTasks)) {
                        future.get();
                    }
                }
                assertEquals(1, refundSuccesses.get());
                assertEquals(refundThreads - 1, refundConflicts.get());

                UUID missingRefundId = UUID.randomUUID();
                UUID missingAttemptId = UUID.randomUUID();
                HttpResponse<String> missingRes = http.send(
                        HttpRequest.newBuilder(base.resolve("/v1/refunds/" + missingRefundId + "/attempts/" + missingAttemptId))
                                .header(CRED_HEADER, CRED_VALUE).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(404, missingRes.statusCode());
                RefundAttemptAbsence absence = mapper.readValue(missingRes.body(), RefundAttemptAbsence.class);
                assertEquals("REFUND_ATTEMPT_NOT_FOUND", absence.errorCode());
                assertNotNull(absence.completedAt());
            }

            try (SimulatorServer restarted = new SimulatorServer(config, Clock.systemUTC())) {
                restarted.start();
                URI base = URI.create("http://127.0.0.1:" + restarted.port());
                HttpResponse<String> queryRes = http.send(
                        HttpRequest.newBuilder(base.resolve("/v1/payments/" + singleCapturePaymentId))
                                .header(CRED_HEADER, CRED_VALUE).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(200, queryRes.statusCode());
                PaymentQueryResponse queried = mapper.readValue(queryRes.body(), PaymentQueryResponse.class);
                assertEquals(GatewayStatus.SUCCESS, queried.status());
            }
            assertTrue(webhookCount.get() > 0);
        } finally {
            webhookReceiver.stop(0);
        }
    }
    @Test
    void restrictedSimulatorRoleRestartsAgainstPrecreatedSchemaWithoutCrossSchemaAccess() throws Exception {
        String suffix = UUID.randomUUID().toString().replace("-", "");
        String role = "simulator_runtime_" + suffix;
        String schema = "payment_simulator_" + suffix;
        String foreignSchema = "payment_service_" + suffix;
        String dbPassword = "simulator-test-password";
        try (Connection admin = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement statement = admin.createStatement()) {
            statement.execute("CREATE ROLE " + role + " LOGIN PASSWORD '" + dbPassword + "'");
            statement.execute("CREATE SCHEMA " + schema + " AUTHORIZATION " + role);
            statement.execute("CREATE SCHEMA " + foreignSchema);
            statement.execute("CREATE TABLE " + foreignSchema + ".private_payments (id integer)");
            statement.execute("INSERT INTO " + foreignSchema + ".private_payments VALUES (1)");
        }

        URI webhook = URI.create("http://127.0.0.1:1/not-used");
        SimulatorConfig config = new SimulatorConfig(
                0, URI.create("http://localhost:8089"), URI.create("http://localhost:5173/checkout"),
                CRED_HEADER, CRED_VALUE, webhook, "pg-webhook-secret",
                postgres.getJdbcUrl(), role, dbPassword, schema, 5);
        UUID paymentId = UUID.randomUUID();
        UUID checkoutId = UUID.randomUUID();
        UUID missingRefundId = UUID.randomUUID();
        UUID missingAttemptId = UUID.randomUUID();
        String token;
        try (SimulatorServer server = new SimulatorServer(config, Clock.systemUTC())) {
            server.start();
            URI base = URI.create("http://127.0.0.1:" + server.port());
            CreatePaymentRequest request = new CreatePaymentRequest(
                    paymentId, checkoutId, 42000L, "VND", Instant.now().plus(15, ChronoUnit.MINUTES));
            HttpResponse<String> created = postProvider(base.resolve("/v1/payments"), request);
            assertEquals(200, created.statusCode());
            CreatePaymentResponse response = mapper.readValue(created.body(), CreatePaymentResponse.class);
            token = response.paymentUrl().substring(response.paymentUrl().lastIndexOf('/') + 1);

            HttpResponse<String> tombstone = http.send(
                    HttpRequest.newBuilder(base.resolve("/v1/refunds/" + missingRefundId + "/attempts/" + missingAttemptId))
                            .header(CRED_HEADER, CRED_VALUE).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(404, tombstone.statusCode());
        }

        assertThrows(SQLException.class, () -> {
            try (Connection restricted = DriverManager.getConnection(postgres.getJdbcUrl(), role, dbPassword);
                 Statement statement = restricted.createStatement()) {
                statement.executeQuery("SELECT * FROM " + foreignSchema + ".private_payments");
            }
        });

        try (SimulatorServer restarted = new SimulatorServer(config, Clock.systemUTC())) {
            restarted.start();
            URI base = URI.create("http://127.0.0.1:" + restarted.port());
            HttpResponse<String> query = http.send(
                    HttpRequest.newBuilder(base.resolve("/v1/payments/" + paymentId))
                            .header(CRED_HEADER, CRED_VALUE).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(200, query.statusCode());
            PaymentQueryResponse persisted = mapper.readValue(query.body(), PaymentQueryResponse.class);
            assertEquals(GatewayStatus.PENDING, persisted.status());
        }
        try (Connection admin = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement statement = admin.createStatement();
             ResultSet row = statement.executeQuery(
                     "SELECT token FROM " + schema + ".sim_payments WHERE payment_id = '" + paymentId + "'")) {
            assertTrue(row.next());
            assertEquals(token, row.getString(1));
        }
        try (Connection admin = DriverManager.getConnection(
                postgres.getJdbcUrl(), postgres.getUsername(), postgres.getPassword());
             Statement statement = admin.createStatement();
             ResultSet row = statement.executeQuery(
                     "SELECT count(*) FROM " + schema + ".sim_closed_missing_attempts WHERE refund_id = '" +
                             missingRefundId + "' AND attempt_id = '" + missingAttemptId + "'")) {
            assertTrue(row.next());
            assertEquals(1, row.getInt(1));
        }


    }

    private HttpResponse<String> postProvider(URI uri, Object body) throws Exception {
        return http.send(
                HttpRequest.newBuilder(uri)
                        .header(CRED_HEADER, CRED_VALUE)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }
}
