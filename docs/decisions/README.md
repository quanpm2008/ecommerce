# Decisions

Decision records preserve lasting product, architecture, data ownership,
security, compatibility, and validation choices that future work must inherit.

Use `docs/templates/decision.md`. Task-local implementation choices remain in
the active execution plan and do not require a separate decision.

An installed consumer begins with no fabricated decisions. Add local decision
documents here as real choices are accepted, then index them in this file.

## Index

- [0001 Refresh token trong cookie HttpOnly và kiểm tra Origin](0001-refresh-cookie-va-origin.md) — Accepted 2026-11-20
- [0002 Giới hạn tần suất và kích thước body tại Gateway](0002-gioi-han-tan-suat-gateway.md) — Accepted 2026-11-20
- [0003 Một phiên refresh trên User](0003-mot-phien-refresh-tren-user.md) — Accepted 2026-11-23; đặc tả mới, chưa triển khai code/database
- [0004 Dùng OpenSearch cho tìm kiếm và gợi ý sản phẩm công khai](0004-opensearch-product-search.md) — Accepted 2026-12-13; thay Hybrid AI Search trên nhánh `fea/product-service`
- [0005 Triển khai Assistant Chatbot phân tầng với Java 21 và Gemini 3.5 Flash Lite](0005-assistant-chatbot.md) — Accepted 2026-12-13; chỉ user đăng nhập, Zero-Privilege, PostgreSQL schema `assistant` (không Redis)
- [0006 Tích hợp cổng thanh toán VNPay Sandbox trong `payment-service` (giữ `payment-simulator` cho kiểm thử/CI)](0006-vnpay-sandbox-payment-gateway.md) — Accepted 2026-12-23; hướng Cách 1 cho đồ án sinh viên không phát sinh tiền thật
