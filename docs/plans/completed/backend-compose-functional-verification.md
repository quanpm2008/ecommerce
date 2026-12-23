# Kiểm thử tích hợp backend qua Docker Compose

Ngày 2026-12-12.

Trạng thái: đã hoàn tất lượt kiểm thử. Lỗi thông báo tự động được ghi nhận trong kết quả.

## Kết quả cần đạt

Xác nhận service nghiệp vụ khởi động và kiểm tra hành vi qua Gateway. Ghi kết quả từng ca, HTTP status, request ID và các biên chưa đủ điều kiện chạy.

## Kịch bản

| Mã | Luồng chính | Ngoại lệ cần kiểm tra |
|---|---|---|
| INF | Docker, Eureka, Gateway, Kafka và hàng đợi checkout | Service downstream không sẵn sàng, đường dẫn nội bộ qua Gateway |
| IDN | Đăng ký và đăng nhập Customer thử, đọc hồ sơ, tạo địa chỉ, refresh/logout | Trùng tài khoản, sai mật khẩu, thiếu quyền hoặc thiếu Origin |
| CAT | Danh mục, tìm kiếm và xem sản phẩm còn bán | Sản phẩm không tồn tại, giới hạn truy vấn |
| CART | Đọc và cập nhật giỏ của Customer thử | Số lượng sai, sản phẩm không hợp lệ, thao tác trên giỏ tài khoản khác |
| CHK | Quote và checkout CART/BUY_NOW, lấy link thanh toán giả lập | Quote sai, gửi lại cùng khóa, phiên chờ hết hạn |
| PAY | Xác nhận ở Simulator, Order ghi PAID, Cart bỏ dòng đã mua | Provider từ chối hoặc chưa thanh toán, gửi lại xác nhận |
| ORD | Seller xử lý và Customer xác nhận đơn thử | Sai chủ, chuyển trạng thái sai, hủy và hoàn nếu đủ điều kiện |
| FIN | Tiền chờ, quyết toán và ví Seller thử | Quyền truy cập, chống lặp, rút tiền chỉ với ví dữ liệu thử |
| NOT | Đọc và đếm thông báo của Customer thử, nhận sự kiện từ checkout | Truy cập chéo và khả năng giao sự kiện Kafka |

## Phạm vi và khôi phục

- Dùng stack cục bộ người dùng đã chạy. Giữ nguyên dữ liệu sẵn có và chỉ thao tác với tài khoản, giỏ, đơn và tài sản thử do lượt này kiểm soát.
- Khôi phục giới hạn kết nối bằng cấu hình Compose cục bộ có thể bỏ. Không đổi endpoint Supabase hoặc sửa quy tắc nghiệp vụ để ép bài test qua.
- Ghi lại dữ liệu thử để nhận diện; không xóa dữ liệu nghiệp vụ hoặc đổi tài khoản quản trị mà chưa có điều kiện phù hợp.

## Tiến độ

- [x] Kiểm tra Docker. Gateway và hạ tầng lên, cả bảy service nghiệp vụ thoát vì Supabase Session Pooler giới hạn 15 kết nối.
- [x] Giảm pool bằng `order-service/target/backend-smoke-compose.yaml`. Identity cần khởi động trước Simulator để lấy hai kết nối cho Flyway.
- [x] Chạy kịch bản trên Supabase với tài khoản và giỏ QA. Lượt đầy đủ ban đầu đạt 43 kiểm tra, hai preview trả 503; ca Refund thiếu tham số bắt buộc nên trả 400.
- [x] Tạo khóa ký quote riêng cho hai cấu hình và xác nhận Order đã nạp khóa khi kiểm thử lại preview.
- [x] Chạy thanh toán, tồn kho, hoàn tiền, quyết toán và rút trên stack riêng `ecommerce-backend-qa` với PostgreSQL local.
- [x] Khôi phục stack `ecommerce` chính, xác nhận readiness và chạy lại hai preview với khóa ký mới.

## Bằng chứng hiện tại

- Gateway trả đúng 404 cho route không có và route nội bộ, 401 khi thiếu Bearer, 403 khi Customer gọi API Admin.
- Identity xác nhận đăng ký, trùng email, sai mật khẩu, địa giới, địa chỉ, làm mới và kết thúc phiên. Địa chỉ có phường không hợp lệ trả 422.
- Product xác nhận danh mục, tìm kiếm, chi tiết, sản phẩm liên quan và fallback AI. Cart xác nhận thêm, đọc, xóa dòng, kiểm tra số lượng và từ chối chỉnh sửa dòng của tài khoản khác.
- Order xác nhận truy vấn đơn của Customer, lỗi khi thiếu khóa idempotency và từ chối preview CART bằng dòng của tài khoản khác. Hai preview hợp lệ trả 503 ở lần chạy trước khi bổ sung khóa ký.
- Finance từ chối Customer gọi tổng hợp Admin. Notification xác nhận đọc danh sách, đếm chưa đọc và từ chối đánh dấu ID không tồn tại.
- `GET /payments/refunds` trả 400 khi thiếu `checkoutSessionId`. Khi truyền ID phiên checkout QA của đúng người mua, API trả kết quả hoàn tiền.
- Log HTTP cục bộ lưu tại `order-service/target/backend-smoke-evidence.log`, có request ID và không chứa Bearer hoặc mật khẩu.
- Khi hai stack chạy đồng thời, Docker Desktop trả HTTP 500 từ Docker API. Gateway và Simulator đều mất phản hồi. Bộ nhớ khả dụng trong WSL còn khoảng 338 MiB và chỉ số áp lực bộ nhớ cao. Cần khôi phục Docker trước khi chạy tiếp. Cấu hình QA đã thêm giới hạn heap và CPU cho JVM để giảm tải khi thử lại.
- Các tài khoản Supabase do lượt này tạo dùng tiền tố `qa-checkout-` và miền `example.test`. Không tạo giao dịch mua hoặc rút tiền trên Supabase. Các ca có chuyển tiền giả lập và thay đổi tồn kho được dành cho PostgreSQL local.
- Sau khi người dùng cho phép, khởi động lại Docker Desktop và xác nhận Engine 28.4.0 phản hồi. Stack QA chạy lần lượt, giới hạn heap và CPU cho JVM, dùng DB, Kafka và ElasticMQ riêng.
- QA xác nhận Admin duyệt Seller, Finance tạo ví, Seller đăng bán và Product gọi Order khởi tạo tồn, quote CART được cấp, khóa người dùng khác bị từ chối, checkout giữ đúng 2 chiếc, phát link và chuyển `PAID` qua webhook. Gửi lại lệnh với cùng khóa và xác nhận Simulator lần hai giữ nguyên checkout và payment.
- Sau `PAID`, Cart đã xóa dòng, Finance ghi 380.000 đồng tiền chờ cho đơn 400.000 đồng. Xác nhận nhận hàng trước khi giao trả 409. Khách hủy đơn thì Refund sang `SUCCESS`, tiền chờ về 0 và tồn trở lại 10.
- Mua ngay khi cổng giả lập trả `FAILED` đóng checkout với `PAYMENT_FAILED` và trả lại tồn. `ExpireCheckoutBrokerTests` chạy lại trên PostgreSQL 16, Kafka và ElasticMQ QA với 2/2 ca pass, bao gồm nhả tồn đến hạn và xử lý lệnh sớm hoặc sai.
- Mua ngay thành công, Seller đóng gói và giao, Customer xác nhận nhận hàng. Finance ghi 190.000 đồng khả dụng, rút giả lập trả 201, gửi lại cùng khóa trả 200 với cùng mã giao dịch và endpoint đối soát trả 200.
- Log QA có 58 kiểm tra đạt và 1 ca lỗi. Notification cho phép đọc inbox nhưng inbox không có thông báo sau thanh toán và xác nhận đơn. Kafka Notification tắt theo cấu hình đang test. Log `order-service/target/backend-qa-evidence.log` và `order-service/target/backend-qa-expiry-evidence.log`.
- Đã dừng các container QA sau thử nghiệm và giữ volume QA để đối chiếu. Stack chính được đưa lên bằng `docker compose -p ecommerce -f compose.yaml -f order-service/target/backend-smoke-compose.yaml up -d --no-build`, với Identity khởi động trước các service nghiệp vụ còn lại. Override cục bộ giới hạn mỗi pool Spring tối đa hai kết nối, riêng Simulator tối đa một kết nối.

## Kết quả sau khôi phục

- Eureka báo cả 7 service nghiệp vụ và Gateway ở trạng thái `UP`. Gateway truy cập được Identity và Product.
- Lượt kiểm tra lại stack Supabase đạt 47/47. Preview CART và BUY_NOW đều trả 200 khi có khóa ký. Refund không có `checkoutSessionId` trả 400, checkout không tồn tại trả 404. Log nằm tại `order-service/target/backend-smoke-restored.log`.
- Luồng thanh toán đầu cuối, hoàn tiền và rút được xác nhận trên QA riêng. Stack Supabase chỉ được dùng cho tài khoản thử, giỏ, báo giá và các truy vấn, nên lượt test không đặt đơn, đổi tồn hoặc đổi số dư trên Supabase.
- Email khôi phục hoặc xác minh Seller, các tích hợp bên ngoài và tải đồng thời nằm ngoài lượt kiểm thử này.
