---
id: 04-thanh-toan-giao-nhan-huy-don
title: Chính sách Thanh toán, Xử lý đơn hàng, Hủy đơn & Đổi trả
audience: PUBLIC
kind: canonical
updated_at: 2026-12-13
sources:
  - docs/requirements/checkout-orders.md
  - docs/requirements/payments.md
  - docs/requirements/finance.md
  - docs/requirements/parameters.md
  - docs/decisions/0005-assistant-chatbot.md
---

# Chính sách Thanh toán, Xử lý đơn hàng, Hủy đơn & Đổi trả

## 1. Phạm vi Thanh toán & Giao nhận trên nền tảng

- Hoạt động thanh toán, ví điện tử và giao hàng trên hệ thống hiện vận hành ở **chế độ mô phỏng học tập/kiểm thử** thông qua bộ giả lập nội bộ, **không phát sinh giao dịch tiền thật** với ngân hàng hay tổ chức thanh toán.
- Nền tảng **chưa tích hợp đơn vị vận chuyển bên ngoài**; tiến trình giao hàng được thể hiện qua các trạng thái xử lý đơn trực tiếp trên hệ thống.
- **Phí vận chuyển:** Luôn bằng **0 VND (miễn phí vận chuyển)** cho mọi đơn hàng ở phiên bản hiện tại.
- **Mã đơn hàng & Mã vận đơn:** Hệ thống định danh đơn hàng và phiên thanh toán bằng **UUID**, **không sử dụng mã vận đơn** hay mã hiển thị ngắn riêng (riêng giao dịch rút tiền của Người bán vẫn có `withdrawalCode`).
- **Phương thức thanh toán & Tính năng chưa hỗ trợ (MVP):** Hệ thống áp dụng thanh toán trực tuyến một lần cho cả phiên qua bộ giả lập thanh toán nội bộ — **chưa hỗ trợ thanh toán khi nhận hàng (COD)**, **chưa hỗ trợ mã giảm giá/voucher/khuyến mãi** và **chưa hỗ trợ xuất hóa đơn VAT**.

## 2. Thời hạn chờ thanh toán (15 phút) & Thanh toán muộn

- Mỗi phiên thanh toán có thời hạn chờ là **15 phút** kể từ khi tạo phiên. Khách hàng thực hiện thanh toán một lần cho toàn bộ phiên (gồm tất cả các đơn hàng thuộc phiên đó).
- Nếu hết **15 phút** mà chưa thanh toán thành công (và không có giao dịch đang chờ xác nhận), phiên tự động đóng với trạng thái hết hạn (`EXPIRED`) và giải phóng toàn bộ hàng giữ chỗ.
- **Trường hợp thanh toán thành công muộn sau khi phiên đã đóng:** Hệ thống không mở lại đơn hàng cũ và không trừ tồn kho; thay vào đó, hệ thống tự động tạo yêu cầu **hoàn tiền toàn bộ phiên** cho khách hàng.

## 3. Vòng đời đơn hàng & Hai mốc thời hạn 7 ngày

Sau khi thanh toán thành công, từng đơn hàng đi qua các trạng thái chuẩn sau (hệ thống không có trạng thái trung gian "đang giao"):

1. **`PAID` (Đã thanh toán — chờ xử lý):** Đơn mới thanh toán thành công, đang chờ Người bán chuẩn bị hàng.
2. **`PACKING` (Đang đóng gói):** Người bán đã bấm bắt đầu chuẩn bị/đóng gói đơn hàng.
3. **`DELIVERED` (Đã giao — chờ khách xác nhận):** Người bán xác nhận đã giao hàng tới khách.
4. **`CONFIRMED` (Hoàn tất):** Khách hàng bấm xác nhận đã nhận hàng hoặc hết thời hạn tự xác nhận.

Hệ thống áp dụng **2 mốc thời hạn 7 ngày độc lập** cho từng đơn hàng:
- **Mốc 7 ngày của Người bán:** Tính từ thời điểm thanh toán thành công, Người bán có tối đa **7 ngày** để xác nhận đã giao hàng (`DELIVERED`) hoặc từ chối giao hàng. Quá 7 ngày mà Người bán chưa xử lý, hệ thống tự động hủy đơn và kích hoạt hoàn tiền cho Khách hàng.
- **Mốc 7 ngày của Khách hàng:** Tính từ thời điểm đơn chuyển sang `DELIVERED`, Khách hàng có tối đa **7 ngày** để bấm **"Đã nhận hàng"**. Quá 7 ngày không phản hồi, hệ thống tự động xác nhận đơn hoàn tất (`CONFIRMED`).
- **Cảnh báo sắp hết hạn:** Hệ thống gửi cảnh báo khi thời gian xử lý còn **từ 24 giờ trở xuống** trước hạn 7 ngày.

## 4. Quy định Hủy đơn hàng

- **Hủy trước khi thanh toán:** Khách hàng được phép hủy toàn bộ phiên chờ thanh toán (`AWAITING_PAYMENT`) nếu chưa có giao dịch thanh toán đang chờ xử lý (`PENDING`). Việc hủy phiên này không cần hoàn tiền vì chưa thu tiền.
- **Hủy đơn sau khi đã thanh toán (chỉ áp dụng khi đơn còn `PAID`):** Khách hàng chỉ có thể tự hủy từng đơn riêng lẻ khi đơn vẫn đang ở trạng thái **`PAID`** (tức là **trước khi Người bán chuyển đơn sang `PACKING`**). Khi hủy, khách cần chọn một lý do theo danh mục (*Đổi ý*, *Đặt nhầm*, *Tìm được giá tốt hơn*, *Đổi địa chỉ*, hoặc *Khác* — nếu chọn *Khác* bắt buộc nhập ghi chú tối đa **500 ký tự**).
- **Đổi địa chỉ sau khi đặt đơn:** Hệ thống không hỗ trợ sửa trực tiếp địa chỉ giao hàng trên đơn đã tạo. Nếu muốn đổi địa chỉ, bạn cần hủy đơn khi đơn còn ở trạng thái **`PAID`** (chọn lý do *Đổi địa chỉ*) rồi đặt lại đơn mới.
- **Người bán từ chối giao hàng:** Khi đơn đang ở trạng thái `PAID` hoặc `PACKING`, Người bán có thể chọn từ chối giao hàng (bắt buộc nhập ghi chú lý do tối đa **500 ký tự**). Đơn sẽ bị hủy và hoàn tiền cho Khách hàng.

## 5. Chính sách Đổi trả sau khi giao hàng

- Ở phiên bản hiện tại (MVP), nền tảng **chưa hỗ trợ hủy đơn, đổi hàng hoặc trả hàng/hoàn tiền** sau khi đơn hàng đã chuyển sang trạng thái **`DELIVERED`** (đã giao) hoặc **`CONFIRMED`** (đã xác nhận nhận hàng).
- Khách hàng chỉ được hoàn tiền khi đơn bị hủy ở giai đoạn `PAID`/`PACKING` (do khách hủy trước khi đóng gói, Người bán từ chối/quá hạn 7 ngày không giao, hoặc sản phẩm/cửa hàng không hợp lệ tại thời điểm ghi nhận thu tiền).
