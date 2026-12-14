---
id: 01-tai-khoan-bao-mat-dia-chi
title: Chính sách Tài khoản, Bảo mật, Địa chỉ & Thông báo
audience: PUBLIC
kind: canonical
updated_at: 2026-12-13
sources:
  - docs/requirements/identity.md
  - docs/requirements/parameters.md
  - docs/requirements/notifications.md
---

# Chính sách Tài khoản, Bảo mật, Địa chỉ & Thông báo

## 1. Tài khoản độc lập theo từng vai trò

Mỗi email chỉ gắn với một tài khoản duy nhất và mỗi tài khoản chỉ giữ một vai trò cố định (`Khách hàng`, `Người bán` hoặc `Quản trị viên`).

- Nếu người dùng muốn vừa mua hàng vừa bán hàng trên sàn, phải đăng ký hai tài khoản riêng biệt bằng hai email khác nhau; không chuyển đổi hoặc gộp chung vai trò trên cùng một tài khoản.
- Địa chỉ email đăng nhập không thể tự thay đổi sau khi đăng ký.
- Tài khoản đăng ký bằng mật khẩu thông thường và tài khoản đăng ký bằng Google không tự động gộp lại dù trùng email; người dùng cần đăng nhập đúng phương thức đã tạo ban đầu.
- Khách hàng đăng ký bằng Google phải bổ sung số điện thoại trong hồ sơ trước khi thực hiện đặt hàng.

## 2. Mật khẩu, Quên mật khẩu & Phiên đăng nhập

- **Độ mạnh mật khẩu:** Mật khẩu phải có tối thiểu **8 ký tự**, bao gồm ít nhất chữ hoa, chữ thường và chữ số.
- **Đặt lại mật khẩu:** Liên kết đặt lại mật khẩu gửi qua email có hiệu lực trong **30 phút** kể từ lúc tạo và **chỉ dùng được một lần**.
- **Nhập sai mật khẩu:** Hệ thống **không khóa tạm tài khoản** khi nhập sai mật khẩu nhiều lần, nhưng vẫn áp dụng giới hạn tần suất (rate limit) để chống lạm dụng.
- **Một phiên đăng nhập hiện hành:** Mỗi tài khoản chỉ duy trì một phiên đăng nhập có hiệu lực tại một thời điểm. Khi đăng nhập thành công trên thiết bị hoặc trình duyệt mới, phiên đăng nhập trước đó sẽ hết hiệu lực. Đổi mật khẩu hoặc đặt lại mật khẩu cũng thu hồi phiên hiện hành để bảo đảm an toàn.

## 3. Sổ địa chỉ giao hàng của Khách hàng

- Mỗi tài khoản Khách hàng được lưu tối đa **3 địa chỉ** giao hàng tại cùng một thời điểm.
- Nếu đã đủ 3 địa chỉ và muốn thêm địa chỉ mới, khách hàng cần xóa bớt một địa chỉ hiện có. Việc xóa địa chỉ chỉ gỡ khỏi sổ địa chỉ để giải phóng chỗ trống, **không làm thay đổi địa chỉ đã ghi nhận trong các đơn hàng cũ**.
- Hệ thống sử dụng danh mục địa giới hành chính **2 cấp** gồm **Tỉnh/Thành phố** và **Phường/Xã/Đặc khu** trực thuộc (không dùng cấp Quận/Huyện).

## 4. Thông báo trong ứng dụng

- Thông báo nghiệp vụ (trạng thái thanh toán, đơn hàng, hoàn tiền, ví người bán) được gửi trực tiếp trong ứng dụng (in-app).
- Hệ thống hiển thị tối đa **50 thông báo gần nhất** cho mỗi tài khoản và lưu giữ nội dung trong vòng **30 ngày**.
- Thông báo hoàn tiền, số dư ví hoặc rút tiền trên nền tảng hiện có nhãn **"Giả lập — không phát sinh tiền thật"**. Email thông báo nghiệp vụ là tính năng bổ sung ở giai đoạn sau (riêng email đặt lại mật khẩu và xác minh hồ sơ Người bán vẫn áp dụng bình thường).

## 5. Tài khoản bị hạn chế hoặc Cấm sử dụng

Quản trị viên có thể áp dụng lệnh cấm tài khoản khi phát hiện vi phạm thuộc các nhóm lý do: **Gian lận/lừa đảo**, hoặc (đối với Người bán) **Kinh doanh hàng cấm**, **Kinh doanh hàng giả/vi phạm sở hữu trí tuệ**, hoặc **Lý do khác**.

- **Khi tài khoản còn đơn hàng hoặc nghĩa vụ hoàn tiền/tài chính chưa hoàn tất:** Tài khoản chuyển sang trạng thái bị cấm giới hạn (`BANNED`). Người dùng vẫn được truy cập để xử lý nốt các đơn hàng/nghĩa vụ còn dở (ví dụ theo dõi đơn đang xử lý, xác nhận nhận hàng hoặc bấm thử lại hoàn tiền đối với Khách hàng; xử lý đơn tồn hoặc rút số dư khả dụng đối với Người bán), nhưng không được thêm giỏ hàng, đặt đơn mới, đánh giá hay đăng bán mới.
- **Khi mọi nghĩa vụ đã hoàn tất:** Tài khoản chuyển sang trạng thái vô hiệu hóa (`DISABLED`) và không thể đăng nhập. Nếu được mở khóa lại, yêu cầu khôi phục chỉ có hiệu lực trong cửa sổ **30 ngày** kể từ lúc vô hiệu hóa; quá hạn vẫn không làm mất tiền hoặc xóa dữ liệu lịch sử.
