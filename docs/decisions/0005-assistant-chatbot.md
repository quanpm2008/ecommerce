# 0005 Triển khai Assistant Chatbot phân tầng với Java 21 và Gemini 3.5 Flash Lite

Date: 2026-12-13

## Status

Accepted (kiến trúc và chính sách Giai đoạn 0 đã được người dùng phê duyệt; triển khai theo [kế hoạch thực hiện](../plans/active/assistant-chatbot.md)).

## Context

- Hệ thống cần bổ sung trợ lý mua sắm/tra cứu chính sách (Assistant Chatbot) theo kiến trúc phân tầng "luật trước, AI sau": giải quyết phần lớn yêu cầu bằng luật deterministic (0–50 ms, chi phí 0) và chỉ chuyển các câu cần suy luận hoặc đa ý sang LLM.
- Theo [REQ-ENG-009](../engineering.md#req-eng-009), phạm vi hạ tầng hiện hữu gồm 7 service nghiệp vụ + `gateway-service` + `discovery-service`; theo [REQ-ENG-010](../engineering.md#req-eng-010), không thêm thành phần ngoài baseline (như Redis) khi chưa có quyết định chứng minh cần.
- Trước đó dự án đã loại bỏ Hybrid AI Search khỏi `product-service` và chuẩn hóa tìm kiếm sản phẩm công khai trên OpenSearch ([Quyết định 0004](0004-opensearch-product-search.md)). Việc nhúng trực tiếp logic LLM vào `product-service` sẽ làm lẫn ranh giới tìm kiếm catalog với điều phối AI có độ trễ vài giây, đồng thời `gateway-service` chạy WebFlux non-blocking ([REQ-ENG-002](../engineering.md#req-eng-002)) không được gánh blocking I/O.
- Các service nghiệp vụ giao dịch (`cart-service`, `order-service`, `payment-service`, `finance-service`) hiện có phần lớn đang ở mức scaffold hoặc mang dữ liệu tài chính/cá nhân nhạy cảm; chatbot phải bảo đảm nguyên tắc bảo mật nghiêm ngặt: **chỉ được truy cập đúng dữ liệu mà chính người dùng đang chat có quyền truy cập, không được truy cập mọi dữ liệu**.
- Tham số `P-01` (thời hạn chờ thanh toán) đang để trạng thái dùng tạm 15 phút tại [parameters.md](../requirements/parameters.md#những-giá-trị-chưa-chốt-hoặc-ngoài-phạm-vi); bộ chính sách công khai phục vụ chatbot cần một giá trị chốt nhất quán.

## Decision

1. **Tách `assistant-service` độc lập bằng Java 21 / Spring Boot:**
   - Phát sinh ngoại lệ có chủ đích đối với [REQ-ENG-009](../engineering.md#req-eng-009): bổ sung microservice `assistant-service` dùng **Java 21 / Spring Boot** đồng bộ stack ([REQ-ENG-001](../engineering.md#req-eng-001)), bật Virtual Threads ([NFR-PERF-08](../NFR.md)) cho các lời gọi HTTP đồng thời tới catalog/LLM và đóng gói multi-stage `.jar` ([NFR-PERF-07](../NFR.md)).
   - Đăng ký qua `discovery-service` và định tuyến qua `gateway-service` (`ServiceRoute.ASSISTANT` tại `/api/v1/assistant/**`, giữ mặc định timeout đọc 30s của Gateway).

2. **Chỉ phục vụ người dùng đã đăng nhập (`CUSTOMER` và `SELLER`):**
   - `/api/v1/assistant/**` **không** được đưa vào `PublicEndpoints.java` của `gateway-service`; mọi request thiếu hoặc sai JWT đều bị chặn `401` tại Gateway.
   - `assistant-service` tiếp tục xác minh JWT và ngữ cảnh phân quyền/phiên hiện hành theo mô hình Identity ([Quyết định 0003](0003-mot-phien-refresh-tren-user.md)): chỉ chấp nhận `accountType` là `CUSTOMER` hoặc `SELLER` (trả `403` với `ADMIN` hoặc trạng thái không hợp lệ ở MVP để không mở rộng rủi ro qua `operations:read:any`).

3. **Nguyên tắc Zero-Privilege & Phân quyền hai lớp (User-Scoped Delegation + BM25 Pre-filtering):**
   - `assistant-service` **không** giữ internal bypass token đọc toàn hệ thống và **không** truy cập trực tiếp PostgreSQL hay OpenSearch của service khác ([REQ-ENG-004](../engineering.md#req-eng-004)).
   - Mọi lời gọi đọc catalog tới `product-service` (`/categories`, `/products`, `/products/{id}`, `/products/{id}/related`, `/products/{id}/alternatives`) sử dụng HTTP read-only và **chuyển tiếp Bearer JWT của chính user đang chat** (mặc định được `product-service` lọc theo `G-06`).
   - **Cấp tool động theo vai trò:** Danh sách `tools` gửi lên LLM được lọc cứng tại runtime; MVP chỉ cấp tool read-only (`search_products`, `get_products`, `get_policy`, `answer`), không cấp tool đọc đơn/giỏ/ví và không cấp tool ghi.
   - **BM25 Pre-filtering theo `audience`:** Kho tri thức Markdown gắn nhãn `audience` (`PUBLIC`, `SELLER`). Chỉ mục BM25 in-memory lọc cứng các đoạn theo vai trò đã xác thực trước khi chấm điểm (`CUSTOMER` chỉ thấy `PUBLIC`; `SELLER` thấy `PUBLIC` + `SELLER`).

4. **Lưu trữ state trên PostgreSQL schema `assistant`, không thêm Redis:**
   - Giữ nguyên [REQ-ENG-010](../engineering.md#req-eng-010) và [NFR-SCAL-01](../NFR.md): không bổ sung container Redis vào [compose.yaml](../../compose.yaml).
   - `assistant-service` sở hữu schema `assistant` riêng trên PostgreSQL (Flyway migration, tuân thủ [REQ-ENG-006](../engineering.md#req-eng-006)) để lưu:
     - Phiên chat, 6 lượt hội thoại gần nhất và `shown_product_ids` (ràng buộc `owner_user_id == userId` và TTL ngắn).
     - Bộ đếm rate-limit theo `userId` và hạn mức Tầng 3 theo `(user_id, date)`.
     - Công tắc runtime `llm_enabled` (cache 5s trong RAM, đồng bộ đa instance qua DB).

5. **Kiến trúc 4 tầng & Model `gemini-3.5-flash-lite` cho Tầng 3:**
   - Tầng 0 (lọc phạm vi & điều hướng mềm) → Tầng 1 (FAQ chính sách cứng) → Tầng 2 (parser tìm hàng tiếng Việt theo `P-37`, trả kết quả rỗng có gợi ý ngay nếu parse rõ mà 0 sản phẩm) → Tầng 3 (`gemini-3.5-flash-lite`, tắt/giảm `thinking`, pre-fetch ngữ cảnh từ Tầng 1–2, thực thi song song tool call, tối đa 1–2 vòng LLM trước tool kết thúc bắt buộc `answer`).
   - Áp dụng hậu kiểm nghiêm ngặt: ép ràng buộc giá vào tool tìm kiếm, loại bỏ mọi `product_id`/`policy_id` không đến từ tool output của lượt đó, loại sản phẩm hết hàng khỏi gợi ý, soát tính nhất quán câu chính sách, che PII (SĐT/email), và bulkhead giới hạn lượt LLM đồng thời (`503` khi đầy).

6. **Chốt tham số `P-01 = 15 phút` cho bộ chính sách chatbot:**
   - Giá trị thời hạn chờ thanh toán `P-01` được chốt là **15 phút** trong toàn bộ tài liệu chính sách người dùng và cấu hình tri thức chatbot (các tài liệu đặc tả nguồn cũ giữ nguyên trạng cho đến khi có task riêng đồng bộ).

## Alternatives Considered

1. **Nhúng module assistant vào `product-service`:** Bị loại vì trộn lẫn độ trễ LLM (vài giây) với SLO tìm kiếm nhanh (`NFR-PERF-02`), vi phạm tách biệt quyền `product-service` và làm phức tạp vòng đời phát triển.
2. **Dùng Node.js/TypeScript cho `assistant-service`:** Bị loại để thống nhất công nghệ Java 21 / Spring Boot, Maven, logging MDC, JWT validation và Dockerfile chuẩn với phần còn lại của hệ thống ([REQ-ENG-001](../engineering.md#req-eng-001)).
3. **Bổ sung Redis vào `compose.yaml`:** Không chọn ở giai đoạn này nhằm giữ hạ tầng tinh gọn theo `REQ-ENG-010` và `NFR-SCAL-05`; PostgreSQL schema `assistant` đã đủ đáp ứng nhu cầu đồng bộ đa instance cho session ngắn hạn, quota và kill-switch.
4. **Mở chatbot cho cả khách chưa đăng nhập (Guest):** Không chọn vì tăng rủi ro lạm dụng chi phí LLM ẩn danh và làm giảm độ chặt của cơ chế quota/audit theo `userId`.

## Consequences

Positive:

- Giữ nguyên cấu trúc tối giản của `compose.yaml` (không thêm Redis hay Vector DB) mà vẫn bảo đảm `assistant-service` stateless ở RAM, scale ngang an toàn.
- Cô lập hoàn toàn rủi ro bảo mật: ngay cả khi LLM bị prompt injection, chatbot không có credential hay đường dẫn nào để đọc chéo dữ liệu người dùng khác hoặc thao tác ghi/thanh toán.
- Tái sử dụng trực tiếp OpenSearch search (`P-37`) và lọc bán được (`G-06`) đã được kiểm chứng của `product-service`.
- Loại bỏ nút thắt timeout 8s của kiến trúc tham khảo nhờ dùng `gemini-3.5-flash-lite` (tốc độ cao, chi phí thấp), pre-fetch ngữ cảnh và gọi tool song song trên Java 21 Virtual Threads.

Tradeoffs:

- Phát sinh một microservice mới (`assistant-service`) ngoài danh sách 7 service gốc của [REQ-ENG-009](../engineering.md#req-eng-009) và một schema `assistant` trên PostgreSQL.
- Khách vãng lai chưa đăng nhập sẽ không dùng được trợ lý mua sắm (nhận `401` nếu gọi API chưa có token).
- Dùng PostgreSQL cho rate-limit/session ngắn hạn có độ trễ ghi/đọc vài mili giây so với Redis in-memory (có thể chuyển sang Redis ở quyết định sau nếu tải trợ lý tăng đột biến).

## Follow-Up

- Triển khai theo lộ trình tại [kế hoạch assistant-chatbot](../plans/active/assistant-chatbot.md) và đặc tả chi tiết [assistant.md](../requirements/assistant.md).
- **Cập nhật 2026-12-22 (Mở rộng gợi ý cá nhân hóa read-only `:own`):** Sau khi `cart-service` và `order-service` hoàn thiện API nghiệp vụ, bổ sung `CustomerActivityClient` chỉ đọc qua **chuyển tiếp Bearer JWT của chính `CUSTOMER`** tới `GET /api/v1/cart`, `GET /api/v1/orders/me` và `GET /api/v1/orders/me/{orderId}` (fail-open khi downstream bận/lỗi, bỏ qua hoàn toàn cho `SELLER`). Client chỉ trích xuất `productId`, `productName`, `unitPriceVnd` (loại bỏ tuyệt đối `shippingAddress`/SĐT/PII trước khi đưa vào prompt LLM) để kết hợp với `currentProductId` và `recentlyViewedProductIds` gọi `GET /products/{id}/related` theo nguyên tắc Zero-Privilege. Không cấp tool ghi hoặc đọc dữ liệu của người dùng khác.
- **Cập nhật 2026-12-22 (Đợt 2 — Mở rộng tool hỏi đáp dữ liệu cá nhân `:own` chỉ đọc, lọc cứng theo vai trò):** Bổ sung `OwnAccountDataClient` và các tool read-only `:own` cho Tầng 3 (`GeminiAssistantClient`) sử dụng duy nhất **User Bearer JWT propagation** (không dùng internal bypass token, không có tool ghi/hủy/rút tiền):
  - **Chỉ cấp cho `CUSTOMER`** (ẩn khỏi danh sách tool của `SELLER` và chặn cứng `forbidden_role` trong `executeTool`): `get_my_cart` (`GET /api/v1/cart`), `get_my_orders` (`GET /api/v1/orders/me`), `get_my_order_detail` (`GET /api/v1/orders/me/{orderId}`), `get_my_payment` (`GET /api/v1/payments/by-checkout/{checkoutSessionId}`).
  - **Chỉ cấp cho `SELLER`** (ẩn khỏi danh sách tool của `CUSTOMER` và chặn cứng `forbidden_role` trong `executeTool`): `get_seller_orders` (`GET /api/v1/orders/seller/orders`), `get_seller_wallet` (`GET /api/v1/finance/seller/wallet`), `get_seller_wallet_transactions` (`GET /api/v1/finance/seller/wallet/transactions`), `get_seller_withdrawals` (`GET /api/v1/finance/seller/withdrawals`).
  - **Bảo vệ PII:** Mọi response từ downstream đều được lọc whitelist trường an toàn trước khi đưa vào prompt LLM; loại bỏ hoàn toàn `shippingAddress` (`recipientName`, `recipientPhone`, `addressDetail`), thông tin người mua, `paymentUrl` và mọi SĐT/email. `ADMIN` vẫn bị chặn `403` tại `AssistantAccessInterceptor`.
- **Cập nhật 2026-12-23 (Đợt 3 — Mở rộng 8 tool hành vi chỉ đọc cho Khách hàng & Người bán):** Giữ nguyên cơ chế Zero-Privilege (chỉ chuyển tiếp User Bearer JWT, 2 lớp cách ly vai trò, lọc trắng PII và tính toán tổng tiền bằng Java thay vì để LLM cộng):
  - **Chỉ cấp cho `CUSTOMER`:** `get_my_spending_summary` (tổng hợp chi tiêu thực trả theo khoảng ngày GMT+7 từ `GET /api/v1/orders/me`), `get_my_pending_checkout` (`GET /api/v1/orders/checkout-sessions/current`, lọc bỏ `shippingAddress` & `paymentUrl`).
  - **Chỉ cấp cho `SELLER`:** `get_seller_revenue_summary` (đọc DB-aggregated `summary` từ `GET /api/v1/finance/seller/settlements`), `get_seller_catalog` (xếp hạng bán chạy/đánh giá riêng shop qua `GET /products?sellerId=<own>` hoặc lọc `SELLING`/`HIDDEN`/`REMOVED`/`OUT_OF_STOCK` qua `GET /api/v1/seller/products`), `get_seller_inventory_alerts` (`GET /api/v1/orders/seller/inventory`, cảnh báo hết/sắp hết hàng `<= 5`), `get_seller_order_detail` (`GET /api/v1/orders/seller/orders/{id}`, cắt sạch PII người mua), đồng thời bổ sung `sort=sellerActionDueAt,asc` cho `get_seller_orders`.
  - **Dùng chung (`CUSTOMER` & `SELLER`):** `get_product_reviews` (`GET /products/{id}/reviews`, đánh giá công khai đã che tên) và `get_my_notifications` (`GET /api/v1/notifications/me` + `/unread-count`, cấu hình `ASSISTANT_NOTIFICATION_URL`).
- **Cập nhật 2026-12-23 (Đợt 4 — Phủ 100% API `GET` người dùng trên 7 microservice, tổng 33 công cụ):**
  - **Công khai/dùng chung:** `list_categories`, `search_shops` (`GET /api/v1/identity/sellers`), `get_shop_detail` (`GET /api/v1/identity/sellers/{id}`), bổ sung lọc `sellerId` cho `search_products` (kèm định tuyến tìm theo tên shop sang Tầng 3), và `get_my_account_status` (`GET /api/v1/identity/users/me`, cắt sạch `email`/`phoneNumber`/họ tên khách).
  - **Chỉ cấp cho `CUSTOMER`:** `get_my_refunds` (`GET /api/v1/payments/refunds`), `get_my_checkout_detail` (`GET /api/v1/orders/checkout-sessions/{id}`, cắt `shippingAddress`/`paymentUrl`), `get_my_address_summary` (`GET /api/v1/identity/customers/me/addresses`, chỉ trả số lượng và tỉnh/phường, cắt sạch tên/SĐT/số nhà), bổ sung `allowedActions` & `reviewSummary` vào `get_my_order_detail`.
  - **Chỉ cấp cho `SELLER`:** `get_seller_settlements` (`GET /api/v1/finance/seller/settlements`), `get_seller_inventory_movements` (`GET /api/v1/orders/seller/inventory/{id}/movements`), `get_seller_product_detail` (`GET /api/v1/seller/products/{id}`), `get_seller_withdrawal_detail` (`GET /api/v1/finance/seller/withdrawals/{id}`, sửa trường thời gian `withdrawnAt`).
  - Mở rộng `docs/assistant/eval/eval-suite.json` lên 121 kịch bản; xác nhận `38/38` test (`mvn verify` với Testcontainers PostgreSQL) PASS và đồng bộ tài liệu [kien-truc-tro-ly-ecommerce.html](../assistant/kien-truc-tro-ly-ecommerce.html).
