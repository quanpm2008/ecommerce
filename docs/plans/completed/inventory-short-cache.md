# Execution Plan: Triển khai Cache ngắn (Short-TTL) cho `availability` (`product-service`)

Date: 2026-12-13

## Status

Completed *(2026-12-13 — đã kiểm chứng qua Unit + Testcontainers IT (`27/27` pass), build Docker `product-service`, và benchmark thực tế qua Gateway `http://localhost:8081`)*

## Outcome

- Giảm độ trễ các endpoint hiển thị công khai (`GET /api/v1/products`, `GET /api/v1/products/{id}/related`, `GET /api/v1/products/{id}/alternatives`) từ `~208–368 ms` xuống tiệm cận ngưỡng OpenSearch (`~65–80 ms` khi hit cache) và cắt bão gọi sang `order-service` (`DB_POOL_SIZE=1` trên Supabase) dưới tải đồng thời (`c=10`, `c=25`).
- Giữ nguyên kiểm tra tồn kho trực tiếp (live) tại `GET /api/v1/products/{id}` (mặc định `include-detail=false`), luồng Admin/Seller, và toàn bộ luồng giỏ hàng / Preview / Checkout trong `order-service`.

## Context

- Kế hoạch tiền nhiệm: [opensearch-product-search.md](../completed/opensearch-product-search.md), [ADR 0004](../../decisions/0004-opensearch-product-search.md).
- Yêu cầu & giới hạn: [NFR.md](../../NFR.md) (`NFR-PERF-02`, `NFR-PERF-11`, `NFR-SCAL-05`), [engineering.md](../../engineering.md) (`REQ-ENG-010`, `G-11`), [catalog.md](../../requirements/catalog.md) (`AC-CAT-001`, `UC-B01.ALT-02`).
- Code liên quan: `OrderInventoryClientAdapter`, `OpenSearchProductSearchGateway`, `PublicProductSupport`, `ProductServiceImpl`.

## Scope

In scope:

- Xây dựng `InventoryAvailabilityCacheProperties` và `InventoryAvailabilityCache` bằng Pure Java 21 (`ConcurrentHashMap`, `TTL=5s`, `maxEntries=10000`, tách batch hit/miss theo `productId`, single-flight coalescing bằng `CompletableFuture`, không negative-cache khi lỗi, injectable `Clock`).
- Bổ sung `OrderInventoryClientAdapter.getCachedAvailabilityMap(List<UUID>)` và chuyển luồng card công khai (`OpenSearchProductSearchGateway`, `PublicProductSupport`, cộng `ProductServiceImpl.getProductDetail` theo flag `include-detail`) sang dùng path mới; giữ `getAvailabilityMap` đọc live.
- Khai báo env/properties ở `application.properties`, `compose.yaml`, `.env.example`.
- Unit test đầy đủ (`InventoryAvailabilityCacheTests`, `OrderInventoryClientAdapterTests`) + cập nhật stub ở test hiện có + rebuild Docker + benchmark Before/After qua Gateway (`8081`).

Out of scope:

- Không thêm Redis hay dependency mới ngoài JDK 21 / Spring Boot sẵn có.
- Không cache ở `order-service` (`BuyNowPreviewService`, Checkout, Reservation, Cart) hay `getDetailMap` của Seller.

## Approach

1. Tạo durable plan & liên kết `docs/plans/README.md`.
2. Cài đặt properties và `InventoryAvailabilityCache`.
3. Tích hợp vào `OrderInventoryClientAdapter`, `OpenSearchProductSearchGateway`, `PublicProductSupport`, `ProductServiceImpl`, `application.properties`, `compose.yaml`, `.env.example`.
4. Bổ sung & cập nhật Unit/IT test và chạy verify sạch.
5. Build Docker Compose, benchmark hit/miss & concurrency qua Gateway (`8081`), đánh dấu xong toàn bộ checklist và chuyển plan sang `docs/plans/completed/`.

## Risks And Recovery

- **Rủi ro sai số `stockStatus` vài giây trên card:** Chấp nhận được theo `UC-B01.ALT-02` vì giỏ hàng và checkout luôn kiểm tra live tại `order-service` (`G-11`); giữ `getProductDetail` đọc live mặc định.
- **Rollback tức thời:** Đặt `PRODUCT_INVENTORY_CACHE_ENABLED=false` và restart `product-service`.

## Progress

- [x] Đầu việc 1 — Tạo durable execution plan tại `docs/plans/active/inventory-short-cache.md` và cập nhật `docs/plans/README.md`
- [x] Đầu việc 2 — Triển khai lõi `InventoryAvailabilityCache` & cấu hình `InventoryAvailabilityCacheProperties`
- [x] Đầu việc 3 — Tích hợp `getCachedAvailabilityMap` vào `OrderInventoryClientAdapter`, callers công khai và config (`application.properties`, `compose.yaml`, `.env.example`)
- [x] Đầu việc 4 — Bổ sung & đồng bộ Unit/Integration test và chạy vượt qua toàn bộ bộ test `product-service`
- [x] Đầu việc 5 — Rebuild Docker `product-service`, benchmark Before/After (warm hit / cold miss / concurrency) và chuyển plan sang `completed/`

## Decisions

- **2026-12-13:** Chốt theo phương án được user duyệt: chỉ cache luồng batch hiển thị thẻ công khai (`include-detail=false`), `TTL=5000 ms`, `maxEntries=10000`, Pure Java 21 (không thêm Caffeine/Redis), single-flight coalescing + no negative caching khi lỗi.

## Validation

- **Focused & Integration proof (`product-service`):**
  - `mvn -f product-service\pom.xml "-Dtest=InventoryAvailabilityCacheTests,OrderInventoryClientAdapterTests,OpenSearchProductSearchIT,ProductSearchReindexIT,ProductSearchOutboxKafkaIT,IdentitySellerEventSyncIT,ProductServiceImplTests,ProductValidatorTests,VietnameseTextNormalizerTests,MediaServiceTests,IdentityClientAdapterAndReviewTests" test`: **27/27 tests pass, 0 failures, 0 errors, 0 skipped** (`InventoryAvailabilityCacheTests` 3/3, `OrderInventoryClientAdapterTests` 1/1, `MediaServiceTests` 1/1, `ProductServiceImplTests` 7/7, `ProductValidatorTests` 3/3, `VietnameseTextNormalizerTests` 2/2, `IdentityClientAdapterAndReviewTests` 5/5, `IdentitySellerEventSyncIT` 1/1, `OpenSearchProductSearchIT` 2/2, `ProductSearchOutboxKafkaIT` 1/1, `ProductSearchReindexIT` 1/1).
- **Live Docker Compose & Fail-open recovery check:**
  - Khi `ecommerce-order-service-1` đang khởi động chưa mở cổng `8085`, `GET /api/v1/products?size=1` trả `200 OK` với `OUT_OF_STOCK` fail-open và **không ghi cache âm** (`Serum vitamin C combo 2` tự trả về `IN_STOCK` ngay khi `order-service` lên `UP`).
  - Toàn bộ 14 container `ecommerce` đang `Up`, `ecommerce-product-service-1` log `0` error.
- **Live Benchmark Before (OpenSearch không cache) vs After (OpenSearch + Short-TTL `5s` Cache, qua Gateway `http://localhost:8081`):**
  - `GET /api/v1/products?size=20`: `323,1 ms` (p50 `287,7 ms`) -> cold `277,2 ms`, **warm mean `49,9 ms` (`p50 45,4 ms`)** (**~6,5× nhanh hơn**)
  - `GET /api/v1/products?q=ao&size=20`: `318,0 ms` (p50 `271,7 ms`) -> cold `379,3 ms`, **warm mean `54,6 ms` (`p50 54,4 ms`)** (**~5,8× nhanh hơn**)
  - `GET /api/v1/products?q=dien thoai&size=20`: `263,3 ms` -> cold `212,4 ms`, **warm mean `65,9 ms` (`p50 65,4 ms`)** (**~4,0× nhanh hơn**)
  - `GET /api/v1/products?q=ao&size=50`: `367,5 ms` (p50 `366,0 ms`) -> cold `153,0 ms`, **warm mean `51,2 ms` (`p50 49,2 ms`)** (**~7,2× nhanh hơn**)
  - `GET /api/v1/products?sort=ratingAverage,desc`: `220,6 ms` (p50 `184,1 ms`) -> cold `173,2 ms`, **warm mean `49,3 ms` (`p50 48,2 ms`)** (**~4,5× nhanh hơn**)
  - `GET /api/v1/products/{id}/related`: `307,8 ms` (p50 `267,0 ms`) -> cold `363,6 ms`, **warm mean `107,3 ms` (`p50 73,3 ms`, `min 44,1 ms`)**
  - `GET /api/v1/products/{id}/alternatives`: `235,3 ms` (p50 `249,8 ms`) -> cold `288,6 ms`, **warm mean `54,5 ms` (`p50 54,0 ms`)** (**~4,3× nhanh hơn**)
  - `GET /api/v1/products/{id}` (detail giữ đọc **live**): cold `2.977,9 ms`, warm `mean 1.307,5 ms` (không dùng cache theo mặc định `include-detail=false`).
  - Concurrency (`q=ao&size=20`):
    - `c=3 (n=6)`: `7,90 rps` (`p50 299,3 ms`) -> **`36,89 rps` (`p50 49,2 ms`, `max 93,3 ms`, `6/6 200 OK`)**
    - `c=5 (n=10)`: `6,64 rps` (`p50 602,7 ms`) -> **`95,64 rps` (`p50 41,9 ms`, `max 66,9 ms`, `10/10 200 OK`)**
    - `c=10 (n=10)`: `5,98 rps` (`p50 1.105,2 ms`) -> **`130,71 rps` (`p50 60,9 ms`, `max 69,1 ms`, `10/10 200 OK`)**
    - `c=25 (n=25)`: `11,34 rps` (`p50 1.862,3 ms`) -> **`139,64 rps` (`p50 133,9 ms`, `max 163,2 ms`, `25/25 200 OK`)**
    - **Cold stampede `c=25 (n=25)` trên `page=9` (chưa warm):** **`25/25 200 OK` trong `0,27s` (`92,96 rps`, `p50 236,6 ms`, `max 261,4 ms`)**; log `ecommerce-order-service-1` ghi nhận chỉ **1** request `GET /internal/v1/inventory/availability` (`168 ms`) phục vụ toàn bộ 25 luồng miss đồng thời.

## Result

Đã hoàn tất triển khai và kiểm chứng cache ngắn (`TTL=5s`, `maxEntries=10.000`, Pure Java 21 per-`productId` + single-flight coalescing) cho luồng hiển thị tồn kho công khai tại `product-service`. Thời gian đáp ứng các truy vấn lặp qua Gateway giảm từ `~220–368 ms` xuống `~49–66 ms` (`4–7×` nhanh hơn), tải đồng thời `c=25` tăng thông lượng `~12,3×` (`11,34 -> 139,64 rps`) với `0` lỗi và không còn timeout Feign sang `order-service`, trong khi luồng `getProductDetail`, Admin, Seller và `order-service` vẫn giữ đọc live theo `G-11`/`NFR-PERF-11`. Có thể tắt tức thời qua `PRODUCT_INVENTORY_CACHE_ENABLED=false`.
