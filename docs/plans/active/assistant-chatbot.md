# Execution Plan: Triển khai Assistant Chatbot (`assistant-service`)

Date: 2026-12-13

## Status

Active

## Outcome

Xây dựng hoàn chỉnh trợ lý mua sắm và tra cứu chính sách (`assistant-service`, Java 21 / Spring Boot) chạy sau `gateway-service`, sử dụng kiến trúc 4 tầng ("luật trước, AI sau") với `gemini-3.5-flash-lite` cho Tầng 3, kho chính sách BM25 phân quyền theo `audience`, lưu trữ state trên PostgreSQL schema `assistant` (không thêm Redis), bảo đảm chỉ `CUSTOMER` và `SELLER` đã đăng nhập truy cập đúng dữ liệu được phép, và vượt qua bộ đánh giá offline + kiểm thử bảo mật phủ âm.

## Context

- Quyết định kiến trúc đã phê duyệt: [ADR 0005](../../decisions/0005-assistant-chatbot.md).
- Đặc tả yêu cầu & hợp đồng API: [assistant.md](../../requirements/assistant.md).
- Quy tắc nền tảng & hiện trạng hệ thống: [engineering.md](../../engineering.md), [NFR.md](../../NFR.md), [catalog.md](../../requirements/catalog.md), [parameters.md](../../requirements/parameters.md), [checkout-orders.md](../../requirements/checkout-orders.md), [payments.md](../../requirements/payments.md), [finance.md](../../requirements/finance.md), [identity.md](../../requirements/identity.md), [notifications.md](../../requirements/notifications.md).
- Hiện trạng dịch vụ: `product-service` đã hoàn thiện OpenSearch search (`G-06`, `P-37`) và `InventoryAvailabilityCache`; `cart-service`, `order-service`, `payment-service` hiện mới ở mức scaffold nên MVP chatbot chỉ kết nối read-only tới `product-service` và kho Chính sách Markdown.

## Scope

In scope:

- Tài liệu nền: ADR 0005, đặc tả `assistant.md`, 6 file Chính sách gốc + FAQ + cấu hình Tầng 1/từ đồng nghĩa + bộ Eval & Negative Security Tests.
- Dịch vụ mới `assistant-service` (Java 21, Spring Boot, Virtual Threads, Flyway schema `assistant`, multi-stage `Dockerfile`), khai báo trong `compose.yaml` (không thêm Redis).
- Định tuyến `/api/v1/assistant/**` trên `gateway-service` (bắt buộc JWT, `401` nếu chưa đăng nhập).
- Tầng 0–2 + BM25 in-memory có pre-filter `audience` + Tầng 3 (`gemini-3.5-flash-lite`) + Hậu kiểm + Prometheus metrics.
- Tích hợp giao diện chat và trang `/chinh-sach/...` trên Frontend (khi SPA được triển khai).

Out of scope (MVP):

- Không truy vấn DB trực tiếp của service khác; không mở API cho Guest chưa đăng nhập hoặc quyền `operations:read:any` cho `ADMIN`.
- Không tạo/sửa/hủy đơn hàng, giỏ hàng, thanh toán hay rút tiền qua chatbot.
- Không đọc dữ liệu đơn hàng/giỏ hàng cá nhân cho đến khi `order-service`/`cart-service` hoàn thiện API nghiệp vụ ở pha mở rộng sau.

## Approach

1. **Giai đoạn 0 & 1 (Tài liệu nền & Tri thức):** Khóa ADR 0005, đặc tả `assistant.md`, execution plan, 6 file Chính sách gốc (đã chốt `P-01 = 15 phút`), bộ bài FAQ đối chiếu chéo, cấu hình Tầng 1/từ đồng nghĩa và bộ Eval offline (~80–100 case) trước khi viết logic prompt.
2. **Giai đoạn 2 (Hạ tầng & Tầng 0–2 + BM25):** Dựng `assistant-service` với schema `assistant` trên PostgreSQL, nối route `gateway-service`, cài `ProductCatalogClient` gọi `product-service` qua JWT propagation, cài session ownership + rate-limit + kill-switch, Tầng 0–2 và BM25 pre-filter theo `audience`.
3. **Giai đoạn 3 (Tầng 3 Gemini + Hậu kiểm):** Viết `GeminiAssistantClient` (`gemini-3.5-flash-lite`, `thinking` tắt/thấp, tool call song song, structured `answer`), lọc tool theo role, bulkhead `503`, pre-fetch từ Tầng 1–2, hậu kiểm ID/giá/chính sách/PII và metrics Prometheus.
4. **Giai đoạn 4 (Kiểm chứng & Frontend):** Chạy unit/integration tests (nhấn mạnh negative security tests), chạy Eval offline qua `gemini-3.5-flash-lite` thật để đo latency/timeout/groundedness, tích hợp Frontend rồi chuyển plan sang `docs/plans/completed/`.

## Risks And Recovery

- **Rủi ro model nhẹ bỏ sót rule hoặc sai phủ định chính sách:** Giảm thiểu bằng structured tool schema bắt buộc cho `answer`, pre-fetch đoạn chính sách, hậu kiểm điều kiện/số liệu và chạy bộ Eval trên `gemini-3.5-flash-lite` trước khi phát hành.
- **Rủi ro vượt timeout hoặc chi phí API Gemini:** Giảm thiểu bằng chặn/trả sớm ở Tầng 0–2 (mục tiêu > 60%), gọi tool song song trên Virtual Threads, quota ngày theo `userId`, bulkhead `503` và kill-switch `llm_enabled=false` (tắt Tầng 3 tức thì vẫn giữ Tầng 0–2 hoạt động).
- **Rủi ro rò rỉ dữ liệu chéo vai trò/người dùng:** Khóa chặt ở 3 lớp (Gateway `401` + role check `403`, không cấp internal `read:any` token, BM25 pre-filter `audience` và khóa `session.owner_user_id == sub`).
- **Rollback nhanh:** Tắt `llm_enabled=false` qua `assistant_runtime_config` (hoặc biến môi trường) để ngưng gọi Gemini trong ≤ 5s, hoặc bỏ `ServiceRoute.ASSISTANT` khỏi Gateway nếu cần vô hiệu hóa toàn bộ trợ lý.

## Progress

- [x] Giai đoạn 0: Chốt quyết định kiến trúc (Java 21, chỉ user đăng nhập `CUSTOMER`/`SELLER`, PostgreSQL schema `assistant` thay Redis, `P-01 = 15 phút`, Zero-Privilege), tạo `ADR 0005`, đặc tả `assistant.md` và lập plan.
- [x] Giai đoạn 1 (phần 1): Tạo 6 file Chính sách gốc (`docs/assistant/policies/`) đồng bộ đặc tả hiện hành.
- [x] Giai đoạn 1 (phần 2): Sinh bộ bài Trợ giúp/FAQ đối chiếu chéo (`docs/assistant/faq/`), bảng Tầng 1 + từ đồng nghĩa BM25 (`docs/assistant/config/`), và bộ Eval offline + Negative Security Tests (`docs/assistant/eval/eval-suite.json`).
- [x] Giai đoạn 2: Khởi tạo `assistant-service`, Flyway schema `assistant`, route `gateway-service`, `ProductCatalogClient`, session/quota/kill-switch, Tầng 0–2 và BM25 pre-filter.
- [x] Giai đoạn 3: Tích hợp `gemini-3.5-flash-lite`, lọc tool theo role, pre-fetch, bulkhead `503`, bộ Hậu kiểm và metrics Prometheus.
- [ ] Giai đoạn 4: Đã chạy unit/integration/negative-security tests cục bộ với stub HTTP; còn lại chạy Eval trực tiếp với khóa API Gemini thật, tích hợp Frontend (`/chinh-sach/...` + UI chat) và chuyển plan sang `docs/plans/completed/`.

## Decisions

- 2026-12-13: Chốt toàn bộ Giai đoạn 0 theo xác nhận của người dùng tại [ADR 0005](../../decisions/0005-assistant-chatbot.md).
- 2026-12-13: Đặt kho tài liệu Chính sách tại `docs/assistant/policies/` để làm nguồn chuẩn dùng chung cho chỉ mục BM25 của `assistant-service` và các trang `/chinh-sach/...` trên Frontend, không sửa các file đặc tả nguồn cũ trong `docs/requirements/`.

## Validation

- Focused proof: `mvn -B -f assistant-service/pom.xml test` pass **16/16** (`TierRoutingAndBm25Tests` 7/7 gồm kiểm tra 86 case trong `eval-suite.json` cho Tầng 0–2 và `audience` pre-filter; `PostCheckValidatorTests` 3/3; `GeminiAssistantClientTests` 1/1 qua `HttpServer` cục bộ).
- Integration or end-to-end proof:
  - `AssistantServiceIntegrationTests` pass **5/5** với Testcontainers `postgres:16-alpine`, Flyway `V1__assistant.sql` và `HttpServer` stub cho Identity/Product/Gemini (xác minh 401/403/404 IDOR, tách quyền `CUSTOMER` vs `SELLER`, chuyển tiếp Bearer token, PII masking, kill-switch, quota ngày, rate limit `429` và Micrometer metrics).
  - `gateway-service`: `mvn -B -f gateway-service/pom.xml test` pass **242/242** (gồm route `/api/v1/assistant/chat` và chặn `401` khi thiếu JWT).
  - `identity-service`: `mvn -B -f identity-service/pom.xml "-DargLine=-Duser.timezone=UTC" "-Dtest=InternalSecurityTests,AuthorizationContextTests" test` pass **8/8** (xác minh `service:assistant-service` trên `/internal/v1/identity/auth/authorization-context`).
  - `compose.yaml`: `docker compose --env-file .env.example config -q` pass (`exit=0` khi cung cấp `DB_PASSWORD`).
- Repository-required checks: Còn chưa chạy trực tiếp với Google Gemini API key thật và chưa tích hợp SPA Frontend.

## Result

Đã hoàn tất triển khai backend `assistant-service` (Java 21 / Spring Boot), route `gateway-service`, allowlist `identity-service`, cấu hình `compose.yaml` và bộ test unit/integration/security (Giai đoạn 0–3 hoàn tất; Giai đoạn 4 còn bước live Gemini smoke + Frontend SPA).
