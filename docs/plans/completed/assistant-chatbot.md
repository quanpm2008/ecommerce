# Execution Plan: Triển khai Assistant Chatbot (`assistant-service`)

Date: 2026-12-13 (Completed: 2026-12-23)

## Status

Completed

## Outcome

Xây dựng hoàn chỉnh trợ lý mua sắm, tra cứu chính sách và hỏi đáp dữ liệu cá nhân chỉ đọc (`assistant-service`, Java 21 / Spring Boot) chạy sau `gateway-service`, sử dụng kiến trúc 4 tầng ("luật trước, AI sau") với `gemini-3.5-flash-lite` cho Tầng 3, kho chính sách BM25 phân quyền theo `audience`, lưu trữ state + lịch sử đa phiên trên PostgreSQL schema `assistant` (không thêm Redis), bảo đảm nguyên tắc Zero-Privilege cho `CUSTOMER` và `SELLER` đã đăng nhập, hoàn thiện giao diện chat trên `ecommerce-frontend`, và vượt qua toàn bộ bộ đánh giá offline + kiểm thử bảo mật phủ âm + kiểm thử E2E live.

## Context

- Quyết định kiến trúc đã phê duyệt: [ADR 0005](../../decisions/0005-assistant-chatbot.md) (bao gồm các cập nhật 2026-12-22 cho cá nhân hóa & tool `:own` chỉ đọc).
- Đặc tả yêu cầu & hợp đồng API: [assistant.md](../../requirements/assistant.md).
- Quy tắc nền tảng & hiện trạng hệ thống: [engineering.md](../../engineering.md), [NFR.md](../../NFR.md), [catalog.md](../../requirements/catalog.md), [parameters.md](../../requirements/parameters.md), [checkout-orders.md](../../requirements/checkout-orders.md), [payments.md](../../requirements/payments.md), [finance.md](../../requirements/finance.md), [identity.md](../../requirements/identity.md), [notifications.md](../../requirements/notifications.md).
- Tất cả 7 service nghiệp vụ + `assistant-service` + `gateway-service` + `discovery-service` và Frontend SPA (`ecommerce-frontend`) đã tích hợp hoạt động end-to-end.

## Scope

In scope:

- Tài liệu nền: ADR 0005, đặc tả `assistant.md`, 6 file Chính sách gốc + 3 file FAQ đối chiếu chéo + cấu hình Tầng 1 (`22` luật) + từ đồng nghĩa BM25 (`30` nhóm) + bộ Eval offline & Negative Security Tests (`99` case).
- Dịch vụ `assistant-service` (Java 21, Spring Boot, Virtual Threads, Flyway schema `assistant` `V1`–`V2`, multi-stage `Dockerfile`, `@Scheduled` dọn rác CSDL), khai báo trong `compose.yaml` (không thêm Redis).
- Định tuyến `/api/v1/assistant/**` trên `gateway-service` (bắt buộc JWT, `401` nếu chưa đăng nhập).
- Tầng 0 (guard + lời chào 0 ms + `suggestedPrompts[]`), Tầng 1 (22 luật FAQ theo `audience`, tự chuyển Tầng 3 với câu ghép nhiều chủ đề), Tầng 2 (tìm kiếm `P-37`, bán chạy thật `sort=soldCount,desc&minSoldCount=1`, lọc/xếp hạng theo đánh giá & số sao `ratingAverage,asc|desc` + `minRating`/`maxRating`), BM25 in-memory có pre-filter `audience` + chống nhiễu ngữ cảnh, Tầng 3 (`gemini-3.5-flash-lite` + gợi ý cá nhân hóa + 8 tool `:own` chỉ đọc lọc cứng theo vai trò `CUSTOMER`/`SELLER`), Hậu kiểm 6 lớp và Prometheus metrics.
- Tích hợp giao diện chat, lịch sử đa phiên, `currentProductId`, `recentlyViewedProductIds`, `suggestedPrompts[]`, và hiển thị `Đã bán X` trên `ecommerce-frontend`.

Out of scope:

- Không truy vấn DB trực tiếp của service khác; không mở API cho Guest chưa đăng nhập hoặc quyền `operations:read:any` cho `ADMIN`.
- Không tạo/sửa/hủy đơn hàng, giỏ hàng, thanh toán hay rút tiền qua chatbot (chỉ đọc).
- Không dựng thêm route `/chinh-sach/:slug` mới trên Frontend theo xác nhận của người dùng (`ecommerce-frontend` đã có sẵn `/chinh-sach/:docId`).

## Progress

- [x] Giai đoạn 0: Chốt quyết định kiến trúc (Java 21, chỉ user đăng nhập `CUSTOMER`/`SELLER`, PostgreSQL schema `assistant` thay Redis, `P-01 = 15 phút`, Zero-Privilege), tạo `ADR 0005`, đặc tả `assistant.md` và lập plan.
- [x] Giai đoạn 1: Tạo 6 file Chính sách gốc (`docs/assistant/policies/`), 3 file FAQ (`docs/assistant/faq/`), cấu hình Tầng 1 & từ đồng nghĩa (`docs/assistant/config/`), bộ Eval offline (`docs/assistant/eval/eval-suite.json`).
- [x] Giai đoạn 2: Khởi tạo `assistant-service`, Flyway schema `assistant` (`V1`–`V2`), route `gateway-service`, `ProductCatalogClient`, session/quota/kill-switch, lịch sử đa phiên, Tầng 0–2 và BM25 pre-filter.
- [x] Giai đoạn 3: Tích hợp `gemini-3.5-flash-lite`, lọc tool theo role, pre-fetch, bulkhead `503`, bộ Hậu kiểm 6 lớp và metrics Prometheus.
- [x] Giai đoạn 4 & Cải tiến Đợt 1: Hoàn tất UI chat + lịch sử đa phiên trên `ecommerce-frontend`, lời chào `TIER_1_GREETING` + `suggestedPrompts[]`, Anti Context Bleed (ngưỡng BM25 + content-bigram + lọc `shownProducts` có điều kiện), tool `/related` & `/alternatives`, gợi ý cá nhân hóa (`CustomerActivityClient` + `recentlyViewedProductIds`), bán chạy thật (`soldCount,desc&minSoldCount=1`) + hiển thị `Đã bán X`.
- [x] Cải tiến Đợt 2 & Tinh chỉnh tìm kiếm theo số sao: Mở rộng kho tri thức (`22` luật Tầng 1, `30` nhóm từ đồng nghĩa, `99` case eval đồng bộ 11/11 file tài nguyên), bổ sung `@Scheduled` dọn rác CSDL (`AssistantStateCleanupJob`), bổ sung 8 tool `:own` chỉ đọc lọc cứng 2 lớp theo vai trò (`OwnAccountDataClient` kết nối `cart`/`order`/`payment`/`finance` bằng User JWT, lọc sạch PII), và sửa triệt để lọc/xếp hạng theo đánh giá & số sao (`ratingAverage,asc`, `minRating`/`maxRating`, `X sao + bán chạy`).

## Decisions

- 2026-12-13: Chốt toàn bộ Giai đoạn 0 theo xác nhận của người dùng tại [ADR 0005](../../decisions/0005-assistant-chatbot.md).
- 2026-12-13: Đặt kho tài liệu Chính sách tại `docs/assistant/policies/` làm nguồn chuẩn đồng bộ sang `assistant-service/src/main/resources/assistant/`, không sửa các file đặc tả nguồn cũ trong `docs/requirements/`.
- 2026-12-15: Mở rộng lịch sử đa phiên (`expires_at = NULL`, tối đa 50 phiên/user, tối đa 200 tin/phiên kèm snapshot `products[]`/`citations[]` trong `V2__assistant_chat_history.sql`, ngữ cảnh gửi LLM cắt 6 lượt gần nhất).
- 2026-12-22: Mở rộng cá nhân hóa (`CustomerActivityClient`) và 8 tool hỏi đáp dữ liệu cá nhân `:own` chỉ đọc (`OwnAccountDataClient`) theo nguyên tắc Zero-Privilege (User JWT propagation, lọc vai trò 2 lớp, loại bỏ toàn bộ `shippingAddress`/`paymentUrl`/PII), bỏ hạng mục dựng mới `/chinh-sach/:slug`.

## Validation

- **Backend unit, integration, security & eval suite (`assistant-service`):**
  - `mvn -B -ntp -f assistant-service/pom.xml verify`: **36/36 PASS** (`0` failures, `0` errors, `0` skipped) với Testcontainers `postgres:16-alpine` + Flyway `V1`–`V2`:
    - `AssistantServiceIntegrationTests`: **17/17 PASS** (xác thực/phân quyền `401`/`403`/IDOR, lịch sử 50 phiên + `FOR UPDATE`, gợi ý cá nhân hóa, bán chạy thật `soldCount,desc&minSoldCount=1` kể cả nhánh rỗng `products: []`, đánh giá thấp nhất `ratingAverage,asc&minRating=0.1`, lọc đúng `3 sao` + bán chạy, job dọn rác CSDL `@Scheduled`, và end-to-end 8 tool `:own` phân tách `CUSTOMER`/`SELLER` với `0` rò rỉ PII).
    - `GeminiAssistantClientTests`: **4/4 PASS** (ép ràng buộc giá, retry 503, `/related` & `/alternatives`, và negative security test xác nhận `CUSTOMER` không thấy/không gọi được `get_seller_*`, `SELLER` không thấy/không gọi được `get_my_*`, bỏ sạch `shippingAddress` & `paymentUrl`).
    - `PostCheckValidatorTests`: **6/6 PASS** (loại ID bịa/hết hàng/vượt giá, kiểm tra mâu thuẫn chính sách, cho phép trả lời trạng thái từ `:own` tool mà vẫn chặn số liệu chính sách bịa).
    - `TierRoutingAndBm25Tests`: **9/9 PASS** (toàn bộ **99** case `eval-suite.json`, đồng bộ byte-for-byte **11/11** file tri thức, lọc sao/khoảng sao/giá/bán chạy, lời chào, BM25 pre-filter & stopword/bigram).
- **Gateway & Identity regression:**
  - `gateway-service`: `JwtTests,RoutingTests` pass **129/129** (full suite **242/242**).
  - `identity-service`: `InternalSecurityTests,AuthorizationContextTests` pass **8/8**.
- **Frontend (`ecommerce-frontend`):**
  - `npm run lint && npm run build` (`tsc -b && vite build`): **PASS** (`0` lỗi).
  - E2E trình duyệt lịch sử đa phiên tại `http://localhost:5173`: **10/10** kịch bản pass.
- **Live Docker Compose E2E qua `gateway-service` (`http://localhost:8081`):**
  - `http://localhost:8088/actuator/health`: `{"groups":["liveness","readiness"],"status":"UP"}`.
  - Chạy **18/18** câu hỏi live tự sinh (đánh giá thấp nhất, 1–5 sao, 3 sao/5 sao/2 sao bán chạy nhất, từ 4 sao trở lên dưới 500k, dưới 3 sao, 3–4 sao, giá đắt nhất/rẻ nhất, bán chạy dưới 200k, phí ship `0đ`, câu ghép COD hay voucher, giỏ hàng `:own`, đơn hàng `:own`): **18/18 PASS**, `0` fallback.

## Result

Hoàn tất toàn bộ phạm vi Backend (`assistant-service`, `gateway-service`, `identity-service`, `compose.yaml`), kho tri thức & eval (`docs/assistant/`), tài liệu kiến trúc (`ADR 0005`), và tích hợp Frontend (`ecommerce-frontend`) với đầy đủ bằng chứng kiểm thử tự động và E2E live; chuyển kế hoạch sang `docs/plans/completed/`.
