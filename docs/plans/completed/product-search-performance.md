# Execution Plan: Tối ưu hiệu năng tìm kiếm (`product-service` & `identity-service`)

Date: 2026-12-13

## Status

Completed

## Outcome

Giảm độ trễ tìm kiếm sản phẩm (`GET /api/v1/products`, `POST /api/v1/products/ai-search`, `/related`, `/alternatives`) và tìm kiếm cửa hàng (`GET /api/v1/identity/sellers`), đồng thời xử lý tình trạng lỗi `503` khi có nhiều request tìm kiếm đồng thời trên nhánh `fea/product-service`:

- Loại bỏ N+1 SQL ở `reviews` (60 query → 1 query/trang 20 SP) và N+1 HTTP/SQL ở `identity-service` (20 call tuần tự → 1 call batch chạy song song với Order availability).
- Tách giao dịch DB khỏi các lời gọi HTTP để không khóa `HikariPool` suốt thời gian chờ mạng.
- Không làm thay đổi hành vi nghiệp vụ `P-37`, `AC-CAT-001`, `G-06`, hay contract của `GET /internal/v1/identity/sellers/status`.

## Context

- **Mục tiêu hiệu năng & quy tắc:** [NFR.md](../../NFR.md) (`NFR-PERF-02`, `NFR-PERF-08`, `NFR-PERF-09`, `NFR-PERF-11`), [catalog.md](../../requirements/catalog.md) (`G-06`, `REQ-CAT-004`, `AC-CAT-001`), [engineering.md](../../engineering.md) (`REQ-ENG-010`), [SAD A.6.1](../../requirements/software-architecture.md#L938-L951).
- **Baseline đo trực tiếp trước tối ưu (2026-12-12/13 trên Supabase Tokyo, `DB_POOL_SIZE=1`, `PRODUCT_AI_ENABLED=false`, 1.507 SP `SELLING`):**
  - `GET /api/v1/products?size=20`: mean **12.788–13.598 ms** (`q=khongtontaixyz123` 0 kết quả: **712,1 ms**).
  - `GET /api/v1/products?q=ao&size=50`: **29.950 ms** (1/2 request dính `503` vì chạm `PT30S` của Gateway).
  - `POST /api/v1/products/ai-search` (fallback): 0 kết quả **1.162,5 ms** (gọi lặp `resolveAllowedSellers` 2 lần); 20 kết quả **12.829,3 ms**.
  - `GET /api/v1/products/{id}/alternatives` (6 items): **18.667 ms** (do enrich cả 30 ứng viên trước khi lọc `IN_STOCK`).
  - `GET /api/v1/identity/sellers?size=20`: **2.375 ms** (do lazy-load `Seller.user`).
  - Concurrency `q=ao&size=20`: `c=3` lỗi 1/3 (`503`), `c=5` lỗi 4/5 (`503` — 80% failure, `HikariPool-1` timeout 30s).

## Scope

In scope:

- **Phase 1 — Code optimization (N+1 & DB connection hold):**
  - `identity-service`: Thêm `GET /internal/v1/identity/sellers/public?ids=` (allowlist `service:product-service`, 1–100 ids) trả `{ sellerId, sellerName }` dùng `findWithUserByIdIn`; tối ưu `SellerRepository.findVisible` bằng `join fetch s.user` + `countQuery` tường minh; cập nhật OpenAPI qua `OpenApiDocsTests`.
  - `product-service`: Batch tổng hợp review (`AVG`, `COUNT` theo `productId IN (...)`), batch lấy `sellerName` (chunk theo 100 ids) chạy song song với `OrderInventoryClientAdapter.getAvailabilityMap`; áp dụng cho `PublicProductSupport` và `ProductServiceImpl.searchAdminProducts`; gỡ `@Transactional` bao trùm HTTP calls ở `searchPublicProducts`, `getRelatedProducts`, `aiSearch`, `getAlternativeProducts`; bỏ gọi đúp `resolveAllowedSellers` ở nhánh fallback `aiSearch`; lọc `IN_STOCK` trước khi dựng card ở `ProductRecommendationService.collectCategoryInStockAlternatives`.
- **Phase 2 — Threading & Pool/DB tuning:**
  - Bật Virtual Threads (`spring.threads.virtual.enabled=true`) và timeout/keep-alive hợp lý cho HTTP client nội bộ.
  - Giữ Supabase làm DB thực tế, đánh giá/tinh chỉnh cấu hình pool (và Transaction Pooler `:6543` nếu phù hợp).
- **Phase 3 — Search Index (`pg_trgm`):**
  - Migration Flyway cho `pg_trgm` GIN index trên `products.normalized_name` (và partial index `SELLING`), cùng `identity.search_key(full_name)` nếu Postgres mục tiêu hỗ trợ.
- **Phase 4 — Validation & Benchmark Before/After:**
  - Unit & integration tests (`identity-service`, `product-service`), restart stack, benchmark lại toàn bộ kịch bản baseline.

Out of scope:

- Không thêm Redis, Elasticsearch hay service tìm kiếm tách rời (`REQ-ENG-010`, `NFR-SCAL-05`).
- Không thay đổi contract `GET /internal/v1/identity/sellers/status`.
- Không thay đổi logic bật/tắt `PRODUCT_AI_ENABLED` hoặc bỏ kiểm tra `G-06`.

## Approach

1. **Bước 1 (`identity-service`):** Bổ sung `InternalQueries.sellerPublicSummaries(List<UUID>)` + `GET /internal/v1/identity/sellers/public`, sửa `SellerRepository.findVisible` (`join fetch s.user` + `countQuery`), chạy `InternalQueriesTests`, `PublicSellerEndpointsTests`, `OpenApiDocsTests`.
2. **Bước 2 (`product-service`):** Bổ sung batch query review, batch client `getSellerPublicMap` (chunk 100, gọi song song với inventory availability), gỡ `@Transactional` khỏi luồng HTTP, sửa `aiSearch` fallback và `collectCategoryInStockAlternatives` + `searchAdminProducts`.
3. **Bước 3 (Threading/Pool/Index):** Bật Virtual Threads, tinh chỉnh Feign/pool config cho Supabase và kiểm chứng migration `pg_trgm`.
4. **Bước 4 (Kiểm chứng):** Chạy full test suite liên quan + benchmark live qua Gateway (`8081`) và so sánh trực tiếp với baseline.

## Risks And Recovery

- **Lỗi `EMAXCONNSESSION` (pool_size: 15) trên Supabase Session Pooler:** Giữ `DB_POOL_SIZE` cẩn trọng trong phạm vi cho phép khi dùng Session Pooler `:5432`, hoặc cấu hình tách Flyway (`:5432`) với runtime (`:6543` + `prepareThreshold=0`). Rollback cấu hình env về giá trị trước nếu pooler báo lỗi prepared statement.
- **Lệch `OpenApiDocsTests` ở `identity-service`:** Chạy `OpenApiDocsTests` sau khi thêm endpoint mới và kiểm tra diff `openapi.json` / `api.html` trước khi chốt.
- **An toàn dữ liệu khi chạy migration index mới:** Dùng `CREATE EXTENSION IF NOT EXISTS pg_trgm` và `CREATE INDEX IF NOT EXISTS` không khóa/xóa cột cũ; có thể drop index nếu cần.

## Progress

- [x] Khảo sát kiến trúc, đo baseline thực tế trước tối ưu và chốt phương án trên nhánh `fea/product-service`
- [x] Phase 1A: `identity-service` batch public seller endpoint (`GET /internal/v1/identity/sellers/public?ids=`) + fix `findVisible` N+1 (`join fetch s.user`) + OpenAPI tests
- [x] Phase 1B: `product-service` batch review (`ReviewRepository.aggregateRatingsByProductIds`) + parallel batch seller/inventory (`RequestContextAsync`) + chunking 100 IDs + gỡ `@Transactional` bao HTTP + sửa `aiSearch` fallback & `/alternatives` & `searchAdminProducts`
- [x] Phase 2: Bật `spring.threads.virtual.enabled=true` (`product-service`, `identity-service`, `order-service`), tắt `open-in-view`/`show-sql` mặc định ở `product-service`, thêm biến tùy chọn `DB_RUNTIME_JDBC_URL` trong `compose.yaml` & `.env.example` (giữ `.env` dùng Supabase `:5432`, `DB_POOL_SIZE=1`)
- [x] Phase 3: Migration index `pg_trgm` (`V8__product_search_trgm_indexes.sql` ở `product-service`, `V14__search_trgm_index.sql` ở `identity-service`), áp dụng thành công lên Supabase
- [x] Phase 4: Chạy test tự động & benchmark lại toàn bộ kịch bản baseline

## Decisions

- **2026-12-13:** Chọn **Phương án B** — thêm `GET /internal/v1/identity/sellers/public?ids=` để giữ nguyên contract `GET /internal/v1/identity/sellers/status` (`api_specs.md §7.1`), và gọi song song với `OrderInventoryClientAdapter.getAvailabilityMap(...)`.
- **2026-12-13:** Giữ **Supabase** làm DB mục tiêu; ưu tiên hoàn thành Phase 1 trước rồi tinh chỉnh pool / Transaction Pooler `:6543` ở Phase 2.
- **2026-12-13:** Lưu kế hoạch tại `docs/plans/active/product-search-performance.md` để theo dõi xuyên suốt 2 service trên nhánh `fea/product-service`.
- **2026-12-13:** Đưa `DB_RUNTIME_JDBC_URL` làm tùy chọn trong `compose.yaml` (mặc định giữ nguyên `DB_JDBC_URL`) thay vì thay đổi `.env` sang `:6543` khi chưa đo thử nghiệm với toàn bộ 7 service; Phase 1 + Virtual Threads + `pg_trgm` đã triệt tiêu lỗi `503` ở mức `c=10` ngay trên `DB_POOL_SIZE=1`.

## Validation

- **Focused & integration proof (`identity-service`):**
  - `mvn "-DargLine=-Duser.timezone=UTC" "-Dtest=IdentityServiceApplicationTests,PublicSellerEndpointsTests,InternalQueriesTests,InternalSecurityTests,OpenApiDocsTests" test`: **27/27 pass**, 0 skip; tái sinh [openapi.json](../../../identity-service/openapi.json) và [api.html](../../../identity-service/api.html) cho `/internal/v1/identity/sellers/public`.
- **Focused & integration proof (`product-service`):**
  - `mvn clean "-Dtest=ProductServiceImplTests,ProductValidatorTests,VietnameseTextNormalizerTests,MediaServiceTests,IdentityClientAdapterAndReviewTests,GeminiAiProviderClientTests,ProductEmbeddingServiceTests,ProductAiSearchServiceTests,ProductRecommendationServiceTests,ProductAiSearchPostgresTests" test`: **38/38 pass**, 0 skip (trên `pgvector/pgvector:pg16` Testcontainers với Flyway `V1`–`V8`).
- **Live Benchmark Before vs After (Gateway `http://localhost:8081`, Supabase Tokyo `:5432`, `DB_POOL_SIZE=1`, `PRODUCT_AI_ENABLED=false`):**
  - `GET /api/v1/products` (`size=20`, browse/tìm `ao`/`Điện Thoại`/`dien thoai`/`ĐIỆN THOẠI`/filter/page50/sort rating): **12.501–13.598 ms → 978–1.198 ms** (**nhanh hơn ~11–13×**; `totalItems` giữ nguyên `1.507`, `226`, `23`, `68`).
  - `GET /api/v1/products?q=ao&size=50`: **29.950 ms (50% lỗi `503` vì timeout `30s`) → 1.360,7 ms (3/3 `200 OK`, nhanh hơn ~22×)**.
  - `POST /api/v1/products/ai-search` (fallback): 0 kết quả **1.162,5 ms → 736,4 ms**; 8 kết quả **5.917,7 ms → 1.040,7 ms**; 20 kết quả **12.829,3 ms → 1.163,7 ms**.
  - `GET /api/v1/products/{id}/related` (8 items): **6.396,9 ms → 1.759,3 ms**; `/alternatives` (6 items): **18.666,9 ms → 1.960,1 ms** (**nhanh hơn ~9,5×**).
  - `GET /api/v1/identity/sellers?size=20`: **2.374,7 ms → 417,8 ms** (**nhanh hơn ~5,7×**); `q=Bé Yêu`/`be yeu`: **345–357 ms → 237–257 ms**.
  - Concurrency `q=ao&size=20`: `c=3` từ **33% lỗi `503` (0,07 req/s) → 6/6 `200 OK` (1,38 req/s, max 2.558 ms)**; `c=5` từ **80% lỗi `503` (0,03 req/s) → 10/10 `200 OK` (1,52 req/s, max 3.707 ms)**; `c=10` đạt **10/10 `200 OK` (1,83 req/s, p50 4.170 ms, max 5.436 ms)**.

## Result

- Đã loại bỏ hoàn toàn nút thắt N+1 SQL/HTTP và tình trạng giữ kết nối DB trong khi chờ mạng trên các đường đọc/tìm kiếm sản phẩm và cửa hàng, giảm độ trễ trung bình trang 20 sản phẩm từ ~13 giây xuống ~1,0–1,2 giây và xóa bỏ lỗi `503` ở mức 3–10 request đồng thời ngay cả khi giữ `DB_POOL_SIZE=1` trên Supabase Tokyo.
- **Giới hạn hiện có:** Vì vẫn đang giữ Supabase Tokyo (RTT ~85–110 ms/query) và `DB_POOL_SIZE=1` trong `.env`, mỗi request search vẫn cần ~3–4 vòng mạng tuần tự (~1 giây tổng cộng) và tải rất cao (>10–20 đồng thời) sẽ xếp hàng ở HikariCP. Để đạt ngưỡng `NFR-PERF-02` (`p50 <= 35 ms`, `p95 <= 100 ms`), cần đặt DB gần service (hoặc local Docker) và bật Transaction Pooler (`DB_RUNTIME_JDBC_URL` `:6543` + tăng `DB_POOL_SIZE`). `PRODUCT_AI_ENABLED` vẫn đang `false` nên chưa đo trực tiếp độ trễ khi gọi Gemini API live.
