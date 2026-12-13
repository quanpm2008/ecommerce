---
id: 03-gio-hang-mua-ngay-dat-hang
title: Chính sách Giỏ hàng, Mua ngay & Đặt hàng đa cửa hàng
audience: PUBLIC
kind: canonical
updated_at: 2026-12-13
sources:
  - docs/requirements/checkout-orders.md
  - docs/requirements/parameters.md
---

# Chính sách Giỏ hàng, Mua ngay & Đặt hàng đa cửa hàng

## 1. Quy định Giỏ hàng

- Khách hàng phải đăng nhập tài khoản Khách hàng để lưu và quản lý giỏ hàng.
- Mỗi giỏ hàng chứa tối đa **50 dòng sản phẩm khác nhau**.
- Mỗi dòng sản phẩm cho phép chọn số lượng từ **1 đến 99 đơn vị**. Nếu thêm lại một sản phẩm đã có sẵn trong giỏ, số lượng sẽ được cộng dồn vào dòng hiện tại (tối đa không quá 99).
- Mỗi sản phẩm trên sàn có một mức giá VND cố định theo từng sản phẩm (chưa tách biến thể/SKU riêng). Nếu sản phẩm bị ẩn hoặc gỡ trong lúc nằm trong giỏ, hệ thống sẽ thông báo khi khách mở lại giỏ hoặc trước lúc đặt hàng.

## 2. Chế độ "Mua ngay"

- Nút **Mua ngay** cho phép đặt trực tiếp **1 sản phẩm** với số lượng từ **1 đến 99 đơn vị** (không vượt quá tồn kho khả dụng).
- Thao tác Mua ngay **không đọc, không thêm mới và không làm thay đổi** các sản phẩm đang có trong giỏ hàng hiện tại của khách hàng.
- Nếu khách hàng bấm Mua ngay khi chưa đăng nhập, hệ thống yêu cầu đăng nhập rồi quay lại xác nhận tiếp, không tự động tạo đơn.

## 3. Đặt hàng nhiều cửa hàng & Tách đơn

- Trong một lần thanh toán từ giỏ hàng, khách hàng có thể chọn sản phẩm từ **nhiều cửa hàng (Người bán) khác nhau**.
- Khi xác nhận đặt hàng, hệ thống tạo **1 phiên thanh toán chung** nhưng tự động **tách thành nhiều đơn hàng độc lập**, mỗi cửa hàng tương ứng đúng **1 đơn hàng** để phục vụ đóng gói, giao hàng, hủy đơn và hoàn tiền riêng lẻ.
- Tại một thời điểm, mỗi tài khoản Khách hàng chỉ được mở tối đa **1 phiên chờ thanh toán** (`AWAITING_PAYMENT`). Nếu muốn tạo đơn mới khi đang còn phiên chờ, khách cần hoàn tất thanh toán hoặc hủy phiên đang chờ đó.

## 4. Giữ tồn kho, Cập nhật giá & Điều kiện đặt hàng

- **Chốt giá theo thời điểm tạo đơn:** Giá sản phẩm trong đơn hàng là giá tại thời điểm đơn hàng được tạo. Nếu Người bán đổi giá sau khi đơn đã tạo, giá của đơn cũ không bị thay đổi. Nếu giá hoặc tồn kho thay đổi ngay trong lúc khách đang xem trước (Preview) trước khi bấm thanh toán, hệ thống sẽ yêu cầu xác nhận lại giá mới.
- **Giữ chỗ tồn kho:** Ngay khi tạo phiên chờ thanh toán, hệ thống tạm giữ số lượng tồn kho tương ứng cho các đơn hàng trong phiên để tránh bán vượt tồn. Nếu thanh toán thất bại, hết hạn hoặc khách hủy phiên trước khi thu tiền, toàn bộ số lượng giữ chỗ được nhả lại ngay.
- **Điều kiện bắt buộc:** Phải có tài khoản Khách hàng hợp lệ, đã có số điện thoại liên hệ và chọn địa chỉ nhận hàng hợp lệ (thuộc 2 cấp Tỉnh/Thành phố – Phường/Xã/Đặc khu).
