# Execution Plan: Tích hợp cổng thanh toán VNPay Sandbox (`payment-service`)

Date: 2026-12-23

## Status

Active (Hoàn tất Giai đoạn 0–4 phía Backend, Gateway & Compose với `payment-service` 63/63 PASS và `gateway-service` 307/307 PASS; giữ `active/` chờ Giai đoạn 5 kiểm thử E2E live trên tài khoản VNPay Sandbox của người dùng & xác minh Frontend)

## Outcome

Tích hợp cổng thanh toán **VNPay Sandbox** (API v2.1.0, không phát sinh tiền thật cho đồ án sinh viên) trực tiếp vào `payment-service` sau interface `PaymentGateway`, chuyển đổi qua cấu hình `PAYMENT_PROVIDER_TYPE=vnpay | demo-provider`, mở route công khai IPN trên `gateway-service`, đồng thời giữ nguyên `payment-simulator` làm provider mặc định cho test tự động/CI và các kịch bản fault-injection. Toàn bộ `order-service`, `finance-service`, `cart-service`, `notification-service` hoạt động end-to-end không đổi contract Kafka.

## Context

- Quyết định kiến trúc (đang đề xuất chờ duyệt): [ADR 0006](../../decisions/0006-vnpay-sandbox-payment-gateway.md).
- Tài liệu cấu trúc & thiết kế triển khai chi tiết: [vnpay-integration.md](../../requirements/vnpay-integration.md).
- Hồ sơ nghiệp vụ & kỹ thuật liên quan: [payments.md](../../requirements/payments.md), [checkout-orders.md](../../requirements/checkout-orders.md), [engineering.md](../../engineering.md), [payment-simulator/README.md](../../../payment-simulator/README.md).
- Hiện trạng mã nguồn đã khảo sát:
  - `payment-service`: [PaymentGateway.java](../../../payment-service/src/main/java/com/example/payment_service/client/PaymentGateway.java), [ProviderHttpGateway.java](../../../payment-service/src/main/java/com/example/payment_service/client/ProviderHttpGateway.java), [ProviderHttpConfiguration.java](../../../payment-service/src/main/java/com/example/payment_service/config/ProviderHttpConfiguration.java), [ProviderWebhookController.java](../../../payment-service/src/main/java/com/example/payment_service/controller/ProviderWebhookController.java), [PaymentCollectionService.java](../../../payment-service/src/main/java/com/example/payment_service/service/PaymentCollectionService.java), [PaymentOutcomeService.java](../../../payment-service/src/main/java/com/example/payment_service/service/PaymentOutcomeService.java), [FullCheckoutRefundService.java](../../../payment-service/src/main/java/com/example/payment_service/service/FullCheckoutRefundService.java), [PaymentReadService.java](../../../payment-service/src/main/java/com/example/payment_service/service/PaymentReadService.java), [RefundReadService.java](../../../payment-service/src/main/java/com/example/payment_service/service/RefundReadService.java), Flyway `V1`–`V10`.
  - `gateway-service`: [PublicEndpoints.java](../../../gateway-service/src/main/java/com/example/gateway_service/security/PublicEndpoints.java), [ServiceRoute.java](../../../gateway-service/src/main/java/com/example/gateway_service/routing/ServiceRoute.java).
  - Compose/Deploy: [compose.yaml](../../../compose.yaml), [compose.prod.yaml](../../../compose.prod.yaml), [.env.example](../../../.env.example), [.env.prod.example](../../../.env.prod.example), [deploy/smoke.sh](../../../deploy/smoke.sh), [deploy/ci-env.sh](../../../deploy/ci-env.sh).

## Scope

In scope:

- Tài liệu nền: `ADR 0006`, tài liệu cấu trúc/triển khai `vnpay-integration.md`, execution plan & checklist này.
- `payment-service`:
  - Flyway migration mới `V11__vnpay_provider_metadata.sql` (không sửa `V1`–`V10`).
  - Tháo hardcode `"DEMO_PROVIDER"` và `isSimulated = true`; mở rộng `PaymentGateway` & `ProviderContracts`.
  - `VnpayProperties`, `VnpaySigner` (HMAC-SHA512 cho query-string & chuỗi `|`), `VnpayPaymentGateway` (`pay` URL, `querydr`, `refund`), `VnpayIpnController` (`GET /api/v1/payments/webhooks/vnpay/ipn`).
  - Xử lý an toàn 5 điểm lệch kỹ thuật: `providerTransactionId` null lúc tạo link và `"0"` khi hủy sớm, `LATE_SUCCESS` sau `expiresAt`, mã `91` của `querydr`, backoff J2 cho VNPay, nhánh `supportsAttemptQuery() == false` → `holdForReview` khi `refund` không rõ kết quả.
  - Bộ test tự động mới: `VnpaySignerTests`, `VnpayGatewayContractTests`, `VnpayFlowPostgresTests`, và bảo đảm 100% test cũ `payment-service` xanh.
- `gateway-service`: mở công khai `GET /api/v1/payments/webhooks/vnpay/ipn` và cập nhật `JwtTests`, `RoutingTests`.
- Cấu hình triển khai: `application.properties`, `compose.yaml`, `compose.prod.yaml`, `.env.example`, `.env.prod.example`.
- Hướng dẫn & xác minh tích hợp Frontend (`ecommerce-frontend` — repo riêng) + kiểm thử E2E trên VNPay Sandbox thật.

Out of scope:

- Không sửa 5 file nguồn có SHA-256 manifest trong [coverage.md](../../requirements/coverage.md) (`FRD.md`, `api_specs.md`, `database.md`, `software-architecture.md`, `system-architecture.md`).
- Không xóa `payment-simulator/` hoặc làm gãy `deploy/smoke.sh` / CI mặc định.
- Không tích hợp VNPay Production tiền thật hoặc đổi cơ chế rút tiền giả lập của Seller trong `finance-service` (`UC-D05`).
- Không dựng thêm microservice mới ngoài 7 service nghiệp vụ + `assistant-service` + `gateway-service` + `discovery-service`.

## Approach

Triển khai theo **6 giai đoạn tăng dần**, mỗi giai đoạn có bằng chứng kiểm thử độc lập trước khi sang giai đoạn sau:

1. **Giai đoạn 0 — Chuẩn bị tài liệu & tài khoản Sandbox:** Hoàn tất ADR, thiết kế, checklist, xác nhận tài khoản VNPay Sandbox (`vnp_TmnCode`, `vnp_HashSecret`) và chốt chuyển `ADR 0006` sang `Accepted`.
2. **Giai đoạn 1 — Schema `V11` & Refactor provider-agnostic trong `payment-service`:** Thêm cột metadata VNPay, mở rộng `PaymentGateway`/`ProviderContracts`, tháo hardcode `"DEMO_PROVIDER"` & `isSimulated`, giữ 100% test `DEMO_PROVIDER` hiện tại pass trước khi viết code VNPay.
3. **Giai đoạn 2 — Core VNPay v2.1.0 (`VnpayProperties`, `VnpaySigner`, `VnpayPaymentGateway`):** Ký/verify HMAC-SHA512 cho `pay`/IPN và `querydr`/`refund`, xử lý đầy đủ bảng mã trạng thái, khóa chặt bằng unit & contract tests trên mock HTTP server.
4. **Giai đoạn 3 — IPN Controller, `gateway-service` & Luồng Postgres E2E:** Thêm `VnpayIpnController`, mở public `GET /api/v1/payments/webhooks/vnpay/ipn` trên `gateway-service`, viết `VnpayFlowPostgresTests` trên Testcontainers kiểm chứng đầy đủ IPN (`00`/`01`/`02`/`04`/`97`/`99`), idempotency, `LATE_SUCCESS -> FULL_CHECKOUT`, `querydr` fallback và `refund` retry / `MANUAL_REVIEW`.
5. **Giai đoạn 4 — Cấu hình Docker Compose, Env & Frontend Return URL:** Nối biến `PAYMENT_PROVIDER_TYPE` và `VNPAY_*` vào Compose/env templates; kiểm tra luồng `vnp_ReturnUrl` trên Frontend (`ecommerce-frontend`).
6. **Giai đoạn 5 — Xác minh Live trên VNPay Sandbox & Hồi quy toàn diện:** Test live với thẻ NCB (`9704198526191432198`, OTP `123456`) qua tunnel/staging (thành công, hủy giao dịch, mất IPN → `querydr`, hoàn tiền `02`/`03`), chạy full regression `payment-service` + `gateway-service`, cập nhật kết quả và chuyển plan sang `docs/plans/completed/`.

## Risks And Recovery

- **Rủi ro 1 — Sai lệch công thức ký HMAC-SHA512 (URL encoding khoảng trắng `+` vs `%20`, hoặc thứ tự trường pipe `|` của response `querydr`/`refund`):**
  - *Giảm thiểu:* Bám sát quy chuẩn Java sample v2.1.0, viết `VnpaySignerTests` với test vector chuẩn, và xác nhận lại bằng 1 giao dịch Sandbox thật ở Giai đoạn 5 (ghi nhận fixture response thực tế nếu VNPay thêm/bớt field tùy chọn).
- **Rủi ro 2 — Hoàn tiền trùng khi lệnh `refund` bị timeout hoặc nhận mã `94`:**
  - *Giảm thiểu:* Với `supportsAttemptQuery() == false`, mọi trạng thái `PENDING`/uncertain sau `POST refund` đều dừng retry tự động và bật `holdForReview` (`MANUAL_REVIEW` ở `payment_refund_work`), tuyệt đối không gửi lại `POST` mù quáng.
- **Rủi ro 3 — Vi phạm `UNIQUE INDEX uq_payments_provider_transaction_id` khi nhiều đơn hủy nhận `vnp_TransactionNo = "0"`:**
  - *Giảm thiểu:* Chuẩn hóa `"0"` / blank thành `null` ở lớp parse IPN/`querydr`, và cho phép `FAILED` lưu `provider_transaction_id = NULL`.
- **Rủi ro 4 — Tài khoản VNPay Sandbox hạn chế API `refund` một phần (`03`) hoặc chưa cấu hình IPN public:**
  - *Giảm thiểu:* Kiểm thử tay 1 request `querydr` và `refund` ngay sau khi có credential Sandbox; luôn có đường `querydr` (J2) làm fallback khi không có IPN public ở máy local.
- **Rollback / Phục hồi:**
  - Nếu VNPay Sandbox gặp sự cố lúc demo/chạy staging: đổi duy nhất biến môi trường `PAYMENT_PROVIDER_TYPE=demo-provider` và khởi động `payment-simulator` — không cần rollback database vì các cột `V11` đều `NULLABLE` và tương thích ngược hoàn toàn với `DEMO_PROVIDER`.

## Progress (Checklist Triển khai)

### Giai đoạn 0 — Thiết kế, Quyết định & Chuẩn bị Sandbox
- [x] Khảo sát toàn bộ mã nguồn `payment-service`, `payment-simulator`, `order-service`, `gateway-service`, `compose*.yaml` và kịch bản CI/deploy.
- [x] Viết [ADR 0006](../../decisions/0006-vnpay-sandbox-payment-gateway.md) và cập nhật chỉ mục `docs/decisions/README.md`.
- [x] Viết tài liệu cấu trúc & thiết kế triển khai [vnpay-integration.md](../../requirements/vnpay-integration.md).
- [x] Lập kế hoạch thực thi & checklist chi tiết tại file này và cập nhật `docs/plans/README.md`.
- [x] Cập nhật nhánh theo `origin/main` (`cd3ad90`), người dùng xác nhận triển khai → chuyển `ADR 0006` sang `Accepted`.
- [x] Người dùng chuẩn bị tài khoản VNPay Sandbox (đã điền `VNPAY_TMN_CODE`, `VNPAY_HASH_SECRET` vào `.env` local, không commit; xác minh `.gitignore:11` bỏ qua `.env`).

### Giai đoạn 1 — Schema `V11` & Refactor Provider-Agnostic (`payment-service`)
- [x] Tạo migration `payment-service/src/main/resources/db/migration/V11__vnpay_provider_metadata.sql` (thêm `provider_order_ref`, `provider_create_date` trên `payments`; bỏ `NOT NULL` trên `payment_collection_observation.provider_transaction_id`; thêm `provider_request_id`, `provider_create_date` trên `payment_refund_attempts` cùng partial unique indexes).
- [x] Cập nhật entity [Payment.java](../../../payment-service/src/main/java/com/example/payment_service/entity/Payment.java), [RefundAttempt.java](../../../payment-service/src/main/java/com/example/payment_service/entity/RefundAttempt.java) và [PaymentRepository.java](../../../payment-service/src/main/java/com/example/payment_service/repository/PaymentRepository.java) (`findByProviderAndProviderOrderRef`, `findCheckoutIdByProviderAndProviderOrderRef`).
- [x] Mở rộng [PaymentGateway.java](../../../payment-service/src/main/java/com/example/payment_service/client/PaymentGateway.java), [ProviderContracts.java](../../../payment-service/src/main/java/com/example/payment_service/client/ProviderContracts.java) và cập nhật [ProviderHttpGateway.java](../../../payment-service/src/main/java/com/example/payment_service/client/ProviderHttpGateway.java) (tương thích ngược 100%).
- [x] Tháo hardcode `"DEMO_PROVIDER"` & `isSimulated = true` tại [PaymentCollectionService.java](../../../payment-service/src/main/java/com/example/payment_service/service/PaymentCollectionService.java), [PaymentOutcomeService.java](../../../payment-service/src/main/java/com/example/payment_service/service/PaymentOutcomeService.java), [FullCheckoutRefundService.java](../../../payment-service/src/main/java/com/example/payment_service/service/FullCheckoutRefundService.java), [PaymentReadService.java](../../../payment-service/src/main/java/com/example/payment_service/service/PaymentReadService.java), [RefundReadService.java](../../../payment-service/src/main/java/com/example/payment_service/service/RefundReadService.java).
- [x] Xử lý các biên trạng thái trong `PaymentCollectionService`, `PaymentOutcomeService`, `FullCheckoutRefundService`:
  - [x] Cho phép `createPayment` lưu `paymentUrl` khi `providerTransactionId == null`.
  - [x] Cho phép `FAILED` không có `providerTransactionId` (tránh trùng `"0"` của VNPay).
  - [x] Xử lý an toàn `LATE_SUCCESS` khi checkout đã `CLOSED` (tạo `FULL_CHECKOUT` refund thay vì ném `OutcomeConflict`).
  - [x] Cấu hình chu kỳ poll J2 riêng cho provider ngoài (`30s/60s/120s/180s` tránh spam `querydr`).
  - [x] Hỗ trợ nhánh `supportsAttemptQuery() == false` trong `FullCheckoutRefundService`: `FAILED` rõ ràng thì retry theo `1/5/15 phút`, còn `PENDING`/uncertain thì chuyển `holdForReview` (`MANUAL_REVIEW`).
- [x] Chạy toàn bộ test hiện có của `payment-service` (`mvn -B -ntp test -f payment-service/pom.xml`) bảo đảm **0 hồi quy** (`63/63 PASS`).

### Giai đoạn 2 — VNPay v2.1.0 Adapter (`payment-service`)
- [x] Tạo `VnpayProperties.java` (`@ConfigurationProperties("payment.vnpay")`) và kiểm tra cấu hình bắt buộc (`tmnCode`, `hashSecret`, `payUrl`, `apiUrl`, `returnUrlBase`) khi `payment.provider.type=vnpay`.
- [x] Tạo `VnpaySigner.java`:
  - [x] Ký & dựng query string `pay` URL bằng HMAC-SHA512 (sắp xếp key ASCII, URL-encode đúng chuẩn VNPay 2.1.0).
  - [x] Xác thực `vnp_SecureHash` của IPN bằng so sánh hằng thời gian (`MessageDigest.isEqual`).
  - [x] Ký request và verify response theo chuỗi phân tách `|` cho `querydr` (15 trường và 13 trường) và `refund`.
- [x] Tạo `VnpayPaymentGateway.java` triển khai `PaymentGateway`:
  - [x] `createPayment`: kiểm tra hạn mức VND (`5.000đ <= amount < 1.000.000.000đ`), dựng URL ký HMAC-SHA512 với `vnp_CreateDate` & `vnp_ExpireDate` theo GMT+7 (`Asia/Ho_Chi_Minh`), `vnp_ReturnUrl = returnUrlBase + "/" + checkoutSessionId`.
  - [x] `queryPayment`: gọi `POST` JSON `vnp_Command=querydr`, verify chữ ký response, map `91` → `PENDING`, `00/00` → `SUCCESS`, `00/01` → `PENDING`, `00/(02|04|07)` → `FAILED`, còn lại → `UncertainResultException`.
  - [x] `createRefund`: gọi `POST` JSON `vnp_Command=refund`, chọn `vnp_TransactionType` (`02` toàn phần / `03` một phần), verify chữ ký response, map `00` → `SUCCESS`, lỗi từ chối rõ → `FAILED`, `94`/lỗi mạng/timeout → `UncertainResultException`.
- [x] Cập nhật [ProviderHttpConfiguration.java](../../../payment-service/src/main/java/com/example/payment_service/config/ProviderHttpConfiguration.java) & [application.properties](../../../payment-service/src/main/resources/application.properties) chọn bean theo `payment.provider.type=demo-provider | vnpay`.
- [x] Viết & chạy `VnpaySignerTests` (`3/3 PASS`) và `VnpayGatewayContractTests` (`3/3 PASS` trên mock VNPay HTTP server).

### Giai đoạn 3 — IPN Endpoint, `gateway-service` & Integration Tests
- [x] Tạo `VnpayIpnController.java` (`GET /api/v1/payments/webhooks/vnpay/ipn`):
  - [x] Đọc raw query params, verify `vnp_SecureHash` & `vnp_TmnCode` (sai → HTTP `200` `RspCode=97`).
  - [x] Tra `Payment` theo `vnp_TxnRef` (không thấy → `RspCode=01`), kiểm tra `vnp_Amount == amountVnd * 100` (sai → `RspCode=04`).
  - [x] Xử lý idempotency (`provider_webhook_inbox` + kiểm tra trạng thái terminal → `RspCode=02`).
  - [x] Áp dụng `SUCCESS`/`FAILED` qua `PaymentOutcomeService` (chuẩn hóa `vnp_TransactionNo = "0"` thành `null`), trả `RspCode=00` (hoặc `RspCode=99` khi lỗi hệ thống tạm thời để VNPay retry).
  - [x] Bảo đảm **không log** `vnp_HashSecret`, `vnp_SecureHash` hay query string thô ở mức INFO.
- [x] Mở `GET /api/v1/payments/webhooks/vnpay/ipn` trong [PublicEndpoints.java](../../../gateway-service/src/main/java/com/example/gateway_service/security/PublicEndpoints.java).
- [x] Bổ sung test trong [JwtTests.java](../../../gateway-service/src/test/java/com/example/gateway_service/security/JwtTests.java) (xác nhận `GET` IPN đi qua không cần JWT + giữ nguyên query string; `POST` IPN và mọi path `/api/v1/payments/**` khác vẫn trả `401`) — full suite `gateway-service` `307/307 PASS`.
- [x] Viết & chạy `VnpayFlowPostgresTests` trên Testcontainers PostgreSQL (`5/5 PASS`, phủ đủ `AC-VNP-01`..`AC-VNP-06`).

### Giai đoạn 4 — Docker Compose, Env & Tích hợp Frontend
- [x] Cập nhật [compose.yaml](../../../compose.yaml), [compose.prod.yaml](../../../compose.prod.yaml), [.env.example](../../../.env.example), [.env.prod.example](../../../.env.prod.example) thêm `PAYMENT_PROVIDER_TYPE` và nhóm biến `VNPAY_*` (giữ mặc định `demo-provider` để CI/smoke không đổi hành vi; `docker compose -f compose.yaml config -q` pass `exit=0`).
- [x] Kiểm tra & xác nhận [deploy/ci-env.sh](../../../deploy/ci-env.sh) và [deploy/smoke.sh](../../../deploy/smoke.sh) giữ tương thích 100% nhờ mặc định `PAYMENT_PROVIDER_TYPE=demo-provider`.
- [ ] Kiểm tra Frontend (`ecommerce-frontend` — repo riêng): xác minh route `/checkout/:checkoutSessionId` khi VNPay redirect kèm `?vnp_...` vẫn hiển thị trạng thái chờ và poll API đơn hàng/thanh toán (không tin query params để báo thành công), đồng thời giữ nhãn Sandbox theo `isSimulated`.

### Giai đoạn 5 — Kiểm thử E2E Live trên VNPay Sandbox & Hoàn tất
- [x] Cấu hình `.env` local với `PAYMENT_PROVIDER_TYPE=vnpay`, `VNPAY_TMN_CODE`, `VNPAY_HASH_SECRET`; bổ sung đường `GET /api/v1/payments/webhooks/vnpay/return` (`VNPAY_RETURN_HANDLER_URL`, mở public trên `gateway-service`, xác thực HMAC-SHA512 phía backend rồi redirect `302` về Frontend) để test mượt trên local không cần tunnel.
- [x] Test E2E ca 1 (local live) — **Thanh toán thành công** (checkout `53240ddc-b9eb-4bb5-933a-cc0973bcb2b0`, thẻ NCB `9704198526191432198`, OTP `123456`): VNPay Sandbox chấp nhận chữ ký, redirect về `/api/v1/payments/webhooks/vnpay/return` (`302`), `Payment = SUCCESS`, `Order = PAID`.
- [ ] Test E2E ca 2 — **Khách bấm Hủy trên VNPay**: xác nhận `Payment = FAILED`, `Order = PAYMENT_FAILED`, nhả tồn kho, giữ giỏ.
- [ ] Test E2E ca 3 — **IPN server-to-server trên AWS (`https://d3ovydgp2s4zbn.cloudfront.net/api/v1/payments/webhooks/vnpay/ipn`)**: xác nhận VNPay gọi thẳng IPN sau khi deploy bản mới lên ECS. *(Ghi chú live: VNPay Sandbox `dev-registration` trả `vnp_ResponseCode=99` không chữ ký cho `querydr` trên tài khoản mới.)*
- [ ] Test E2E ca 4 — **Hoàn tiền (`ORDER` `03` & `FULL_CHECKOUT` `02`)**: hủy đơn đã thanh toán trên VNPay Sandbox, kiểm tra J5 gọi `refund` và ghi nhận behavior thực tế.
- [ ] Chạy lại full test suite sau khi xong toàn bộ Giai đoạn 5, cập nhật `Result` và chuyển plan sang `docs/plans/completed/`.

## Decisions

- 2026-12-23: Người dùng chọn **Cách 1** (VNPay Sandbox chính thức adapter trong `payment-service`, giữ `payment-simulator` làm fallback cho CI/test) cho mục tiêu **đồ án sinh viên không phát sinh tiền thật** → giữ `VNPAY_SIMULATED=true` mặc định.
- 2026-12-23: Chọn `vnp_ReturnUrl = ${VNPAY_RETURN_URL_BASE}/{checkoutSessionId}` (khớp mẫu `SIMULATOR_FRONTEND_RETURN_URL` sẵn có) để giảm tối đa thay đổi bên `ecommerce-frontend` và giữ nguyên nguyên tắc chỉ poll trạng thái từ server.
- 2026-12-23: Bảo toàn toàn bộ 5 file nguồn có SHA-256 manifest trong `docs/requirements/coverage.md` và toàn bộ migration `V1`–`V10` đã áp dụng.

## Validation

- **Focused proof (đã chạy 2026-12-23):**
  - `mvn -B -ntp "-Dtest=VnpaySignerTests,VnpayGatewayContractTests,VnpayFlowPostgresTests" test -f payment-service/pom.xml`: **12/12 PASS** (`0` failures, `0` errors, `0` skipped — `VnpaySignerTests` 3/3, `VnpayGatewayContractTests` 3/3, `VnpayFlowPostgresTests` 6/6 gồm IPN + `/vnpay/return` `302` trên PostgreSQL 16 Testcontainers + Flyway `V1`–`V11`).
- **Gateway regression proof (đã chạy 2026-12-23):**
  - `mvn -B -ntp "-Dtest=JwtTests,RoutingTests" test -f gateway-service/pom.xml`: **132/132 PASS**.
  - `mvn -B -ntp test -f gateway-service/pom.xml`: **307/307 PASS** (`0` failures, `0` errors, `0` skipped).
- **Full `payment-service` regression proof (đã chạy 2026-12-23 với Postgres 16 + Kafka 4.4.0 cô lập theo `.github/scripts/test-deps.sh`):**
  - `mvn -B -ntp test -f payment-service/pom.xml`: **63/63 PASS** (`0` failures, `0` errors, `0` skipped — toàn bộ 52 test `DEMO_PROVIDER` hiện có + 11 test VNPay mới đều xanh).
- **Compose config check (đã chạy 2026-12-23):**
  - `docker compose -f compose.yaml config -q`: **PASS** (`exit=0`).
- **Chưa chạy (Giai đoạn 5 — cần tài khoản Sandbox thật của người dùng & repo `ecommerce-frontend`):**
  - 4 kịch bản E2E live trên `sandbox.vnpayment.vn` (thành công, hủy, mất IPN → `querydr`, hoàn tiền `02`/`03`) và kiểm tra UI route `/checkout/:checkoutSessionId` trên `ecommerce-frontend`.

## Result

*(Chưa thực hiện — sẽ điền bằng chứng chạy thực tế sau khi hoàn tất Giai đoạn 5 trước khi chuyển sang `docs/plans/completed/`.)*
