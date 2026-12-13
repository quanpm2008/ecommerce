---
id: 02-tim-kiem-san-pham-danh-gia
title: Chính sách Tìm kiếm, Sản phẩm, Tồn kho hiển thị & Đánh giá
audience: PUBLIC
kind: canonical
updated_at: 2026-12-13
sources:
  - docs/requirements/catalog.md
  - docs/requirements/parameters.md
  - docs/requirements/identity.md
---

# Chính sách Tìm kiếm, Sản phẩm, Tồn kho hiển thị & Đánh giá

## 1. Danh mục ngành hàng trên sàn

Nền tảng hỗ trợ **10 ngành hàng** cơ bản:

1. Thời trang (quần áo, giày dép, túi xách)
2. Điện thoại & Phụ kiện (điện thoại, ốp lưng, sạc)
3. Máy tính & Thiết bị điện tử (laptop, tai nghe, chuột)
4. Nhà cửa & Đời sống (nội thất, đồ gia dụng, trang trí)
5. Sắc đẹp & Chăm sóc cá nhân (mỹ phẩm, skincare, chăm sóc tóc)
6. Sức khỏe (dụng cụ chăm sóc sức khỏe, thiết bị y tế thông thường)
7. Mẹ & Bé (đồ chơi trẻ em, quần áo trẻ em, đồ dùng em bé)
8. Thực phẩm & Đồ uống (đồ ăn đóng gói, bánh kẹo, đồ uống)
9. Sách & Văn phòng phẩm (sách, bút, vở, dụng cụ học tập)
10. Thể thao & Ngoài trời (dụng cụ tập gym, đồ thể thao, cắm trại)

## 2. Quy tắc tìm kiếm & hiển thị kết quả

- **Không phân biệt dấu và chữ hoa/thường:** Khi tìm theo tên sản phẩm hoặc tên cửa hàng, các từ khóa có dấu, không dấu hay viết hoa khác nhau (ví dụ `dien thoai`, `Điện Thoại`, `ĐIỆN THOẠI`) đều trả về cùng kết quả phù hợp; tên hiển thị gốc vẫn giữ nguyên dấu.
- **Lọc và phân trang:** Khách hàng có thể lọc theo ngành hàng, khoảng giá và cửa hàng. Mặc định mỗi trang hiển thị **20 sản phẩm** và sắp xếp theo **mới nhất** (có thể chọn các kiểu sắp xếp khác được API hỗ trợ).
- **Điều kiện sản phẩm được hiển thị công khai:** Chỉ những sản phẩm đang ở trạng thái mở bán từ cửa hàng đã được duyệt và đang hoạt động hợp lệ mới hiển thị trong tìm kiếm công khai. Nếu sản phẩm bị quản trị viên gỡ hoặc cửa hàng bị hạn chế, sản phẩm sẽ không còn xuất hiện trên tìm kiếm công khai.

## 3. Tồn kho hiển thị, Sản phẩm hết hàng & Bán chạy

- **Tồn kho khả dụng:** Số lượng có thể mua được tính bằng tồn kho thực tế trừ đi số lượng đang được giữ chỗ cho các phiên chờ thanh toán. Khi tồn kho khả dụng còn từ **5 sản phẩm trở xuống**, hệ thống hiển thị cảnh báo sắp hết hàng.
- **Sản phẩm hết hàng:** Sản phẩm hết hàng vẫn có thể xuất hiện trên trang xem với nhãn **"Hết hàng"**, nhưng nút **"Mua ngay"** sẽ bị vô hiệu và không thể thanh toán cho tới khi có hàng trở lại. Hệ thống có cung cấp danh sách sản phẩm liên quan hoặc sản phẩm thay thế đang còn hàng.
- **Tiêu chí "Bán chạy":** Chỉ những sản phẩm đạt **trên 500 lượt bán** (tính theo số lượng sản phẩm đã bán, từ 501 trở lên; đúng 500 chưa đạt) mới được tính vào nhóm bán chạy.

## 4. Quy định về Đánh giá sản phẩm

*(Áp dụng khi tính năng Đánh giá được kích hoạt trên giao diện)*

- **Ai được đánh giá:** Chỉ Khách hàng có đơn hàng đã hoàn tất xác nhận nhận hàng (`CONFIRMED`) chứa sản phẩm đó mới được gửi đánh giá, tối đa **1 lần** cho mỗi sản phẩm đã mua và không chỉnh sửa sau khi gửi.
- **Nội dung & Media đánh giá:** Chấm điểm từ **1 đến 5 sao**; nội dung văn bản tối đa **1.000 ký tự**; đính kèm tối đa **5 tệp**, trong đó tối đa **1 video** (nền tảng chỉ quy định giới hạn số lượng tệp, chưa áp hạn mức dung lượng hay thời lượng cố định ở mức đặc tả này).
- **Hiển thị:** Điểm đánh giá trung bình trên thẻ sản phẩm hiển thị kèm **1 chữ số thập phân**; tên người đánh giá được che một phần để bảo vệ quyền riêng tư.
