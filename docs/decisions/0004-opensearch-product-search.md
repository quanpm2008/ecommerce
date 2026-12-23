# 0004 Dùng OpenSearch cho tìm kiếm và gợi ý sản phẩm công khai

Date: 2026-12-13

## Status

Accepted — đã triển khai trên nhánh `fea/product-service` (thay thế Đợt 1 AI/Hybrid Search và tháo gỡ `POST /api/v1/products/ai-search`).

## Context

- Theo baseline MVP trong [REQ-CAT-004](../requirements/catalog.md#req-cat-004), [REQ-ENG-010](../engineering.md#req-eng-010) và [Database](../requirements/database.md#L843), việc tìm kiếm sản phẩm không dùng OpenSearch hay pipeline đồng bộ tìm kiếm mà truy vấn trực tiếp bảng `products` với chuẩn hóa tiếng Việt (`P-37`) kết hợp gọi kiểm tra `G-06` sang `identity-service`.
- Trước đó dự án từng thử nghiệm Đợt 1 AI/Hybrid Search (`POST /api/v1/products/ai-search`, package `ai/`, Gemini API + `pgvector` `product_embeddings`), nhưng trong vận hành thực tế endpoint riêng lẻ này dư thừa ngoài hợp đồng [API §6.2](../requirements/api_specs.md) và việc tìm kiếm trực tiếp trên PostgreSQL ở Supabase bị giới hạn RTT mạng + kết nối chéo sang `identity-service` (`resolveAllowedSellers`) cùng sort trên toàn bộ tập khớp.
- Người dùng phê duyệt thay thế hoàn toàn Hybrid AI Search bằng **OpenSearch** cho các endpoint tìm kiếm/gợi ý chuẩn hiện có (`GET /api/v1/products`, `GET /api/v1/products/{productId}/related`, `GET /api/v1/products/{productId}/alternatives`), đồng thời giữ công tắc fallback PostgreSQL để đảm bảo rollback an toàn.

## Decision

- **Loại bỏ hoàn toàn nhánh AI Search cũ:** Xóa `POST /api/v1/products/ai-search` khỏi [ProductPublicController.java](../../product-service/src/main/java/com/example/product_service/product/controller/ProductPublicController.java) và whitelist [PublicEndpoints.java](../../gateway-service/src/main/java/com/example/gateway_service/security/PublicEndpoints.java); xóa package `com.example.product_service.ai.*` và các cấu hình Gemini/`pgvector`; dọn bảng `product_embeddings` bằng migration [V10__drop_product_embeddings.sql](../../product-service/src/main/resources/db/migration/V10__drop_product_embeddings.sql) mà không sửa các migration `V1`–`V8` đã áp dụng.
- **Đặt `ProductSearchGateway` làm biên trừu tượng tìm kiếm:**
  - [OpenSearchProductSearchGateway.java](../../product-service/src/main/java/com/example/product_service/search/service/OpenSearchProductSearchGateway.java) (bật khi `product.search.engine=opensearch`, mặc định trong [compose.yaml](../../compose.yaml)) phục vụ `GET /api/v1/products`, `/related`, và `/alternatives` qua alias `products_read`.
  - [PostgresProductSearchGateway.java](../../product-service/src/main/java/com/example/product_service/search/service/PostgresProductSearchGateway.java) giữ vai trò triển khai mặc định khi `product.search.engine=postgres` và là fallback tự động khi OpenSearch lỗi (`product.search.fallback-to-postgres-on-error=true`).
- **Analyzer tiếng Việt & lọc `G-06` đã vật chất hóa:**
  - [ProductSearchIndexManager.java](../../product-service/src/main/java/com/example/product_service/search/service/ProductSearchIndexManager.java) cấu hình analyzer `vi_fold` (`icu_folding` / chuyển Đ/đ) và `vi_fold_prefix` đáp ứng `P-37`, lưu sẵn trạng thái `status=SELLING` và `sellerSellable`/`sellerName` trên document `ProductSearchDocument` để luồng đọc tìm kiếm **không gọi `identity-service` và không truy vấn DB `products`/`reviews`**.
  - `stockStatus` hiển thị tiếp tục lấy theo 1 batch call từ `order-service` qua `OrderInventoryClientAdapter`; checkout và giỏ hàng vẫn kiểm tra live `G-06` và giữ tồn chính thức tại `order-service`.
- **Đồng bộ bền vững Outbox + Kafka + Identity `G-06` + Reindex không downtime:**
  - Thêm bảng `product_search_outbox` ([V9__product_search_outbox.sql](../../product-service/src/main/resources/db/migration/V9__product_search_outbox.sql)); mọi luồng ghi (`ProductServiceImpl`, `ProductInventoryProvision`, `ReviewServiceImpl`, `CategoryServiceImpl`) ghi outbox cùng transaction DB.
  - [ProductSearchOutboxRelay.java](../../product-service/src/main/java/com/example/product_service/search/messaging/ProductSearchOutboxRelay.java) phát sự kiện lên topic `ecommerce.product.events.v1`, [ProductSearchEventListener.java](../../product-service/src/main/java/com/example/product_service/search/messaging/ProductSearchEventListener.java) cập nhật OpenSearch với `VersionType.External` theo `outboxId` để chống ghi đè ngược thứ tự.
  - [IdentitySellerEventListener.java](../../product-service/src/main/java/com/example/product_service/search/messaging/IdentitySellerEventListener.java) tiêu thụ topic `ecommerce.identity.events.v1` để cập nhật hàng loạt `sellerSellable` / `sellerName` bằng OpenSearch `_update_by_query` khi Seller/User thay đổi trạng thái `G-06`.
  - [ProductSearchReindexService.java](../../product-service/src/main/java/com/example/product_service/search/service/ProductSearchReindexService.java) và endpoint nội bộ `POST /internal/v1/products/search/reindex` hỗ trợ reindex keyset sang index mới rồi chuyển alias `products_read`/`products_write` không downtime.

## Alternatives Considered

1. **Giữ nguyên PostgreSQL `pg_trgm` (`V8`) + Redis cache cho `allowedSellers`:** Không chọn vì vẫn chịu RTT truy vấn DB trên mỗi lần tìm kiếm/sort toàn cục khi dùng DB từ xa và không có ranking BM25/fuzzy tiếng Việt chuyên dụng.
2. **Tách `search-service` độc lập (CQRS toàn phần):** Không chọn để tránh thêm microservice mới ngoài baseline 7 service; triển khai trực tiếp module `com.example.product_service.search` bên trong `product-service`.
3. **Giữ đồng thời `POST /api/v1/products/ai-search` cùng OpenSearch:** Bị loại vì không cần LLM/Gemini khi đã chuẩn hóa về OpenSearch và gây phân mảnh API tìm kiếm.

## Consequences

Positive:

- Giữ nguyên hợp đồng public `API §6.2` (`GET /api/v1/products`, `/related`, `/alternatives`) nhưng loại bỏ hoàn toàn phụ thuộc Gemini API, `pgvector`, và loại bỏ hoàn toàn lời gọi `identity-service` + query DB `products`/`reviews` trên đường đọc tìm kiếm.
- Giảm độ trễ trung bình đơn lẻ qua Gateway từ ~1,0–1,2s (Postgres Supabase trước đây) xuống ~207,8–367,5 ms khi có kết quả và ~65,8 ms khi 0 kết quả; chịu tải đồng thời `c=25` với `100%` `200 OK` (xem chi tiết tại [kế hoạch đã hoàn tất](../plans/completed/opensearch-product-search.md)).
- Luôn có đường lùi tức thì về PostgreSQL qua biến `PRODUCT_SEARCH_ENGINE=postgres` hoặc `PRODUCT_SEARCH_FALLBACK_TO_POSTGRES=true`.

Tradeoffs:

- Phát sinh ngoại lệ có chủ đích đối với [REQ-CAT-004](../requirements/catalog.md#req-cat-004), [REQ-ENG-010](../engineering.md#req-eng-010) và [Database §843](../requirements/database.md#L843) vì hạ tầng Docker Compose phải vận hành thêm node `opensearch` (`opensearchproject/opensearch:2.19.1`) và Kafka sync pipeline cho `product-service`.
- Kết quả tìm kiếm ở chế độ OpenSearch tuân theo token + prefix `vi_fold` (`operator=AND` trên mệnh đề chính/fuzzy), khác nhẹ về số lượng khớp so với `LIKE '%q%'` trên chuỗi con tùy ý khi fallback PostgreSQL (ví dụ `q=ao` khớp theo token/prefix thay vì chuỗi con nằm giữa từ).
- Trạng thái `G-06` trên kết quả tìm kiếm mang tính nhất quán sau (eventual consistency) qua Kafka thay vì đồng bộ tức thì như API checkout.

## Follow-Up

- Để đạt ngưỡng mục tiêu `NFR-PERF-02` (`p50 <= 35 ms`, `p95 <= 100 ms`), cần tách hoặc tối ưu kết nối DB cho `order-service` trên luồng `GET /internal/v1/inventory/availability` (hiện đang dùng `DB_POOL_SIZE=1` tới Supabase Tokyo, là nguyên nhân chính giữ phần lớn độ trễ ~200–300 ms còn lại và timeout đọc Feign >2000ms ở tải đồng thời `c=25`).
- Theo dõi [NFR.md](../NFR.md) nếu cần bật cơ chế security/TLS cho `opensearch` khi triển khai môi trường production ngoài Docker local.
