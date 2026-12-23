---
id: faq-thanh-toan-hoan-tien
title: Câu hỏi thường gặp về Thanh toán, Giao nhận, Hủy đơn & Hoàn tiền
audience: PUBLIC
kind: faq
updated_at: 2026-12-13
sources:
  - docs/assistant/policies/04-thanh-toan-giao-nhan-huy-don.md
  - docs/assistant/policies/05-hoan-tien-xu-ly-su-co.md
  - docs/assistant/policies/01-tai-khoan-bao-mat-dia-chi.md
---

# Câu hỏi thường gặp về Thanh toán, Giao nhận, Hủy đơn & Hoàn tiền

## 1. Hệ thống có thanh toán tiền thật và ship qua đơn vị vận chuyển ngoài không?
Hiện tại, thanh toán, ví điện tử và quy trình giao hàng trên nền tảng hoạt động ở **chế độ mô phỏng học tập/kiểm thử** qua bộ giả lập nội bộ — chưa thu tiền ngân hàng thật và chưa tích hợp đơn vị vận chuyển bên ngoài.

## 2. Tôi có bao nhiêu thời gian để thanh toán sau khi bấm đặt hàng?
Phiên chờ thanh toán có thời hạn **15 phút** kể từ khi tạo. Hết 15 phút mà chưa thanh toán xong (và không có giao dịch đang chờ xác nhận), phiên tự đóng và trả lại hàng giữ chỗ về kho.

## 3. Nếu thanh toán thành công muộn sau khi phiên 15 phút đã đóng thì có mất tiền không?
Không. Hệ thống không mở lại đơn cũ mà sẽ tự động tạo yêu cầu **hoàn tiền toàn bộ phiên** cho giao dịch thanh toán muộn đó.

## 4. Vì sao không thấy trạng thái "đang giao hàng" trên đơn?
Đơn hàng sau thanh toán đi qua 4 trạng thái: **Đã thanh toán (`PAID`) → Đang đóng gói (`PACKING`) → Đã giao — chờ khách xác nhận (`DELIVERED`) → Hoàn tất (`CONFIRMED`)**. Nền tảng không dùng trạng thái trung gian "đang giao".

## 5. Người bán xử lý đơn trong bao lâu? Quá hạn không giao thì sao?
Người bán có tối đa **7 ngày** kể từ lúc thanh toán để xác nhận đã giao (`DELIVERED`) hoặc từ chối giao. Nếu quá 7 ngày mà Người bán không xử lý, hệ thống tự động hủy đơn và hoàn tiền cho bạn.

## 6. Tôi quên bấm "Đã nhận hàng" sau khi đơn đã giao thì sao?
Từ lúc đơn chuyển sang `DELIVERED`, bạn có **7 ngày** để bấm **"Đã nhận hàng"**. Nếu quá 7 ngày bạn không phản hồi, hệ thống tự động xác nhận đơn hoàn tất (`CONFIRMED`). Khi còn từ **24 giờ** trở xuống trước hạn 7 ngày, hệ thống có gửi cảnh báo.

## 7. Khi nào tôi được hủy đơn hàng đã thanh toán?
Bạn chỉ hủy được từng đơn riêng lẻ khi đơn vẫn còn ở trạng thái **`PAID`** (tức là trước khi Người bán chuyển sang đóng gói `PACKING`). Khi hủy bạn chọn lý do trong danh sách (nếu chọn *Khác* cần ghi chú tối đa 500 ký tự). Nếu chưa thanh toán, bạn có thể hủy cả phiên chờ khi chưa có giao dịch `PENDING`.

## 8. Đơn đã giao (`DELIVERED`) hoặc đã hoàn tất (`CONFIRMED`) có đổi trả, hoàn tiền được không?
Hiện tại ở phiên bản MVP, hệ thống **chưa hỗ trợ hủy đơn, đổi hàng hoặc trả hàng/hoàn tiền** sau khi đơn đã sang `DELIVERED` hoặc `CONFIRMED`.

## 9. Hoàn tiền mất bao lâu và nếu hoàn lỗi thì xử lý thế nào?
Khi phát sinh hoàn tiền, hệ thống thực hiện **1 lần đầu** và tự động thử lại tối đa **3 lần** nếu thất bại rõ ràng, chờ lần lượt **1 phút, 5 phút và 15 phút** (ước tính khoảng 21 phút cho các khoảng chờ). Nếu giao dịch còn `PENDING`/timeout, hệ thống tiếp tục tra cứu mà không trừ vào 3 lượt thử lại.

## 10. Hết 3 lần thử lại hoàn tiền tự động mà vẫn thất bại thì ai xử lý?
Hệ thống sẽ dừng thử lại tự động và gửi thông báo trong ứng dụng cho chính bạn (người đã thanh toán). Lúc này bạn bấm nút **"Thử lại hoàn tiền"** để mở một chu kỳ thử lại mới. Admin và Người bán không thể bấm hoàn tiền thay bạn.

## 11. Tài khoản đang bị cấm (`BANNED`) có theo dõi đơn hay bấm thử lại hoàn tiền được không?
Nếu tài khoản đang ở trạng thái `BANNED` do còn nghĩa vụ đơn hàng hoặc hoàn tiền chưa hoàn tất, bạn vẫn được xem các đơn/phiên còn nghĩa vụ, hủy đơn `PAID`, xác nhận `DELIVERED` hoặc bấm **Thử lại hoàn tiền** (nếu là chủ thanh toán), nhưng không được mua thêm hay thêm giỏ hàng.

## 12. Thông báo đơn hàng và hoàn tiền được lưu trong bao lâu?
Thông báo trong ứng dụng hiển thị tối đa **50 thông báo gần nhất** và lưu giữ trong **30 ngày**.

## 13. Phí vận chuyển trên sàn được tính như thế nào?
Ở phiên bản hiện tại, **phí vận chuyển luôn bằng 0 VND (miễn phí vận chuyển)** cho mọi đơn hàng.

## 14. Sàn có hỗ trợ thanh toán khi nhận hàng (COD), mã giảm giá (voucher) hoặc xuất hóa đơn VAT không?
Không. Ở phiên bản hiện tại (MVP), nền tảng thanh toán trực tuyến một lần qua bộ giả lập nội bộ và **chưa hỗ trợ thanh toán khi nhận hàng (COD)**, **chưa hỗ trợ mã giảm giá/voucher/khuyến mãi** và **chưa hỗ trợ xuất hóa đơn VAT**.

## 15. Đơn hàng có mã vận đơn để tra cứu trên hãng vận chuyển không?
Không. Hệ thống chưa tích hợp đơn vị vận chuyển ngoài và **không có mã vận đơn**; mỗi đơn hàng và phiên thanh toán được định danh bằng **UUID** và theo dõi trực tiếp theo trạng thái `PAID → PACKING → DELIVERED → CONFIRMED`.

## 16. Đặt hàng xong có đổi được địa chỉ giao hàng không?
Không. Hệ thống không hỗ trợ sửa trực tiếp địa chỉ giao hàng của đơn đã tạo. Nếu đơn vẫn đang ở trạng thái **`PAID`** (chưa chuyển sang đóng gói `PACKING`), bạn có thể hủy đơn với lý do *Đổi địa chỉ* rồi đặt lại đơn mới.
