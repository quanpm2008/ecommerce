---
id: 05-hoan-tien-xu-ly-su-co
title: Chính sách Hoàn tiền & Tự động thử lại
audience: PUBLIC
kind: canonical
updated_at: 2026-12-13
sources:
  - docs/requirements/payments.md
  - docs/requirements/parameters.md
  - docs/requirements/notifications.md
  - docs/requirements/finance.md
---

# Chính sách Hoàn tiền & Tự động thử lại

## 1. Các trường hợp được hoàn tiền

*(Lưu ý: hoàn tiền trên nền tảng hoạt động ở chế độ mô phỏng nội bộ, không phát sinh chuyển khoản ngân hàng thật)*

Hệ thống tự động tạo yêu cầu hoàn tiền trong 2 phạm vi:
- **Hoàn tiền theo từng đơn (`ORDER`):** Áp dụng khi đơn hàng đã thanh toán bị hủy hợp lệ trước lúc giao — gồm khách hàng tự hủy khi đơn ở trạng thái `PAID`, Người bán từ chối giao hàng khi ở `PAID`/`PACKING`, Người bán quá hạn **7 ngày** không giao, hoặc hệ thống phát hiện sản phẩm/cửa hàng không đủ điều kiện tại thời điểm áp dụng kết quả thu tiền.
- **Hoàn tiền toàn bộ phiên (`FULL_CHECKOUT`):** Áp dụng khi giao dịch thanh toán báo thành công muộn sau khi phiên chờ thanh toán đã bị đóng (`CLOSED`).

Mỗi đơn hàng bị hủy hoặc mỗi phiên thanh toán muộn chỉ phát sinh tối đa một nghĩa vụ hoàn tiền tương ứng; tổng số tiền hoàn không bao giờ vượt quá số tiền đã thu.

## 2. Cơ chế tự động thử lại khi hoàn tiền lỗi

Khi phát sinh lệnh hoàn tiền, hệ thống áp dụng chu kỳ xử lý như sau:
- Mỗi chu kỳ gồm **1 lần thực hiện đầu tiên** và tối đa **3 lần thử lại tự động** nếu lần trước đó bị lỗi thất bại rõ ràng.
- Thời gian chờ giữa các lần thử lại lần lượt là **1 phút**, **5 phút** và **15 phút** tính từ thời điểm thất bại trước (tổng thời gian chờ tối đa khoảng 21 phút, chưa bao gồm độ trễ xử lý của tác vụ nền).
- Nếu cổng thanh toán trả kết quả đang chờ (`PENDING`) hoặc hết thời gian chờ phản hồi (timeout), hệ thống sẽ tiếp tục **tra cứu lại trạng thái** chứ **không** trừ vào 3 lượt thử lại và không phát lệnh hoàn tiền mới gây hoàn trùng.

## 3. Khi hết 3 lần thử lại tự động (Khách hàng bấm thử lại)

- Nếu đã thực hiện đủ 1 lần đầu + 3 lần thử lại tự động mà hoàn tiền vẫn thất bại, hệ thống sẽ **dừng thử lại tự động** và gửi thông báo trong ứng dụng tới **đúng Khách hàng chủ giao dịch thanh toán**.
- Lúc này, chỉ chính **Khách hàng đã thanh toán** mới có quyền bấm nút **"Thử lại hoàn tiền"** để mở một chu kỳ thử lại mới (giữ nguyên số tiền, mã hoàn tiền và toàn bộ lịch sử trước đó; kể cả khi tài khoản Khách hàng đang ở trạng thái `BANNED` giới hạn vẫn được phép thực hiện thao tác này).
- **Quản trị viên và Người bán không được phép bấm thử lại hoàn tiền thay cho Khách hàng** và cũng không thể đánh dấu hoàn tiền thủ công.

## 4. Thời điểm xác nhận hoàn tiền thành công

- Hệ thống chỉ ghi nhận đơn/phiên đã hoàn tiền thành công khi nhận được xác nhận `SUCCESS` từ bộ xử lý thanh toán.
- Tiền hoàn luôn được lấy từ khoản tiền đang chờ quyết toán của chính đơn hàng bị hủy, **không trừ vào số dư khả dụng hoặc tiền đã rút của Người bán**.
