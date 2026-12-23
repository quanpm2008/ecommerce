---
id: faq-nguoi-ban
title: Câu hỏi thường gặp dành cho Người bán (Seller)
audience: SELLER
kind: faq
updated_at: 2026-12-13
sources:
  - docs/assistant/policies/06-quy-dinh-nguoi-ban.md
  - docs/assistant/policies/04-thanh-toan-giao-nhan-huy-don.md
---

# Câu hỏi thường gặp dành cho Người bán (Seller)

## 1. Tài khoản Seller đang chờ duyệt (`PENDING`) hoặc bị từ chối (`REJECTED`) có đăng nhập được không?
Không. Chỉ hồ sơ Seller đã được duyệt (`APPROVED`) mới đăng nhập bán hàng được. Nếu bị từ chối, bạn có thể xác minh lại email để nộp hồ sơ đăng ký mới; tên cửa hàng không được trùng với các Seller `PENDING` hoặc `APPROVED`.

## 2. Đăng sản phẩm mới cần tuân thủ giới hạn gì?
Mỗi sản phẩm thuộc 1 ngành hàng trong 10 ngành hàng nền, có 1 giá nguyên dương (VND), mô tả tối đa **5.000 ký tự**, ít nhất 1 ảnh hoặc video và tối đa **9 tệp** (gồm tối đa **2 video**). Sản phẩm mới tạo ở trạng thái ẩn (`HIDDEN`) cho tới khi khởi tạo tồn kho hợp lệ.

## 3. Vì sao tôi không giảm được tồn kho xuống thấp hơn một mức nào đó?
Hệ thống không cho phép đặt tổng tồn kho thấp hơn số lượng hàng đang được giữ chỗ cho các phiên chờ thanh toán của khách. Khi tồn kho khả dụng còn **5 sản phẩm trở xuống**, hệ thống hiển thị cảnh báo tồn thấp.

## 4. Sản phẩm bị Quản trị viên gỡ thì Seller có tự bật bán lại được không?
Không. Khi sản phẩm bị gỡ, bạn chỉ xem được lý do gỡ chứ không thể tự chỉnh sửa hay bật bán lại. Quản trị viên chỉ có thể khôi phục sản phẩm đó trong vòng **30 ngày** (khi khôi phục sẽ về trạng thái ẩn `HIDDEN`).

## 5. Sàn thu hoa hồng bao nhiêu và tính vào lúc nào?
Nền tảng áp dụng mức hoa hồng chung **5% (500 bps)** cho mọi ngành hàng và mọi Người bán. Tỷ lệ này được chốt cố định trên từng đơn tại thời điểm khách checkout và tính làm tròn nửa lên một lần trên tổng đơn (`C = floor((G × 500 + 5000) / 10000)`).

## 6. Khi nào tiền bán hàng chuyển từ "chờ quyết toán" sang "khả dụng" để rút?
Sau khi khách thanh toán, tiền vào số dư chờ (`pending`) và chưa thể rút hay ứng trước. Tiền chỉ chuyển sang số dư khả dụng (`available`) khi đơn hàng đạt trạng thái **`CONFIRMED`** (khách bấm đã nhận hoặc tự xác nhận sau 7 ngày kể từ lúc `DELIVERED`).

## 7. Nếu khách hủy đơn trước khi giao thì có trừ vào ví khả dụng của Seller không?
Không. Tiền hoàn cho khách luôn lấy từ phần số dư đang chờ (`pending`) của đúng đơn hàng bị hủy đó, không bao giờ trừ vào số dư khả dụng hay tiền đã rút của Người bán.

## 8. Hạn mức rút tiền tối thiểu và số lần rút mỗi ngày là bao nhiêu?
Giao dịch rút tiền (mô phỏng tức thời) có mức tối thiểu là **10.000 VND** và không giới hạn số lần rút trong ngày. Quản trị viên không duyệt hay đảo ngược giao dịch rút.

## 9. Tài khoản Seller bị cấm (`BANNED`) có bị đóng băng tiền khả dụng không?
Không. Lệnh cấm không đóng băng số dư khả dụng. Seller `BANNED` vẫn xử lý được các đơn còn tồn và rút số dư khả dụng; nếu số dư khả dụng dương nhưng **dưới 10.000 VND**, hệ thống cho phép rút **toàn bộ** số dư đó một lần để hoàn tất nghĩa vụ.

## 10. Thời hạn Seller phải xác nhận giao hàng là bao lâu?
Bạn có **7 ngày** kể từ lúc đơn thanh toán thành công (`paid_at`) để chuyển trạng thái sang đã giao (`DELIVERED`) hoặc từ chối giao hàng (có nhập lý do tối đa 500 ký tự). Quá 7 ngày hệ thống tự hủy đơn và hoàn tiền cho khách.

## 11. Người bán cập nhật logo cửa hàng ở đâu?
Ảnh đại diện tài khoản (`avatar`) của Người bán được **dùng chung làm logo cửa hàng**. Bạn chỉ cần cập nhật ảnh đại diện trong hồ sơ tài khoản, không có mục tải logo riêng.
