# Execution Plan & Checklist: Payment Provider Simulator

Date: 2026-11-25

## Status

In Progress (awaiting final test verification)

## Outcome

Deploy a standalone external Payment Provider Simulator (`payment-simulator`) outside `payment-service` Spring Boot application, running as a separate JVM process inside the `payment-service` container on loopback HTTP (`127.0.0.1:8089`, published `8089:8089`), implementing the full `DEMO_PROVIDER` HTTP + customer `/pay/{token}` + signed HMAC-SHA256 webhook lifecycle with atomic JSON snapshot persistence.

## Context

- Authority: `docs/requirements/payments.md`, `docs/engineering.md`, `payment-service` `ProviderContracts.java`, `ProviderHttpGateway.java`, `ProviderWebhookController.java`, and user-approved sequence diagram (25/11/2026).
- `ProviderHttpGateway` enforces HTTPS or loopback HTTP (`127.0.0.1` / `localhost`). Co-locating `payment-simulator` in the same container as `payment-service` allows `http://127.0.0.1:8089` without TLS while keeping process, classpath, and storage completely isolated.
- DB ownership rule (`docs/engineering.md`): `payment-simulator` must NOT touch PostgreSQL schema `payment_service`. State is stored in-memory with atomic JSON snapshot persistence (`SIMULATOR_STATE_FILE=/tmp/payment-simulator-state.json`).

## Architecture & Scope

- **Standalone module (`payment-simulator/`, sibling of `payment-service/`):**
  - `SimulatorConfig`: loads `SIMULATOR_PORT` (8089), `SIMULATOR_PUBLIC_ORIGIN` (`http://localhost:8089`), `SIMULATOR_FRONTEND_RETURN_URL` (`http://localhost:5173/checkout`), `SIMULATOR_CREDENTIAL_HEADER` (`X-Provider-Key`), `SIMULATOR_CREDENTIAL`, `SIMULATOR_WEBHOOK_URL`, `SIMULATOR_WEBHOOK_SECRET`, `SIMULATOR_STATE_FILE` (`/tmp/payment-simulator-state.json`), and PostgreSQL config (`SIMULATOR_DB_URL`, `SIMULATOR_DB_USERNAME`, `SIMULATOR_DB_PASSWORD`, `SIMULATOR_DB_SCHEMA=payment_simulator`, `SIMULATOR_DB_POOL_SIZE=20`).
  - `SimulatorStore` / `PostgresStateStore` / `JsonStateStore`: uses PostgreSQL with dedicated schema `payment_simulator`, HikariCP pool, and row-level locking (`SELECT ... FOR UPDATE`) when `SIMULATOR_DB_URL` is configured; falls back to atomic JSON snapshot persistence when `SIMULATOR_DB_URL` is unset.
  - `WebhookDispatcher`: async HMAC-SHA256 (`X-Webhook-Timestamp`, `X-Webhook-Signature`) webhook delivery with retry backoff until `204`/`200`/`409`.
  - `PaymentPageRenderer`: HTML5 UI for `/pay/{token}` with simulation badge (`Giả lập — không phát sinh tiền thật`) and Confirm (`SUCCESS`) / Decline (`FAILED`) actions.
  - `SimulatorServer`: HTTP endpoints for Provider API, Customer UI, and `/__sim/*` scenario controls.
- **Container & Compose wiring (Option A — separate container sharing loopback network):**
  - `payment-simulator/Dockerfile`: standalone Maven/Java 21 image building `payment-simulator.jar` and running `java -jar target/payment-simulator.jar`.
  - `payment-service/Dockerfile`: clean `payment-service`-only image (`mvn spring-boot:run`).
  - `compose.yaml` & `up.sh`: defines separate `payment-simulator` service with `network_mode: "service:payment-service"`, keeping loopback `127.0.0.1:8089` / `127.0.0.1:8086` and publishing ports `8086:8086`, `8089:8089` on `payment-service`.

## Checklist

### 1. Standalone Simulator Implementation (`payment-simulator/`)
- [x] `pom.xml` with Java 21, Jackson (`databind` + `jsr310`), JUnit 5, `maven-shade-plugin`
- [x] `POST /v1/payments`: credential check (`401`), validation (`400`), expiry check (`409`), idempotency by `paymentId` (`200`/`409`), fault injection (`REJECT`, `DROP_AFTER_COMMIT`, `DELAY_AFTER_COMMIT`, `LATE_SUCCESS`)
- [x] `GET /v1/payments/{paymentId}`: status query, auto-expiration (`LINK_EXPIRED`) + webhook dispatch
- [x] `POST /v1/refunds`: credential check, payment `SUCCESS` & `providerTransactionId` check, obligation & over-refund check (`409`), idempotency by `(refundId, attemptId)`, reject `409` if attempt already closed by `GET`, fault injection (`REJECT`, `PENDING`, `LATE_SUCCESS`, `DROP_AFTER_COMMIT`, `DELAY_AFTER_COMMIT`)
- [x] `GET /v1/refunds/{refundId}/attempts/{attemptId}`: attempt lookup (`200`) or persistent closed-missing tombstone (`404` `REFUND_ATTEMPT_NOT_FOUND` with stable `providerRefundId` and `completedAt`)
- [x] `GET /pay/{token}` & `POST /pay/{token}/confirm`: HTML page + single-capture confirmation (`SUCCESS` / `FAILED`) + signed `payment.result` webhook + configurable frontend return link (`SIMULATOR_FRONTEND_RETURN_URL`)
- [x] `/__sim/*` control endpoints: `/__sim/health`, `/__sim/state`, `/__sim/scenario`, `/__sim/payments/{paymentId}/complete`, `/__sim/refunds/{refundId}/attempts/{attemptId}/complete`
- [x] `SimulatorStore` abstraction with `PostgresStateStore` (dedicated schema `payment_simulator`, HikariCP, row-level `FOR UPDATE` locking) and `JsonStateStore` fallback

### 2. Container & Runtime Wiring
- [x] `payment-simulator/Dockerfile` building and running standalone `payment-simulator.jar`
- [x] `payment-service/Dockerfile` restored to standalone `payment-service` container
- [x] `compose.yaml` & `up.sh` running `payment-simulator` as a separate container (`network_mode: "service:payment-service"`) with `PAYMENT_PROVIDER_*`, `PAYMENT_REFUND_QUERY_INTERVAL`, `SIMULATOR_*` (including `SIMULATOR_DB_*` with schema `payment_simulator`), and ports `8086:8086`, `8089:8089`

### 3. Validation
- [x] `mvn -B test package -f payment-simulator/pom.xml` (`PostgresSimulatorTests`: 1/1 passed, `SimulatorServerTests`: 2/2 passed)
- [x] `mvn -B -Dtest=ProviderHttpContractTests test -f payment-service/pom.xml` (`ProviderHttpContractTests`: 6/6 passed)
- [ ] Docker build & compose smoke test (`docker compose -p ecommerce up -d --build payment-service` — requires `.env` with `DB_JDBC_URL`)

## Risks And Recovery

- `payment-service` container mounts `./payment-service/src:/app/src:ro`; simulator jar lives at `/app/simulator/target/payment-simulator.jar` inside the image so source volume mount does not shadow it.
- Restarting `payment-service` container preserves `/tmp/payment-simulator-state.json`; recreating the container resets simulator state cleanly.
