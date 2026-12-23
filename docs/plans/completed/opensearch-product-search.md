# Execution Plan: Thay thế Hybrid Search bằng OpenSearch (`product-service` & `gateway-service`)

Date: 2026-12-13

## Status

Completed *(2026-12-13 — đã kiểm chứng qua Unit tests, Testcontainers OpenSearch + Kafka + PostgreSQL IT, Gateway `JwtTests`, live Docker Compose với Supabase `V10`, và ghi nhận ngoại lệ baseline tại [ADR 0004](../../decisions/0004-opensearch-product-search.md))*

> **Ghi chú Authority:** Kế hoạch triển khai được người dùng phê duyệt để thay thế Đợt 1 AI/Hybrid Search bằng OpenSearch. Ngoại lệ đối với baseline MVP ([REQ-CAT-004](../../requirements/catalog.md#req-cat-004), [REQ-ENG-010](../../engineering.md#req-eng-010), [Database §843](../../requirements/database.md#L843)) đã được ghi nhận chính thức tại [0004-opensearch-product-search.md](../../decisions/0004-opensearch-product-search.md).

## Outcome

- Loại bỏ hoàn toàn `POST /api/v1/products/ai-search`, package `com.example.product_service.ai.*` (22 file) cùng 7 file test `ai/`, cấu hình `product.ai.*` / `GEMINI_API_KEY`, và bảng `product_embeddings` ([V10__drop_product_embeddings.sql](../../../product-service/src/main/resources/db/migration/V10__drop_product_embeddings.sql)).
- `GET /api/v1/products` (`API §6.2`), `GET /api/v1/products/{productId}/related` (`API §6.2`) và `GET /api/v1/products/{productId}/alternatives` (`UC-B01.ALT-02`) phục vụ qua `ProductSearchGateway` ([OpenSearchProductSearchGateway.java](../../../product-service/src/main/java/com/example/product_service/search/service/OpenSearchProductSearchGateway.java)) với analyzer tiếng Việt không dấu `P-37` (`vi_fold` & `vi_fold_prefix`), lọc `G-06` (`status=SELLING`, `sellerSellable=true`), sort toàn cục (`createdAt`, `priceVnd`, `ratingAverage`), làm giàu `stockStatus` theo 1 batch call từ `order-service`, và **không gọi `identity-service` hay query DB `products`/`reviews` trên luồng đọc tìm kiếm**.
- Đồng bộ dữ liệu bền vững qua `product_search_outbox` ([V9__product_search_outbox.sql](../../../product-service/src/main/resources/db/migration/V9__product_search_outbox.sql)) + Kafka `ecommerce.product.events.v1` + `VersionType.External` theo `outbox_id`, đồng bộ `G-06` từ `ecommerce.identity.events.v1` (`IdentitySellerEventListener`), và zero-downtime keyset reindex + alias swap (`POST /internal/v1/products/search/reindex`), giữ toggle `product.search.engine=postgres|opensearch` ([PostgresProductSearchGateway.java](../../../product-service/src/main/java/com/example/product_service/search/service/PostgresProductSearchGateway.java)) để rollback tức thời.

## Context

- Nhánh làm việc: `fea/product-service` (xuất phát từ commit `13b6233`).
- Hợp đồng & quy tắc: [API §6.2](../../requirements/api_specs.md#L1237), [catalog.md](../../requirements/catalog.md), [parameters.md](../../requirements/parameters.md) (`P-11`, `P-37`), [NFR.md](../../NFR.md) (`NFR-PERF-02`, `NFR-TEST`), [engineering.md](../../engineering.md).
- Kafka publisher của `identity-service` phát `ecommerce.identity.events.v1` (`seller.approved`, `seller.rejected`, `seller.banned`, `seller.unbanned`, `user.disabled`, `user.enabled`, `user.roles_changed`).
- Migration đã có trước khi thực hiện: `V1`–`V8` (được giữ nguyên; chỉ bổ sung `V9__product_search_outbox.sql` và `V10__drop_product_embeddings.sql`).

## Scope

In scope:

- Thêm service `opensearch` vào [compose.yaml](../../../compose.yaml) (`opensearchproject/opensearch:2.19.1`, `DISABLE_SECURITY_PLUGIN=true` cho local dev), cập nhật [.env.example](../../../.env.example).
- Thêm `org.opensearch.client:opensearch-java:2.19.0`, `httpclient5`, `spring-kafka`, `opensearch-testcontainers:4.1.0`, `testcontainers-kafka` vào [product-service/pom.xml](../../../product-service/pom.xml).
- Xây dựng package `com.example.product_service.search`: config `OpenSearchClient` ([ProductOpenSearchConfig.java](../../../product-service/src/main/java/com/example/product_service/search/config/ProductOpenSearchConfig.java), [ProductOpenSearchProperties.java](../../../product-service/src/main/java/com/example/product_service/search/config/ProductOpenSearchProperties.java)), [ProductSearchIndexManager.java](../../../product-service/src/main/java/com/example/product_service/search/service/ProductSearchIndexManager.java) (`products_v1`, `products_read`/`products_write`, `vi_fold` + `vi_fold_prefix`), `ProductSearchGateway` + `OpenSearchProductSearchGateway` + `PostgresProductSearchGateway`.
- Gỡ `POST /api/v1/products/ai-search` khỏi [ProductPublicController.java](../../../product-service/src/main/java/com/example/product_service/product/controller/ProductPublicController.java), [PublicEndpoints.java](../../../gateway-service/src/main/java/com/example/gateway_service/security/PublicEndpoints.java), và [JwtTests.java](../../../gateway-service/src/test/java/com/example/gateway_service/security/JwtTests.java); chuyển `/related` & `/alternatives` sang `ProductService` + `ProductSearchGateway`; xóa 22 file trong `ai/` và 7 file test trong `ai/`.
- Flyway `V9__product_search_outbox.sql` + outbox writer ở tất cả luồng ghi (`ProductServiceImpl`, `ProductInventoryProvision`, `ReviewServiceImpl`, `CategoryServiceImpl`) + relay + Kafka consumer với `VersionType.External`.
- `IdentitySellerEventListener` cập nhật `sellerSellable` & `sellerName` qua OpenSearch `_update_by_query`.
- `ProductSearchReindexService` (keyset pagination + alias swap) + [ProductSearchInternalController.java](../../../product-service/src/main/java/com/example/product_service/search/controller/ProductSearchInternalController.java) (`POST /internal/v1/products/search/reindex`).
- Test đơn vị, Testcontainers IT (`OpensearchContainer` + `PostgreSQLContainer` + `KafkaContainer`), benchmark qua Gateway, dọn `product_embeddings` bằng `V10`, và ghi [ADR 0004](../../decisions/0004-opensearch-product-search.md).

Out of scope:

- Không tách `search-service` riêng khỏi `product-service`.
- Không sửa cơ chế checkout/cart kiểm tra live `G-06` và giữ tồn chính thức tại `order-service`.
- Không giữ `POST /api/v1/products/ai-search` hay Gemini API.

## Approach

1. Thiết lập plan và hạ tầng OpenSearch (`compose.yaml`, `.env.example`, `pom.xml`).
2. Xây dựng OpenSearch client, analyzer `vi_fold` (`P-37`) + `vi_fold_prefix`, và index/alias lifecycle.
3. Tạo `ProductSearchGateway` (`PostgresProductSearchGateway` fallback + `OpenSearchProductSearchGateway` phục vụ `/products`, `/related`, `/alternatives`) và tháo gỡ `ai/` + `/ai-search` ở Gateway & Product.
4. Cài đặt Outbox `V9` + Kafka sync + external versioning + `IdentitySellerEventListener` (`G-06`).
5. Cài đặt zero-downtime keyset reindex + alias swap (`POST /internal/v1/products/search/reindex`).
6. Chạy đầy đủ unit test, Testcontainers integration test (`OpensearchContainer` + `KafkaContainer`), benchmark Docker Compose trước/sau, sau đó dọn `product_embeddings` bằng `V10`, ghi ADR và chốt tài liệu.

## Progress

- [x] Bước 0: Khởi tạo plan `active/opensearch-product-search.md` & đánh dấu superseded `ai-shopping-phase1.md`
- [x] Bước 1: Hạ tầng OpenSearch (`compose.yaml`, `.env.example`, `pom.xml`)
- [x] Bước 2: OpenSearch client, analyzer `vi_fold` & index mapping (`products_v1`)
- [x] Bước 3: `ProductSearchGateway` + tháo gỡ `ai/` và `POST /api/v1/products/ai-search`
- [x] Bước 4: Outbox `V9` + Kafka product sync + `IdentitySellerEventListener` (`G-06`)
- [x] Bước 5: Zero-downtime keyset reindex + alias swap (`POST /internal/v1/products/search/reindex`)
- [x] Bước 6: Kiểm thử toàn diện (Gateway, unit, OpenSearch+Kafka IT) & benchmark
- [x] Bước 7: Migration `V10` dọn `product_embeddings`, ghi ADR & hoàn tất tài liệu

## Decisions

- **2026-12-13:** Xóa bỏ hoàn toàn `POST /api/v1/products/ai-search` và package `ai/` (22 file) cùng 7 file test `ai/`; giữ `GET /products`, `GET /products/{id}/related`, và `GET /products/{id}/alternatives` chạy qua `ProductSearchGateway` (OpenSearch mặc định ở Docker, Postgres làm fallback toggle).
- **2026-12-13:** Tắt content compression trên `ApacheHttpClient5Transport` (`httpClient.disableContentCompression()`) trong [ProductOpenSearchConfig.java](../../../product-service/src/main/java/com/example/product_service/search/config/ProductOpenSearchConfig.java) để tránh lỗi `ZipException: Not in GZIP format` với `httpclient5:5.6.5` + `opensearch-java:2.19.0`, và dùng [OpenSearchErrors.java](../../../product-service/src/main/java/com/example/product_service/search/service/OpenSearchErrors.java) xử lý thống nhất `ResponseException` (`409`/`404`).
- **2026-12-13:** Bắt buộc `.operator(Operator.And)` trên mệnh đề fuzzy match tiếng Việt để tránh khớp dương tính giả từng từ đơn (ví dụ `"do choi"` không tự khớp nhầm `"Điện thoại Phổ Thông Đỏ"`).
- **2026-12-13:** Dọn bảng `product_embeddings` bằng migration mới `V10__drop_product_embeddings.sql` thay vì chỉnh sửa `V7`/`V8` đã áp dụng.

## Validation

- **Focused & Integration proof (chạy lại sau `V10__drop_product_embeddings.sql`):**
  - `mvn -f product-service\pom.xml "-Dtest=OpenSearchProductSearchIT,ProductSearchReindexIT,ProductSearchOutboxKafkaIT,IdentitySellerEventSyncIT,ProductServiceImplTests,ProductValidatorTests,VietnameseTextNormalizerTests,MediaServiceTests,IdentityClientAdapterAndReviewTests" test`: **23/23 tests pass, 0 failures, 0 errors, 0 skipped** (`MediaServiceTests` 1/1, `ProductServiceImplTests` 7/7, `ProductValidatorTests` 3/3, `VietnameseTextNormalizerTests` 2/2, `IdentityClientAdapterAndReviewTests` 5/5, `IdentitySellerEventSyncIT` 1/1, `OpenSearchProductSearchIT` 2/2, `ProductSearchOutboxKafkaIT` 1/1, `ProductSearchReindexIT` 1/1) trên Testcontainers (`pgvector/pgvector:pg16` Flyway `V1`–`V10`, `opensearchproject/opensearch:2.19.1`, `apache/kafka:4.4.0`). *(Lưu ý: 3 suite `@SpringBootTest` cần cấu hình DB ngoài riêng — `ProductServiceApplicationTests`, `ProductSaleEvidenceTests`, `AdminAuditPostgresTests` — không chạy trong lệnh lọc này.)*
  - `mvn -f gateway-service\pom.xml "-Dtest=JwtTests" test`: **79/79 tests pass, 0 failures, 0 errors, 0 skipped**.
- **Live Docker Compose & Supabase `V10` verification:**
  - `docker compose config -q`: exit `0`.
  - Flyway trên `product-service`: `Migrating schema "public" to version "10 - drop product embeddings"` -> `now at version v10`; `GET http://localhost:8087/actuator/health` trả `{"groups":["liveness","readiness"],"status":"UP"}`.
  - OpenSearch `products_read/_count`: `1600` documents (`totalItems=1507` sản phẩm `SELLING` hợp lệ `G-06`).
  - Endpoint `POST /api/v1/products/ai-search`: trả `401` tại Gateway (`http://localhost:8081`) và `405` trực tiếp tại `product-service` (`http://localhost:8087`), xác nhận không còn route AI search.
  - `GET http://localhost:8081/api/v1/products?q=dien%20thoai&size=2`: `200 OK` (`totalItems: 24`); `GET .../related` & `GET .../alternatives`: `200 OK`.
- **Live Benchmark qua Gateway (`http://localhost:8081`, đo cùng bản dựng OpenSearch):**
  - Trước chuyển OpenSearch (Postgres + Supabase sau tối ưu vòng 1): `GET /products` `~1.0–1.2s` (`size=20`).
  - Sau chuyển OpenSearch (`products_read`):
    - `GET /products?size=20`: mean `323.1 ms`, p50 `287.7 ms` (`totalItems=1507`)
    - `GET /products?q=ao&size=20`: mean `318.0 ms`, p50 `271.7 ms` (`totalItems=70`)
    - `GET /products?q=dien thoai&size=20` / `Điện Thoại` / `ĐIỆN THOẠI`: mean `263.3 ms` / `263.6 ms` / `207.8 ms` (cùng `totalItems=24`)
    - `GET /products?q=khongtontaixyz123&size=20` (`0` kết quả): mean `65.8 ms`, p50 `64.2 ms`
    - `GET /products?q=ao&size=50`: mean `367.5 ms`, p50 `366.0 ms` (`totalItems=70`)
    - `GET /products?sort=ratingAverage,desc`: mean `220.6 ms`, p50 `184.1 ms`
    - `GET /products/{id}/related`: mean `307.8 ms`, p50 `267.0 ms`
    - `GET /products/{id}/alternatives`: mean `235.3 ms`, p50 `249.8 ms`
    - Tải đồng thời: `c=3 (n=6)` wall `0.76s` (`7.90 rps`, p50 `299.3 ms`); `c=5 (n=10)` wall `1.51s` (`6.64 rps`, p50 `602.7 ms`); `c=10 (n=10)` wall `1.67s` (`5.98 rps`, p50 `1105.2 ms`); `c=25 (n=25)` wall `2.21s` (`11.34 rps`, p50 `1862.3 ms`), **100% `200 OK`**, `0` lỗi gọi `identity-service` trên luồng search. (Ở `c=25`, 1 request ghi nhận `OrderInventoryClientAdapter` timeout đọc Feign > `2000 ms` sang `order-service` vì `order-service` xếp hàng trên Supabase `DB_POOL_SIZE=1`, nhưng fail-open vẫn trả `200 OK`.)

## Result

Đã hoàn tất thay thế Hybrid AI Search bằng OpenSearch cho `product-service`, gỡ bỏ hoàn toàn `POST /api/v1/products/ai-search` và bảng `product_embeddings`, giảm độ trễ tìm kiếm đơn lẻ xuống ~208–368 ms khi có kết quả và ~65,8 ms khi 0 kết quả, không gọi `identity-service` trên luồng tìm kiếm và sẵn sàng rollback qua `PRODUCT_SEARCH_ENGINE=postgres`. Độ trễ còn lại (~200–300 ms) khi có kết quả đến từ lời gọi đồng bộ batch tồn kho tới `order-service` (vẫn dùng Supabase `DB_POOL_SIZE=1`).
