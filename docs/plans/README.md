# Execution Plans

Execution plans are Git-native working memory for complex tasks. They preserve
enough context for another agent or human to resume work without reconstructing
intent from chat history or a partial diff.

## When To Create A Plan

Use an ephemeral plan for bounded, single-session work.

Create one durable plan when work spans sessions, coordinates contributors, has
meaningful dependencies or ordering, requires recovery steps, or would be unsafe
to resume from the diff alone.

Use `docs/templates/exec-plan.md` and place the file under `active/`.
For an explicitly authorized baseline-to-rerun Harness experiment, use
`docs/templates/harness-improvement.md` instead.

## Lifecycle

```text
docs/plans/active/<slug>.md
  -> update progress and decisions during implementation
  -> record final validation and result
  -> move to docs/plans/completed/<slug>.md
```

The plan is the primary task artifact. Promote a lasting product or architecture
decision into `docs/decisions/`; keep task-local choices in the plan.

## Active Plans

- [Gateway warm-up và cache hiển thị Catalog](active/catalog-warmup.md): kiểm tra và phát hành Product + Gateway trên Cloud Course.

- [Tích hợp cổng thanh toán VNPay Sandbox (`payment-service`)](active/vnpay-sandbox-integration.md): hoàn tất Giai đoạn 0–4 phía Backend (`V11` + VNPay v2.1.0 adapter + IPN), `gateway-service` (public GET IPN) và Compose/env (`payment-service` **63/63 PASS**, `gateway-service` **307/307 PASS**, `compose.yaml` hợp lệ); giữ `active/` chờ Giai đoạn 5 E2E live trên tài khoản VNPay Sandbox của người dùng & kiểm tra Frontend.
- [Triển khai Assistant Chatbot (`assistant-service`)](active/assistant-chatbot.md): backend `assistant-service` + Gateway + Identity + Compose hoàn tất (`25/25` `mvn verify` + `129/129` Gateway `JwtTests`/`RoutingTests` sau tính năng lịch sử đa phiên V2 không hết hạn, tối đa 50 phiên/user, `GET /api/v1/assistant/sessions`, sửa dứt điểm hư từ tiếng Việt & xếp hạng shop Tier 2, `PostCheckValidator` giá `"đồng"`/`Mua ngay` và khóa `FOR UPDATE` chống trùng `turn_index`; container `assistant-service` `target: dev` đã rebuild & xác minh E2E qua Gateway cùng Frontend ở repo `ecommerce-frontend`); giữ `active/` chờ trang `/chinh-sach/...` và chốt deploy.
- [Đồng bộ identity-service theo đặc tả v1.1 và hoàn thiện Gateway trên WebFlux](active/identity-gateway-alignment.md): bước 0 xong; tiếp theo G1 chuyển Gateway sang WebFlux.
- [Đồng bộ Thẻ 15 — tiến độ và bản vá remote](active/the-15-docs-remote-patches.md): repository và 12 thẻ Google Docs đã sửa/đối chiếu sau lưu; chỉ Figma/drawio còn Blocked. Bằng chứng từng thẻ và bản vá thiết kế nằm trong cùng file.
- [Triển khai AI Đợt 1 — Nâng cao Trải nghiệm Mua hàng (`product-service`)](active/ai-shopping-phase1.md): **Superseded** bởi [opensearch-product-search.md](completed/opensearch-product-search.md) (đã thay Hybrid Search bằng OpenSearch, gỡ `POST /api/v1/products/ai-search`).

## Completed Plans

- [Product capacity và Eureka drain](completed/product-capacity.md): Product :22, hai task healthy, 172 kết nối không dành riêng; Gateway giữ nguyên sizing.

- [Triển khai Cache ngắn cho `availability` (`product-service`)](completed/inventory-short-cache.md): đã hoàn thành và kiểm chứng (`27/27` tests pass, warm `GET /products` giảm từ `220–368 ms` xuống `49–66 ms`, `c=25` đạt `139,64 rps` / `0` lỗi, cold stampede `25` luồng gộp còn `1` call sang `order-service`).
- [Thay thế Hybrid Search bằng OpenSearch (`product-service`)](completed/opensearch-product-search.md): đã hoàn thành và kiểm chứng trên nhánh `fea/product-service` (23/23 `product-service` test + 79/79 `JwtTests` pass sau `V10`, giảm độ trễ tìm kiếm từ ~1,0–1,2s xuống ~207,8–367,5 ms khi có kết quả và ~65,8 ms khi 0 kết quả).
- [Tối ưu hiệu năng tìm kiếm (`product-service` & `identity-service`)](completed/product-search-performance.md): đã hoàn thành và kiểm chứng trên nhánh `fea/product-service` (giảm độ trễ tìm kiếm từ ~13s xuống ~1,0–1,2s và xóa lỗi `503` khi chạy đồng thời).
