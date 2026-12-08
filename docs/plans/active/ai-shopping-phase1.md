# Execution Plan: Triển khai AI Đợt 1 — Nâng cao Trải nghiệm Mua hàng (`product-service`)

Date: 2026-12-04

## Status

Active *(Đã chốt scope Search + Gợi ý và Gemini API Free Tier; còn 1 điểm xác nhận cuối về DB local Docker vs Supabase trước khi code M0)*

> **Ghi chú Authority:** Tài liệu này là kế hoạch & đặc tả kỹ thuật triển khai nội bộ cho Đợt 1 AI. Tài liệu **không sửa đổi** các nguồn baseline ([SAD v1.1](../../requirements/software-architecture.md), [FRD v5.5](../../requirements/FRD.md), [API v1.1](../../requirements/api_specs.md), [Database v5.1](../../requirements/database.md), [Tham số đã chốt](../../requirements/parameters.md)).

---

## Outcome

Hoàn thiện 2 năng lực AI cốt lõi giúp khách hàng tìm đúng sản phẩm nhanh hơn và có phương án thay thế khi hết hàng trên sàn đa người bán, **chạy tốt ngay từ dữ liệu catalog hiện có (không bị cold-start)** và **không phá vỡ bất kỳ bất biến nghiệp vụ nào của hệ thống**:

1. **Smart Search (`POST /api/v1/products/ai-search`)**: Hiểu truy vấn tiếng Việt theo nhu cầu/ngữ cảnh, tự bóc tách bộ lọc (ngành hàng `P-21e`, khoảng giá) bằng `gemini-3.5-flash-lite` và kết hợp tìm kiếm từ khóa (`P-37`) + ngữ nghĩa (`pgvector` với `gemini-embedding-001`).
2. **AI Related Products & Out-of-Stock Alternatives**:
   - Nâng cấp `GET /api/v1/products/{productId}/related` từ lọc cùng danh mục sang xếp hạng tương đồng ngữ nghĩa (`pgvector`) + ưu tiên còn hàng.
   - Bổ sung `GET /api/v1/products/{productId}/alternatives` gợi ý sản phẩm tương đương đang `IN_STOCK` khi sản phẩm hiện tại hết hàng (`UC-B01.ALT-02`).

*(Phần tóm tắt đánh giá `UC-C01` tách riêng sang đợt sau để tập trung hoàn thiện Search + Gợi ý trước.)*

---

## Context

- **Kiến trúc & ranh giới:** [SAD v1.1](../../requirements/software-architecture.md) §1.3, §2.1, §2.2, §2.4 (giữ đúng 7 service nghiệp vụ, đặt phần gợi ý/review trong `product-service`, dùng interface tại biên có khả năng thay thế).
- **Nghiệp vụ Catalog & Search:** [catalog.md](../../requirements/catalog.md) (`UC-B01`, `UC-C01`, `UC-D01`, `G-06`, `REQ-CAT-004`, `AC-CAT-001`, `P-37`) và [parameters.md](../../requirements/parameters.md) (`P-11`, `P-12`, `P-21e`, `P-37`).
- **Codebase hiện tại:**
  - Controller công khai: [ProductPublicController.java](../../../product-service/src/main/java/com/example/product_service/product/controller/ProductPublicController.java)
  - Nghiệp vụ sản phẩm & lọc `G-06`: [ProductServiceImpl.java](../../../product-service/src/main/java/com/example/product_service/product/service/ProductServiceImpl.java)
  - Entity sản phẩm & `normalized_name`: [Product.java](../../../product-service/src/main/java/com/example/product_service/product/entity/Product.java)
  - Nghiệp vụ đánh giá: [ReviewServiceImpl.java](../../../product-service/src/main/java/com/example/product_service/review/service/ReviewServiceImpl.java)
  - Migration gần nhất: [V4__product_normalized_name.sql](../../../product-service/src/main/resources/db/migration/V4__product_normalized_name.sql), [V5__seed_p21e_categories.sql](../../../product-service/src/main/resources/db/migration/V5__seed_p21e_categories.sql)
  - Hạ tầng dev: [compose.yaml](../../../compose.yaml), [product-service/pom.xml](../../../product-service/pom.xml) (Java 21, Spring Boot 4.1.2, PostgreSQL 16, Flyway).

---

## Scope

### In Scope (Đợt 1 — Search + Gợi ý sản phẩm)

- Hạ tầng vector trong DB `product-service` (`pgvector` + migration `V7__product_ai_phase1.sql` cho bảng `product_embeddings`).
- Lớp tích hợp **Gemini API (Free Tier)** theo interface biên (`AiProviderClient` dùng Spring `RestClient`, không phụ thuộc Spring AI để tránh xung đột với Spring Boot 4.1.2): `gemini-3.5-flash-lite` cho Query-to-Filter và `gemini-embedding-001` (`outputDimensionality = 768`) cho vector embedding.
- Pipeline tạo & đồng bộ `product_embeddings` bất đồng bộ (khi tạo/sửa sản phẩm + job backfill có giãn cách rate limit cho free tier).
- `POST /api/v1/products/ai-search`: Query-to-Filter + Hybrid Retrieval (RRF kết hợp `normalized_name` + `pgvector`) + fallback an toàn về `searchPublicProducts`.
- Nâng cấp `GET /api/v1/products/{productId}/related` dùng `pgvector` + fallback về cùng danh mục.
- Thêm `GET /api/v1/products/{productId}/alternatives` cho sản phẩm hết hàng.
- Mở whitelist public trong [PublicEndpoints.java](../../../gateway-service/src/main/java/com/example/gateway_service/security/PublicEndpoints.java) cho 2 endpoint mới (`POST /api/v1/products/ai-search` và `GET /api/v1/products/*/alternatives`).
- Unit test & integration test cho logic AI, lọc `G-06` và nhánh fallback.

### Out of Scope (Chuyển sang Đợt 1B / Đợt 2 / Đợt 3)

- Aspect-Based Review Summary (`GET /api/v1/products/{productId}/reviews/summary`) → tách riêng sang Đợt 1B (luồng và bảng hoàn toàn độc lập).
- Không tách `ai-service` / Python worker riêng trong Đợt 1.
- Visual Search (tìm bằng ảnh từ SeaweedFS/S3) → Đợt 2.
- Actionable Shopping Concierge (Agent tool-calling dựng giỏ hàng đa shop) → Đợt 2 (sẽ tái sử dụng trực tiếp `ai-search` của Đợt 1).
- Co-Purchase / Collaborative Filtering qua Kafka order events → Đợt 3 (khi có đủ dữ liệu đơn hàng).
- AI Pre-Moderation cho Admin (`UC-E04`) và Seller Listing Copilot (`UC-D01`) → kế hoạch riêng.

---

## Bất biến bắt buộc phải giữ (Invariants)

1. **Không phá `AC-CAT-001` & `P-37`:** `GET /api/v1/products` giữ nguyên hành vi tìm kiếm không dấu tiếng Việt, không phân biệt hoa thường, phân trang mặc định 20/trang, sắp xếp mới nhất.
2. **Bắt buộc tuân thủ `G-06`:** Mọi truy vấn vector/gợi ý chỉ được trả về sản phẩm có `status = 'SELLING'` và thuộc `allowedSellers` đã xác minh từ `identity-service`. Không lộ sản phẩm của Seller `PENDING`/`REJECTED`/`BANNED`/`DISABLED` hoặc sản phẩm `HIDDEN`/`REMOVED`.
3. **Không làm chậm luồng ghi của Seller:** Tạo/sửa sản phẩm (`UC-D01`) **không gọi AI đồng bộ trong transaction**. Chỉ ghi trạng thái chờ/đánh dấu để worker nền xử lý sau commit.
4. **Fallback bắt buộc (Graceful Degradation):** Khi `PRODUCT_AI_ENABLED=false`, Gemini free tier trả `429`/timeout hoặc trả lỗi → trả kết quả bằng cơ chế truyền thống (không trả `500`), đính kèm cờ `fallbackUsed = true` ở response `ai-search`.
5. **Không can thiệp tồn kho/tài chính & Không gửi PII:** AI chỉ đọc tồn kho hiển thị qua `OrderInventoryClientAdapter` (không tự trừ/giữ tồn) và chỉ gửi dữ liệu catalog công khai / `query` tìm kiếm (không gửi email, số điện thoại, userId lên Gemini API Free Tier).

---

## Thiết kế kỹ thuật chi tiết

### 1. Tổ chức package trong `product-service`

Tuân thủ cấu trúc Package by Layer của SAD §2.2, thêm module nội bộ `ai/`:

```text
product-service/src/main/java/com/example/product_service/ai/
  config/
    AiProperties.java                  # @ConfigurationProperties(prefix = "product.ai")
    AiRestClientConfig.java            # RestClient có connect/read timeout chặt
  client/
    AiProviderClient.java              # Interface biên (embedText, parseSearchIntent)
    GeminiAiProviderClient.java        # Adapter Gemini API (REST v1beta, header x-goog-api-key)
    NoOpAiProviderClient.java          # Dùng khi product.ai.enabled=false hoặc test
  entity/
    ProductEmbedding.java              # Map bảng product_embeddings
  repository/
    ProductEmbeddingRepository.java    # Native SQL cho pgvector (<=> cosine distance)
  dto/
    AiSearchRequest.java
    AiSearchResponse.java
    AppliedAiFiltersDto.java
    ParsedSearchIntent.java
  service/
    ProductEmbeddingService.java       # Tính hash, enqueue, đồng bộ batch embedding
    ProductAiSearchService.java        # Query-to-Filter + Hybrid RRF + fallback
    ProductRecommendationService.java  # Semantic related + Out-of-stock alternatives
  job/
    ProductAiSyncJob.java              # @Scheduled chạy định kỳ xử lý embedding PENDING
  controller/
    ProductAiPublicController.java     # POST /api/v1/products/ai-search, GET .../alternatives
```

---

### 2. Database Schema & Migration (`V7__product_ai_phase1.sql`)

> **Lưu ý hạ tầng `pgvector`:**
> - Nếu chạy **Supabase**: `pgvector` đã được cài sẵn, chỉ cần chạy `CREATE EXTENSION IF NOT EXISTS vector;`.
> - Nếu chạy **PostgreSQL local trong Docker** ([compose.yaml](../../../compose.yaml)): đổi image `postgres:16` sang `pgvector/pgvector:pg16`.

```sql
CREATE EXTENSION IF NOT EXISTS vector;

CREATE TABLE IF NOT EXISTS product_embeddings (
    product_id     UUID PRIMARY KEY REFERENCES products(product_id) ON DELETE CASCADE,
    content_hash   VARCHAR(64) NOT NULL,
    embedding      vector(768),
    model_name     VARCHAR(100) NOT NULL,
    status         VARCHAR(20) NOT NULL, -- PENDING, READY, FAILED
    retry_count    INT NOT NULL DEFAULT 0,
    last_error     TEXT,
    updated_at     TIMESTAMPTZ NOT NULL DEFAULT NOW()
);

CREATE INDEX IF NOT EXISTS ix_product_embeddings_status
    ON product_embeddings (status, updated_at);

CREATE INDEX IF NOT EXISTS ix_product_embeddings_hnsw
    ON product_embeddings
    USING hnsw (embedding vector_cosine_ops)
    WHERE status = 'READY' AND embedding IS NOT NULL;
```

**Chuẩn hóa nội dung đầu vào để tạo embedding (`content_hash` = SHA-256):**
```text
Tên sản phẩm: {productName}
Danh mục: {categoryName}
Mô tả: {description (cắt tối đa 2.000 ký tự đầu để tiết kiệm token)}
```
- Chỉ gọi lại Embedding API khi `content_hash` thay đổi (tránh tốn phí khi Seller chỉ đổi giá hoặc trạng thái).

---

### 3. Đặc tả API Contracts

#### A. `POST /api/v1/products/ai-search` (PUBLIC)

**Request:**
```json
{
  "query": "tai nghe chống ồn đi làm dưới 1 triệu",
  "categoryId": null,
  "sellerId": null,
  "minPriceVnd": null,
  "maxPriceVnd": null,
  "page": 1,
  "size": 20
}
```
*Quy tắc ưu tiên filter:* Bộ lọc người dùng truyền tường minh (`categoryId`, `minPriceVnd`, `maxPriceVnd`, `sellerId`) luôn **ưu tiên cao hơn** giá trị AI trích xuất từ `query`.

**Response (`ApiResponse<AiSearchResponse>`):**
```json
{
  "data": {
    "items": [ /* danh sách ProductCardResponse chuẩn */ ],
    "meta": { "page": 1, "size": 20, "totalItems": 12, "totalPages": 1 },
    "appliedFilters": {
      "semanticQuery": "tai nghe chống ồn đi làm",
      "categoryId": "uuid-nganh-hang-electronics",
      "minPriceVnd": null,
      "maxPriceVnd": 1000000
    },
    "fallbackUsed": false
  }
}
```

**Thuật toán Hybrid Retrieval (RRF — Reciprocal Rank Fusion):**
1. Xác định `allowedSellers` qua `identityClientAdapter.getSellableMap(...)` (giống `ProductServiceImpl.searchPublicProducts`).
2. Gọi song song hoặc tuần tự ngắn (tổng timeout ≤ 2.000ms):
   - **Nhánh 1 (Keyword `P-37`):** Top 50 theo `normalized_name LIKE ...` + filter giá/danh mục + `status = 'SELLING'` + `seller_id IN (:allowedSellers)`.
   - **Nhánh 2 (Vector `pgvector`):** Top 50 theo `embedding <=> :queryVector` với điều kiện lọc cứng `status = 'SELLING'` + `seller_id IN (:allowedSellers)` + filter giá/danh mục + ngưỡng cosine distance tối đa (ví dụ `<= 0.45`).
3. Trộn thứ hạng bằng RRF (`k = 60`):
   `score(p) = w_kw / (60 + rank_kw(p)) + w_vec / (60 + rank_vec(p))` (mặc định `w_kw = 0.4`, `w_vec = 0.6`).
4. Phân trang theo `page/size`, enrich tồn kho bằng `orderInventoryClientAdapter.getAvailabilityMap(...)` và trả `ProductCardResponse`.
5. Nếu AI lỗi hoặc timeout → gọi thẳng `productService.searchPublicProducts(...)` và trả `fallbackUsed = true`.

---

#### B. Nâng cấp `GET /api/v1/products/{productId}/related?limit=8` (PUBLIC)

- Giữ nguyên URL và DTO `ApiResponse<List<ProductCardResponse>>` ở [ProductPublicController.java](../../../product-service/src/main/java/com/example/product_service/product/controller/ProductPublicController.java#L55-L61).
- **Luồng mới:**
  1. Kiểm tra `product_embeddings` của `productId` có `status = 'READY'` không.
  2. Nếu có → truy vấn `pgvector` tìm Top `limit * 2` sản phẩm gần nhất (`product_id <> :productId`, `status = 'SELLING'`), lọc `allowedSellers` (`G-06`), lấy tồn kho `availabilityMap`, đẩy sản phẩm `IN_STOCK` lên trước rồi cắt đúng `limit`.
  3. Nếu chưa có embedding (sản phẩm mới tạo chưa kịp sync) hoặc `PRODUCT_AI_ENABLED=false` → fallback về logic cùng `categoryId` hiện tại.

---

#### C. `GET /api/v1/products/{productId}/alternatives?limit=6` (PUBLIC)

- Dùng khi sản phẩm đang xem có `stockStatus = "OUT_OF_STOCK"` (`UC-B01.ALT-02`).
- Truy vấn tương tự `/related` nhưng:
  - Lọc **bắt buộc `availableQuantity > 0` (`IN_STOCK`)**.
  - Ưu tiên sản phẩm có giá nằm trong khoảng `±30%` giá sản phẩm gốc (nếu không đủ `limit` thì nới rộng khoảng giá).
  - Cho phép đề xuất từ **Seller khác** đang `APPROVED + ACTIVE` (`G-06`).

---

---

### 4. Cấu hình môi trường (`application.properties` & `.env.example`)

```properties
product.ai.enabled=${PRODUCT_AI_ENABLED:false}
product.ai.provider=${PRODUCT_AI_PROVIDER:gemini}
product.ai.api-key=${GEMINI_API_KEY:}
product.ai.base-url=${PRODUCT_AI_BASE_URL:https://generativelanguage.googleapis.com}
product.ai.embedding-model=${PRODUCT_AI_EMBEDDING_MODEL:gemini-embedding-001}
product.ai.embedding-dimensions=${PRODUCT_AI_EMBEDDING_DIMENSIONS:768}
product.ai.chat-model=${PRODUCT_AI_CHAT_MODEL:gemini-3.5-flash-lite}
product.ai.connect-timeout-ms=${PRODUCT_AI_CONNECT_TIMEOUT_MS:1000}
product.ai.read-timeout-ms=${PRODUCT_AI_READ_TIMEOUT_MS:2000}
product.ai.sync-batch-size=${PRODUCT_AI_SYNC_BATCH_SIZE:10}
```

**Lưu ý tích hợp Gemini API Free Tier:**
- **Header xác thực:** Dùng `x-goog-api-key: ${GEMINI_API_KEY}` gọi REST `v1beta` (`models/gemini-3.5-flash-lite:generateContent` và `models/gemini-embedding-001:embedContent` với `outputDimensionality: 768`, `taskType: RETRIEVAL_DOCUMENT` khi index và `RETRIEVAL_QUERY` khi search).
- **Bảo vệ quota Free Tier:**
  - Nếu `query` ngắn và không chứa từ khóa lọc giá/ngành hàng rõ ràng (ví dụ 1–2 từ đơn giản), có thể bỏ qua bước gọi `gemini-3.5-flash-lite` và chỉ embed + RRF để tiết kiệm RPM/RPD.
  - Job đồng bộ `ProductAiSyncJob` chạy batch nhỏ (`sync-batch-size=10`), xử lý tuần tự/giãn cách và backoff khi nhận `429 Too Many Requests`.

---

## Approach (Thứ tự triển khai khuyến nghị)

1. **M0 — Hạ tầng & Cấu hình biên:**
   - Cập nhật image Postgres local (nếu dùng local Docker) hoặc xác nhận `pgvector` trên Supabase.
   - Viết migration `V7__product_ai_phase1.sql`.
   - Tạo `AiProperties`, `AiProviderClient`, `NoOpAiProviderClient` và adapter cho provider đã chốt.
2. **M1 — Pipeline Embedding bất đồng bộ:**
   - Tạo `ProductEmbedding`, `ProductEmbeddingRepository`, `ProductEmbeddingService`, `ProductAiSyncJob`.
   - Gắn hook sau commit tại `ProductServiceImpl.createProduct` & `updateProduct` (dùng `TransactionSynchronizationManager` / `ApplicationEventPublisher` `@TransactionalEventListener(phase = AFTER_COMMIT)`).
   - Viết job backfill cho sản phẩm đang có sẵn trong DB.
3. **M2 — AI Related Products & Out-of-Stock Alternatives:**
   - Nâng cấp `ProductServiceImpl.getRelatedProducts` gọi `ProductRecommendationService` (fallback về cùng danh mục).
   - Thêm endpoint `GET /api/v1/products/{productId}/alternatives`.
4. **M3 — Hybrid Smart Search:**
   - Triển khai `ProductAiSearchService` (Query-to-Filter + Hybrid RRF + fallback).
   - Thêm endpoint `POST /api/v1/products/ai-search` tại `product-service` (giới hạn `query <= 100` ký tự đồng bộ với FE) và mở whitelist trong `PublicEndpoints.java` tại `gateway-service`.
5. **M4 — Kiểm chứng & Tinh chỉnh:**
   - Chạy bộ test đơn vị + tích hợp, đo độ trễ p95 của `ai-search`, xác minh fallback, xử lý `429` và `G-06`.

---

## Risks And Recovery

| Rủi ro | Giảm thiểu | Phục hồi / Rollback |
|---|---|---|
| AI provider chậm hoặc chạm quota free tier (`429`) | Timeout cứng `connect=1s, read=2s`; catch mọi exception để fallback về `searchPublicProducts`; bỏ qua Query-to-Filter với query ngắn; batch job sync có backoff | Đặt `PRODUCT_AI_ENABLED=false` để ngắt hoàn toàn AI không cần deploy lại code |
| Lộ sản phẩm của Seller bị cấm / sản phẩm bị gỡ qua kết quả vector | Luôn lọc `status = 'SELLING'` và `seller_id IN (:allowedSellers)` ngay trong truy vấn SQL + không cache kết quả vượt qua kiểm tra `G-06` | Không cần xóa vector ngay lập tức vì SQL lọc trực tiếp từ bảng `products` và `allowedSellers` |
| Chi phí / quota LLM tăng đột biến do spam `ai-search` | Áp dụng rate limit ở `gateway-service` (theo [Quyết định 0002](../../decisions/0002-gioi-han-tan-suat-gateway.md)); bỏ qua bước Query-to-Filter với query quá ngắn (1–2 từ đơn giản) | Giới hạn độ dài `query` ≤ 100 ký tự; hạ tần suất hoặc tắt cờ `PRODUCT_AI_ENABLED` |
| `pgvector` chưa bật trên môi trường DB | Kiểm tra trước trong bước M0 | Rollback migration `V7` hoặc tách migration AI chạy có điều kiện |

---

## Progress

- [x] Chốt AI Provider: Gemini API Free Tier (`gemini-3.5-flash-lite` + `gemini-embedding-001` 768d)
- [x] Chốt phạm vi ưu tiên: hoàn thành Smart Search trước trên `pgvector` local (Testcontainers), giữ nguyên cấu hình `.env` dễ chuyển Supabase
- [x] M0: Migration `V7__product_ai_phase1.sql` + `AiProperties` + `AiProviderClient` (`GeminiAiProviderClient`, `NoOpAiProviderClient`)
- [x] M1: Pipeline `ProductEmbeddingService` bất đồng bộ + `ProductAiSyncJob` backfill
- [x] M2: Nâng cấp `/related` + thêm `/alternatives` trong `product-service` + mở whitelist `PublicEndpoints` ở `gateway-service`
- [x] M3: `POST /api/v1/products/ai-search` (`query <= 100` ký tự) + mở whitelist `PublicEndpoints` ở `gateway-service`
- [x] M4: Unit tests + Testcontainers `pgvector/pgvector:pg16` integration tests + Live Gemini API smoke test + `gateway-service` `JwtTests` / full test suite pass

---

## Decisions

### Quyết định đã thống nhất trong phạm vi kế hoạch
- **2026-12-04:** Tích hợp AI Đợt 1 trực tiếp trong `product-service` qua interface biên `AiProviderClient` + `pgvector` trên PostgreSQL 16 (giữ đúng 7 service theo SAD v1.1, tránh thêm service mới ở giai đoạn MVP).
- **2026-12-04:** Không sửa đổi hành vi chuẩn `P-37` trên `GET /api/v1/products`; tách Smart Search sang `POST /api/v1/products/ai-search` để bảo toàn `AC-CAT-001`.
- **2026-12-06:** Thu hẹp Đợt 1 còn **Search + Gợi ý sản phẩm**; dời Review Summary sang Đợt 1B vì 2 luồng tách biệt hoàn toàn.
- **2026-12-06:** Chọn **Gemini API (Free Tier)** với `gemini-3.5-flash-lite` cho Query-to-Filter và `gemini-embedding-001` (`outputDimensionality = 768`) cho vector embedding.

### Quyết định còn mở
1. Khi triển khai lên môi trường chạy thật (Supabase), đảm bảo bật `pgvector` (`V7` có sẵn `CREATE EXTENSION IF NOT EXISTS vector;`) và cấu hình Transaction Pooler (`:6543`) nếu chạy cả 7 service đồng thời.

---

## Validation

- **Focused proof (Unit tests — mock `AiProviderClient`, chạy ngày 2026-12-07):**
  - `GeminiAiProviderClientTests` (3/3 pass): chuẩn hóa L2 vector, parse JSON/code fence, lọc bỏ `categoryId` giả mạo, bỏ qua part `thought`.
  - `ProductEmbeddingServiceTests` (4/4 pass): kiểm tra `content_hash` chống gọi lặp embedding khi chỉ đổi giá, đánh dấu `PENDING` khi đổi nội dung, dừng sớm batch khi gặp `429`, bỏ qua sản phẩm `HIDDEN` và xóa vector với sản phẩm `REMOVED`.
  - `ProductAiSearchServiceTests` (4/4 pass): kiểm tra validation giá, heuristic `shouldParseIntent` (không bắt nhầm `"tủ lạnh"`, `"đèn bàn"`), ưu tiên filter tường minh, RRF ranking và fallback `fallbackUsed=true` khi `AiProviderClient` lỗi.
  - `ProductRecommendationServiceTests` (6/6 pass): kiểm tra `/related` ưu tiên `IN_STOCK` theo vector similarity và fallback cùng category khi chưa có vector; `/alternatives` lọc nghiêm ngặt `IN_STOCK`, ưu tiên ±30% giá, mở rộng khi thiếu, bù thêm từ cùng category khi vector trả ít hơn `limit`, và fallback cùng category khi AI tắt.
  - Toàn bộ 13 unit test nền của `product-service` (`MediaServiceTests`, `ProductServiceImplTests`, `ProductValidatorTests`, `VietnameseTextNormalizerTests`, `IdentityClientAdapterAndReviewTests`) pass.
- **Integration & Live AI proof (chạy ngày 2026-12-07 — tổng bộ `product-service` `34/34` pass, 0 skip):**
  - `ProductAiSearchPostgresTests` (3/3 pass trên Testcontainers `pgvector/pgvector:pg16` với migration `V1`–`V7`): xác minh `G-06` (lọc bỏ `HIDDEN` và Seller bị cấm cả cho kết quả lẫn sản phẩm gốc ở `/related` và `/alternatives` trả `404`), truy vấn cosine `<=>`, lọc giá/ngành hàng, fallback `429`, `/related` (`IN_STOCK` trước) và `/alternatives` (chỉ `IN_STOCK`, ưu tiên ±30% giá).
  - `ProductAiLiveGeminiPostgresTests` (1/1 pass với `GEMINI_API_KEY` thật + `pgvector/pgvector:pg16`): backfill 4 sản phẩm tiếng Việt qua `gemini-embedding-001` (768d), truy vấn `"đồ nghe nhạc cách âm cho dân văn phòng dưới 1 triệu"` qua `gemini-3.5-flash-lite` (`fallbackUsed=false`), và kiểm tra `/related` + `/alternatives` trả về đúng sản phẩm tai nghe tương đồng còn hàng.
  - `gateway-service` (`mvn test`, 241/241 pass sau khi mở whitelist `POST /api/v1/products/ai-search` và `GET /api/v1/products/*/alternatives` trong `PublicEndpoints.java`).
- **Live E2E proof trên `product-service` + `identity-service` + `order-service` + `discovery-service` (chạy ngày 2026-12-07 với `ecom-pgvector-local` pg16 + `GEMINI_API_KEY` thật):**
  - Xác minh toàn bộ luồng từ tạo sản phẩm Seller → đồng bộ tồn kho sang `order-service` → `ProductAiSyncJob` embedding `READY` cho `SELLING`, bỏ qua re-embed khi đổi giá giữ nguyên `content_hash`, truy vấn tiếng Việt tự nhiên + lọc giá AI, query ngắn bỏ qua LLM, override filter tường minh, lọc rỗng `query` + khoảng giá, `P-37` (`GET /api/v1/products`) không dấu, `/related` xếp `IN_STOCK` trước, `/alternatives` chỉ trả `IN_STOCK` ưu tiên ±30% giá, validation `400`/`404`, và ẩn sản phẩm tức thời theo `G-06` (`HIDDEN` và seller `PENDING`).
- **Giới hạn bằng chứng:** `ProductServiceApplicationTests`, `ProductSaleEvidenceTests` và `AdminAuditPostgresTests` (phụ thuộc cấu hình DB ngoài riêng trong `product-service`) không chạy trong lượt unit/Testcontainers suite; fallback khi `PRODUCT_AI_ENABLED=false` đã được kiểm chứng ở tầng service + HTTP `MockMvc` (`ProductAiSearchServiceTests`, `ProductRecommendationServiceTests`, `ProductAiSearchPostgresTests`), chưa chạy thêm một chu kỳ live riêng với `PRODUCT_AI_ENABLED=false`.

---

## Result

- Đã hoàn tất triển khai và kiểm chứng phần Backend cho Đợt 1 AI (Smart Search `query <= 100` ký tự + `/related` + `/alternatives` + Gateway `PublicEndpoints` whitelist). Tiến trình `product-service` và `gateway-service` đang chạy sẵn trên máy (nếu có) cần restart để nạp thay đổi mới.
