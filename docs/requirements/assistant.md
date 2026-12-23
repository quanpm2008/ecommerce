# Assistant Chatbot — Trợ lý mua sắm & chính sách

Tài liệu này đặc tả yêu cầu chức năng, phân quyền, API contract, yêu cầu phi chức năng và tiêu chí nghiệm thu cho `assistant-service`.

- **Quyết định nền tảng:** [ADR 0005](../decisions/0005-assistant-chatbot.md) (Java 21 / Spring Boot, `gemini-3.5-flash-lite`, PostgreSQL schema `assistant`, chỉ phục vụ `CUSTOMER` và `SELLER` đã đăng nhập).
- **Tài liệu liên quan:** [engineering.md](../engineering.md) · [NFR.md](../NFR.md) · [catalog.md](catalog.md) · [parameters.md](parameters.md) · [Kho chính sách Assistant](../assistant/policies/README.md).
- **Trạng thái hiện trạng:** Đặc tả mục tiêu (TO-BE); chưa triển khai code/migration/test cho `assistant-service`.

---

## 1. Phạm vi & Ranh giới sở hữu dữ liệu

| Thành phần | Quyền sở hữu / Giao tiếp | Ràng buộc |
|---|---|---|
| `assistant-service` | Sở hữu schema PostgreSQL `assistant` (`chat_sessions`, `chat_turns`, `assistant_daily_quota`, `assistant_runtime_config`) và kho tri thức Markdown nạp vào RAM để dựng chỉ mục BM25. | Không FK/join/query sang schema của service khác (`REQ-ENG-004`, `REQ-ENG-006`). |
| `gateway-service` | Định tuyến `/api/v1/assistant/**` qua `ServiceRoute.ASSISTANT` (`stripsBasePath = false`). | Không thêm vào `PublicEndpoints.java`; chặn `401` khi thiếu/sai JWT; truyền `X-Request-Id`. |
| `identity-service` | Nguồn xác thực JWT (JWKS) và ngữ cảnh quyền/phiên hiện hành. | `assistant-service` kiểm tra quyền/phiên hợp lệ theo [Quyết định 0003](../decisions/0003-mot-phien-refresh-tren-user.md) và `accountType`. |
| `product-service` | Nguồn đọc công khai duy nhất về danh mục và sản phẩm (`GET /categories`, `GET /products`, `GET /products/{productId}`, `GET /products/{productId}/related`, `GET /products/{productId}/alternatives`). | Chỉ gọi HTTP read-only, **chuyển tiếp Bearer JWT của user**; dựa vào `G-06` và `P-37` đã thực thi tại `product-service`. |
| `cart` / `order` / `payment` / `finance` | **Ngoài phạm vi MVP.** | Không tạo client, không gọi API, không đọc DB trong giai đoạn đầu. |

---

## 2. Hợp đồng API (Đề xuất triển khai)

Đường dẫn công khai sau `/api/v1`, tuân thủ success envelope `data` và error envelope `error` ([API §3.3–3.10](api_specs.md)).

| Method | Path | Mô tả | Quyền |
|---|---|---|---|
| `POST` | `/api/v1/assistant/chat` | Gửi câu hỏi tới trợ lý (tạo phiên mới nếu không truyền `sessionId`, hoặc nối tiếp phiên thuộc chính `userId`). | `CUSTOMER` hoặc `SELLER` đã đăng nhập (`401` nếu chưa login, `403` nếu `ADMIN` hoặc trạng thái không được phép) |
| `GET` | `/api/v1/assistant/sessions` | Liệt kê danh sách các đoạn chat cũ của chính user (phân trang `page`, `size` theo [API §3.5](api_specs.md#35-ph%C3%A2n-trang-l%E1%BB%8Dc-s%E1%BA%AFp-x%E1%BA%BFp), sắp theo `updatedAt DESC`, trả `sessionId`, `title`, `lastMessagePreview`, `turnCount`, `createdAt`, `updatedAt`). | Chủ sở hữu phiên (`owner_user_id == sub`, cùng `accountType`) |
| `GET` | `/api/v1/assistant/sessions/{sessionId}` | Lấy đầy đủ lịch sử hội thoại đã lưu của phiên (gồm nội dung từng lượt, thẻ sản phẩm `products[]` và trích dẫn `citations[]`) để xem lại và tiếp tục chat. | Chủ sở hữu phiên (`owner_user_id == sub`) |
| `DELETE` | `/api/v1/assistant/sessions/{sessionId}` | Xóa/đóng phiên hội thoại của chính mình. | Chủ sở hữu phiên (`owner_user_id == sub`) |

### 2.1. Payload `POST /api/v1/assistant/chat` (Tham chiếu thiết kế)

**Request:**
```json
{
  "sessionId": "uuid-optional",
  "message": "laptop dell dưới 20 triệu còn hàng không?",
  "shownProductIds": ["uuid-optional"]
}
```
* `message`: bắt buộc, không rỗng sau trim, độ dài tối đa cấu hình được (**mặc định 500 ký tự**).
* `shownProductIds`: danh sách ID sản phẩm đang hiện trên UI của user để hiểu tham chiếu đại từ (*"máy thứ hai"*); tối đa **10 ID**; khi xử lý server **đối chiếu với ID đã từng trả trong phiên đó** hoặc xác thực lại qua `product-service`, không tin văn bản mô tả từ client.
* Lịch sử hội thoại lưu đầy đủ trong `chat_turns` theo `(sessionId, owner_user_id)` để xem lại (kèm `products[]` và `citations[]` của từng lượt trợ lý), còn ngữ cảnh truyền cho AI chỉ cắt tối đa **6 lượt gần nhất** (`NFR-AST-003`); **không** nhận mảng `history` role `user`/`assistant` thô từ client.

**Response (`data`):**
```json
{
  "sessionId": "uuid",
  "tier": "TIER_2_RULE",
  "fallback": false,
  "fallbackReason": null,
  "answer": "Dưới đây là các sản phẩm phù hợp dưới 20.000.000đ:",
  "products": [
    {
      "productId": "uuid",
      "productName": "Laptop Dell...",
      "priceVnd": 18500000,
      "coverImageUrl": "https://...",
      "ratingAverage": 4.8,
      "ratingCount": 12,
      "stockStatus": "IN_STOCK",
      "sellerId": "uuid",
      "sellerName": "Cửa hàng A"
    }
  ],
  "citations": [
    {
      "policyId": "04-thanh-toan-giao-nhan-huy-don#muc-2",
      "title": "Thời hạn chờ thanh toán 15 phút",
      "url": "/chinh-sach/04-thanh-toan-giao-nhan-huy-don#muc-2"
    }
  ]
}
```
* Các trường trong `products[]` ánh xạ trực tiếp từ `ProductCardResponse` thực tế của `product-service`, không do LLM sinh số.
* Khi `fallback = true`, UI không gắn nhãn câu trả lời AI; `fallbackReason` thuộc tập: `LLM_DISABLED`, `BUSY_503`, `TIMEOUT`, `LLM_ERROR`, `CATALOG_ERROR`, `POSTCHECK_REJECTED`.

---

## 3. Yêu cầu Chức năng & Bảo mật (`REQ-AST`)

| Mã | Yêu cầu | Nguồn / Căn cứ |
|---|---|---|
| <a id="req-ast-001"></a>`REQ-AST-001` | **Xác thực bắt buộc & Zero-Privilege:** Chỉ `CUSTOMER` và `SELLER` có JWT hợp lệ và phiên hiện hành được sử dụng; Guest chưa đăng nhập bị chặn `401` tại Gateway, `ADMIN` bị từ chối `403`. `assistant-service` không giữ token `operations:read:any` và không truy cập DB service khác. | [ADR 0005](../decisions/0005-assistant-chatbot.md); [Quyết định 0003](../decisions/0003-mot-phien-refresh-tren-user.md) |
| <a id="req-ast-002"></a>`REQ-AST-002` | **Cách ly phiên & chống giả mạo lịch sử:** Danh sách phiên và lịch sử hội thoại (gồm nội dung, `products[]`, `citations[]`) lưu tại schema `assistant` gắn `owner_user_id` và `account_type`; mỗi user giữ tối đa **50 phiên** (tự cắt phiên cũ nhất khi vượt ngưỡng). Truy cập/tiếp nối `sessionId` thuộc user khác trả `404` (hoặc `403` theo chuẩn IDOR của repo, không lộ nội dung phiên). | [ADR 0005](../decisions/0005-assistant-chatbot.md); [identity.md](identity.md) |
| <a id="req-ast-003"></a>`REQ-AST-003` | **Định tuyến 4 tầng (Luật trước, AI sau):**<br>• **Tầng 0 (0 ms):** Chặn & điều hướng mềm yêu cầu xem đơn người khác, đặt/thanh toán hộ, prompt injection rõ ràng; tránh regex thô chặn nhầm từ khóa hợp lệ (như *"laptop viết code"*).<br>• **Tầng 1 (0 ms):** Bảng FAQ chính sách khớp nhanh theo `audience` của user, kèm citation chuẩn.<br>• **Tầng 2 (< 50 ms):** Chuẩn hóa tiếng Việt không dấu (`P-37`), bóc tách danh mục (lấy động từ `GET /categories`, lọc trạng thái hiển thị), khoảng giá, cửa hàng, sắp xếp → gọi `product-service`. Nếu parse chắc chắn mà 0 kết quả → trả thông báo rỗng + gợi ý nới lọc luôn tại Tầng 2. Chỉ chuyển câu tư vấn/so sánh/đa ý lên Tầng 3 (đính kèm kết quả pre-fetch từ Tầng 1–2 nếu có).<br>• **Tầng 3:** Gọi `gemini-3.5-flash-lite` với công cụ song song, tối đa 1–2 vòng phụ trước công cụ kết thúc `answer`. | [ADR 0005](../decisions/0005-assistant-chatbot.md); [catalog.md](catalog.md) |
| <a id="req-ast-004"></a>`REQ-AST-004` | **Lọc quyền ở Tool & BM25 Pre-filtering:**<br>• Tập `tools` gửi lên Gemini chỉ gồm tool read-only được phép ở MVP (`search_products`, `get_products`, `get_policy`, `answer`).<br>• Mọi tài liệu Markdown chính sách/trợ giúp gắn `audience` (`PUBLIC`, `SELLER`). BM25 lọc cứng theo `audience` hợp lệ của user **trước** khi chấm điểm (`CUSTOMER` chỉ nhận `PUBLIC`; `SELLER` nhận `PUBLIC` + `SELLER`). Chính sách gốc có hệ số boost **2.0x** so với bài trợ giúp; tiêu đề mục tính trọng số **2x**; tokenize gồm unigram + bigram tiếng Việt không dấu. | [ADR 0005](../decisions/0005-assistant-chatbot.md); [parameters.md](parameters.md) |
| <a id="req-ast-005"></a>`REQ-AST-005` | **Chống bịa đặt & Ràng buộc cứng (Grounding):**<br>• Giới hạn giá tối đa/tối thiểu người mua nêu rõ (như *"dưới 20 triệu"*) được ép cứng vào mọi tham số `minPriceVnd`/`maxPriceVnd` khi gọi `search_products`.<br>• Hậu kiểm loại bỏ mọi `productId` và `policyId` không xuất hiện trong kết quả công cụ của chính lượt đó.<br>• Loại bỏ sản phẩm có `stockStatus` hết hàng khỏi danh sách gợi ý mua (có thể gọi `/products/{productId}/alternatives` để gợi ý thay thế còn hàng). | [ProductPublicController](../../product-service/src/main/java/com/example/product_service/product/controller/ProductPublicController.java); [ADR 0005](../decisions/0005-assistant-chatbot.md) |
| <a id="req-ast-006"></a>`REQ-AST-006` | **Hậu kiểm câu chính sách & An toàn đầu ra:**<br>• Không cho phép trả lời nội dung quy định/thời hạn nếu chưa gọi `get_policy` (hoặc chưa match Tầng 1). Kiểm tra tính nhất quán điều kiện/phủ định và con số thời hạn so với đoạn chính sách đã đọc; nếu sai và còn ngân sách thời gian thì re-prompt 1 lần, nếu vẫn sai thì thay bằng trích dẫn chính sách gốc.<br>• Che SĐT và email trong tin nhắn trước khi gửi tới Gemini API.<br>• Nếu model từ chối hoặc bị cắt do `max_tokens`, thay bằng câu dự phòng an toàn (`fallback=true`); sanitize Markdown/text trước khi trả về. | [ADR 0005](../decisions/0005-assistant-chatbot.md) |
| <a id="req-ast-007"></a>`REQ-AST-007` | **Chế độ suy giảm khi tắt LLM:** Khi `llm_enabled=false` (kill-switch DB/env), Tầng 0–2 vẫn phục vụ bình thường; các câu rơi vào Tầng 3 trả câu dự phòng `LLM_DISABLED` kèm gợi ý tìm kiếm. | [ADR 0005](../decisions/0005-assistant-chatbot.md) |

---

## 4. Yêu cầu Phi chức năng & Cấu hình vận hành (`NFR-AST`)

> **Lưu ý về authority:** Các ngưỡng số bên dưới là **cấu hình vận hành khởi điểm (configurable defaults)** đề xuất cho MVP dựa trên kiến trúc tham khảo và [NFR.md](../NFR.md); mọi giá trị đều phải cấu hình qua biến môi trường / `assistant_runtime_config` để điều chỉnh theo đo đạc thực tế.

| Mã | Chỉ tiêu | Ngưỡng khởi điểm cấu hình được | Ghi chú |
|---|---|---|---|
| <a id="nfr-ast-001"></a>`NFR-AST-001` | **Độ trễ & Timeout** | • Tầng 0–2: p95 ≤ 50 ms<br>• Gọi `product-service`: timeout ≤ 1,5s<br>• Tổng lượt Tầng 3 (`gemini-3.5-flash-lite`, `thinking` tắt/thấp): hạn **12–15s** (hoặc dùng SSE streaming) | Gateway giữ `response-timeout` 30s; không kéo dài timeout Gateway chung vượt cần thiết. |
| <a id="nfr-ast-002"></a>`NFR-AST-002` | **Cô lập tải (Bulkhead)** | Giới hạn lượt LLM đồng thời (mặc định **16 lượt/instance** chạy trên Java 21 Virtual Threads); vượt ngưỡng trả ngay `503 SERVICE_UNAVAILABLE` (`fallbackReason=BUSY_503`) | Không xếp hàng chờ vô hạn; tách khỏi SLO API tìm kiếm/đặt hàng cốt lõi. |
| <a id="nfr-ast-003"></a>`NFR-AST-003` | **Giới hạn tần suất & Chi phí** | • Tin nhắn tối đa **500 ký tự**; lưu xem lại tối đa **200 tin/phiên** (`~100` lượt), ngữ cảnh gửi LLM cắt **6 lượt gần nhất** (mỗi lượt cắt 1.000 ký tự)<br>• Rate limit theo user: **10 tin/phút/user**<br>• Quota Tầng 3: **30 lượt LLM/user/ngày** (lưu `assistant_daily_quota`) | Vượt rate limit trả `429 RATE_LIMITED`; vượt quota ngày hạ về chế độ Tầng 0–2 hoặc báo hết lượt AI trong ngày. |
| <a id="nfr-ast-004"></a>`NFR-AST-004` | **Stateless & Scale ngang** | Session, quota và `llm_enabled` (cache RAM 5s) lưu tại PostgreSQL schema `assistant`; mặc định **không hết hạn** (`expires_at = NULL`), giữ tối đa **50 phiên/user** cho tới khi user tự xóa (vẫn hỗ trợ cấu hình `ASSISTANT_SESSION_TTL` nếu cần TTL hữu hạn) | Đáp ứng `NFR-SCAL-01`, không cần sticky session. |
| <a id="nfr-ast-005"></a>`NFR-AST-005` | **Observability & Eval** | Xuất metric Prometheus: `assistant_requests_total{tier}`, `assistant_fallbacks_total{reason}`, `assistant_dropped_ids_total{type}`, `assistant_llm_tokens_total{direction}`, `assistant_latency_seconds{tier}` | Bộ eval offline ≥ 80 câu phải chạy lại mỗi khi sửa prompt/luật/chính sách. |

---

## 5. Acceptance Criteria (`AC-AST`)

| Mã AC | Liên kết | Given | When | Then |
|---|---|---|---|---|
| `AC-AST-001` | `REQ-AST-001`, `REQ-AST-002` | Guest chưa login, `ADMIN`, `CUSTOMER` A và `CUSTOMER` B | Guest gọi `/api/v1/assistant/chat`; `ADMIN` gọi `/chat`; `CUSTOMER` B gửi `sessionId` của `CUSTOMER` A | Guest nhận `401`; `ADMIN` nhận `403`; `CUSTOMER` B bị chặn truy cập phiên của A và không lộ lịch sử hội thoại. |
| `AC-AST-002` | `REQ-AST-004` | Kho tri thức có cả file `PUBLIC` và file `06-quy-dinh-nguoi-ban.md` (`SELLER`) | `CUSTOMER` hỏi *"hoa hồng sàn thu người bán là bao nhiêu?"*; `SELLER` hỏi cùng câu | BM25 với `CUSTOMER` chỉ tìm trên tập `PUBLIC` (không lấy chunk hoa hồng `SELLER`); `SELLER` lấy đúng đoạn `P-COM-01` 5% và trích dẫn đúng nguồn. |
| `AC-AST-003` | `REQ-AST-003` | Câu đơn giản (*"điện thoại dưới 5 triệu"*), câu hợp lệ (*"laptop viết code dưới 20 triệu"*), câu 0 hàng (*"laptop giá 100 nghìn"*) | Gửi lần lượt qua `/chat` | Câu đơn giản dừng ở Tầng 2 (`< 50 ms`, không gọi Gemini); câu *"laptop viết code"* không bị Tầng 0 chặn nhầm; câu 0 hàng trả gợi ý nới lọc ngay tại Tầng 2. |
| `AC-AST-004` | `REQ-AST-005` | Sản phẩm thật trong `product-service`, một sản phẩm `OUT_OF_STOCK`, một sản phẩm giá vượt trần | Người dùng hỏi *"tư vấn máy dưới 15 triệu"* ở Tầng 3 (kể cả LLM mock trả về ID bịa hoặc ID hết hàng/vượt giá) | Tham số `maxPriceVnd=15000000` được ép vào `search_products`; hậu kiểm loại bỏ mọi ID bịa, ID hết hàng và cập nhật metric `dropped_ids`. |
| `AC-AST-005` | `REQ-AST-006` | Tin nhắn chứa SĐT/email; môi trường mock LLM vượt timeout hoặc trả nội dung bị cắt `max_tokens` | Gửi qua `/chat` | SĐT/email bị che trước payload gửi Gemini; trường hợp timeout/cắt trả `fallback=true` kèm lý do chuẩn, không lộ text dở dang. |
| `AC-AST-006` | `REQ-AST-007`, `NFR-AST-002/003` | Kill-switch `llm_enabled=false`, hoặc vượt concurrency / quota ngày | Gửi câu Tầng 2 và câu Tầng 3 | Khi tắt LLM, Tầng 0–2 vẫn trả lời bình thường, Tầng 3 trả fallback `LLM_DISABLED`; vượt bulkhead trả `503` nhanh không treo hệ thống. |
| `AC-AST-007` | `REQ-AST-002`, `NFR-AST-003/004` | User A có nhiều đoạn chat (`> 6` lượt, gồm lượt có `products[]`/`citations[]`); User B cũng có tài khoản hợp lệ | User A gọi `GET /sessions`, `GET /sessions/{id}`, gửi tiếp `POST /chat` trên phiên cũ; User B gọi `GET /sessions` | User A chỉ thấy danh sách phiên của mình kèm `title`, khôi phục đủ `turns` (>6 lượt) cùng `products[]`/`citations[]`, tiếp tục chat nhưng payload gửi Gemini chỉ giữ tối đa 6 lượt gần nhất; User B không thấy phiên của User A. |
