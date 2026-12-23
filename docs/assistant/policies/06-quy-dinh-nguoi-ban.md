---
id: 06-quy-dinh-nguoi-ban
title: Chính sách dành cho Người bán, Hoa hồng & Rút tiền
audience: SELLER
kind: canonical
updated_at: 2026-12-13
sources:
  - docs/requirements/identity.md
  - docs/requirements/catalog.md
  - docs/requirements/finance.md
  - docs/requirements/parameters.md
---

# Chính sách dành cho Người bán, Hoa hồng & Rút tiền

## 1. Đăng ký cửa hàng & Mở bán

- Tài khoản Người bán (`SELLER`) độc lập hoàn toàn với tài khoản Khách hàng (`CUSTOMER`).
- Tên cửa hàng không được trùng với tên của các Người bán đang chờ duyệt (`PENDING`) hoặc đã được duyệt (`APPROVED`).
- Hồ sơ đang chờ duyệt hoặc bị từ chối (`REJECTED`) chưa thể đăng nhập để bán hàng. Nếu hồ sơ bị từ chối (vì thông tin đăng ký không chính xác/không nhất quán, thông tin gian hàng không phù hợp hoặc lý do khác), Người bán có thể xác minh lại email để nộp hồ sơ đăng ký mới.
- **Ảnh đại diện & Logo cửa hàng:** Ảnh đại diện (`avatar`) của tài khoản Người bán được dùng chung làm **logo cửa hàng** (cập nhật qua hồ sơ tài khoản, không có mục tải logo riêng).

## 2. Quy định đăng sản phẩm & quản lý tồn kho

- **Điều kiện đăng/sửa:** Cửa hàng phải đã được duyệt (`APPROVED`) và tài khoản đang ở trạng thái hoạt động (`ACTIVE`). Tài khoản đang bị cấm (`BANNED`/`DISABLED`) không được tạo, sửa hoặc bật bán sản phẩm mới.
- **Giới hạn nội dung & media:**
  - Mỗi sản phẩm thuộc đúng **1 ngành hàng** trong 10 ngành hàng nền, có 1 mức giá nguyên dương (VND).
  - Mô tả sản phẩm tối đa **5.000 ký tự**.
  - Bắt buộc có ít nhất **1 ảnh hoặc video**, tối đa **9 tệp** trong đó tối đa **2 video** (giới hạn dung lượng/định dạng/thời lượng chi tiết chưa cố định ở mức đặc tả chung).
- **Quản lý tồn kho:** Sản phẩm mới tạo ở trạng thái ẩn (`HIDDEN`) cho đến khi tồn kho được khởi tạo hợp lệ. Khi cập nhật tồn kho, Người bán không được đặt tổng tồn nhỏ hơn số lượng đang giữ cho đơn hàng chờ thanh toán. Khi tồn kho khả dụng còn **5 sản phẩm trở xuống**, hệ thống hiển thị cảnh báo tồn thấp.
- **Sản phẩm bị quản trị viên gỡ:** Quản trị viên có quyền gỡ sản phẩm vi phạm (hàng cấm, hàng giả/vi phạm sở hữu trí tuệ, nội dung sai lệch, đăng trùng lặp/spam hoặc lý do khác). Người bán xem được lý do nhưng **không thể tự sửa hoặc bật bán lại**. Quản trị viên chỉ có thể khôi phục sản phẩm bị gỡ trong thời hạn **30 ngày** (khi khôi phục sẽ về trạng thái ẩn `HIDDEN`).

## 3. Hoa hồng nền tảng (5%)

- Nền tảng áp dụng mức hoa hồng chung là **5% (500 bps)** đồng nhất cho tất cả 10 ngành hàng và mọi Người bán.
- Tỷ lệ hoa hồng được chụp cố định tại thời điểm Khách hàng tạo đơn (checkout). Nếu về sau tỷ lệ hoa hồng thay đổi, các đơn hàng cũ vẫn tính theo tỷ lệ đã chụp tại thời điểm đặt đơn.
- **Công thức tính trên tổng từng đơn hàng (`G`, làm tròn nửa lên 1 lần theo số nguyên VND):**
  - Hoa hồng nền tảng: `C = floor((G × 500 + 5000) / 10000)`
  - Tiền Người bán nhận: `S = G - C`

## 4. Quyết toán, Ví Người bán & Rút tiền (Mô phỏng)

*(Lưu ý: ví, quyết toán và rút tiền trên hệ thống vận hành ở chế độ mô phỏng tức thời, không chuyển tiền ngân hàng thật)*

- **Số dư chờ (`pending`) và Số dư khả dụng (`available`):**
  - Khi đơn hàng thanh toán thành công, tiền hàng sau dự kiến hoa hồng (`S`) được ghi vào **số dư chờ**. Người bán **không được rút hoặc ứng trước** từ số dư chờ.
  - Khi đơn hàng chuyển sang trạng thái **`CONFIRMED`** (khách xác nhận đã nhận hoặc tự xác nhận sau 7 ngày), tiền mới được giải phóng từ **số dư chờ** sang **số dư khả dụng**.
  - Nếu đơn hàng bị hủy và hoàn tiền thành công trước khi giao, hệ thống trừ lại từ khoản chờ của đúng đơn đó — không bao giờ làm âm số dư khả dụng hoặc tiền đã rút của Người bán.
- **Quy định rút tiền:**
  - Chỉ được rút từ **số dư khả dụng**, không giới hạn số lần rút trong ngày.
  - Ngưỡng rút tối thiểu thông thường là **10.000 VND**.
  - **Ngoại lệ cho tài khoản bị cấm:** Lệnh cấm tài khoản **không đóng băng số dư khả dụng**. Người bán đang ở trạng thái `BANNED` vẫn được phép rút số dư khả dụng; nếu số dư khả dụng dương nhưng **dưới 10.000 VND**, được phép rút **toàn bộ** số dư đó một lần để hoàn tất nghĩa vụ tài chính (không được rút một phần nhỏ hơn số dư khả dụng).
  - Giao dịch rút tiền xử lý tự động và tức thời; Quản trị viên không duyệt, hủy hay đảo ngược giao dịch rút.
