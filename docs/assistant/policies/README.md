# Kho tài liệu Chính sách & Trợ giúp (`assistant`)

Thư mục này chứa bộ **Chính sách gốc** dùng chung làm nguồn chuẩn cho chỉ mục BM25 của `assistant-service` và các trang `/chinh-sach/<slug>` trên Frontend.

## Quy ước cấu trúc & Phân quyền (`audience`)

Mỗi file chính sách sử dụng frontmatter YAML và phân đoạn theo tiêu đề `## N. Tiêu đề` (tương ứng anchor `#muc-N` trong trích dẫn):

| File | Slug / Đường dẫn trích dẫn | `audience` | Phạm vi nội dung |
|---|---|---|---|
| [01-tai-khoan-bao-mat-dia-chi.md](01-tai-khoan-bao-mat-dia-chi.md) | `/chinh-sach/01-tai-khoan-bao-mat-dia-chi` | `PUBLIC` | Đăng ký, mật khẩu, phiên, địa chỉ giao hàng, thông báo in-app, hạn chế tài khoản |
| [02-tim-kiem-san-pham-danh-gia.md](02-tim-kiem-san-pham-danh-gia.md) | `/chinh-sach/02-tim-kiem-san-pham-danh-gia` | `PUBLIC` | 10 ngành hàng, tìm kiếm không dấu, hiển thị tồn kho/bán chạy, đánh giá sản phẩm |
| [03-gio-hang-mua-ngay-dat-hang.md](03-gio-hang-mua-ngay-dat-hang.md) | `/chinh-sach/03-gio-hang-mua-ngay-dat-hang` | `PUBLIC` | Giới hạn giỏ hàng, Mua ngay, tách đơn theo cửa hàng, giữ tồn & chốt giá |
| [04-thanh-toan-giao-nhan-huy-don.md](04-thanh-toan-giao-nhan-huy-don.md) | `/chinh-sach/04-thanh-toan-giao-nhan-huy-don` | `PUBLIC` | Thời hạn chờ 15 phút (`P-01`), thanh toán muộn, hai mốc 7 ngày, hủy đơn & đổi trả MVP |
| [05-hoan-tien-xu-ly-su-co.md](05-hoan-tien-xu-ly-su-co.md) | `/chinh-sach/05-hoan-tien-xu-ly-su-co` | `PUBLIC` | Điều kiện hoàn tiền, chu kỳ thử lại 1/5/15 phút, khách tự bấm Thử lại hoàn tiền |
| [06-quy-dinh-nguoi-ban.md](06-quy-dinh-nguoi-ban.md) | `/chinh-sach/06-quy-dinh-nguoi-ban` | `SELLER` | Đăng ký Seller, đăng/gỡ sản phẩm, hoa hồng 5%, quyết toán, ví & rút tiền |

### Quy tắc lọc quyền (BM25 Pre-filtering)
* Người dùng có vai trò `CUSTOMER`: chỉ được truy xuất các tài liệu có `audience: PUBLIC`.
* Người dùng có vai trò `SELLER`: được truy xuất cả tài liệu `audience: PUBLIC` và `audience: SELLER`.
* Các bài viết Trợ giúp / FAQ nằm tại [../faq/](../faq/01-faq-mua-hang-tai-khoan.md) (`kind: faq`), có hệ số BM25 thấp hơn chính sách gốc (chính sách gốc được nhân `1.5x`) và gắn `audience` tương ứng.
* Cấu hình Tầng 1 và từ đồng nghĩa BM25 đặt tại [../config/tier1-faq.json](../config/tier1-faq.json) và [../config/synonyms.json](../config/synonyms.json); bộ kiểm thử offline đặt tại [../eval/eval-suite.json](../eval/eval-suite.json).
