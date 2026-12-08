# Đặc tả Yêu cầu Phi chức năng (NFR) — Mục tiêu tải 1.000 req/s trên Hạ tầng Tinh gọn

Tài liệu này quy định chi tiết các **Yêu cầu Phi chức năng (Non-Functional Requirements — NFR)** cho nền tảng Thương mại Điện tử Đa Người Bán (7 service nghiệp vụ + API Gateway + Discovery + Message Broker + Object Storage + PostgreSQL), được thiết kế để **chịu tải bền vững 1.000 req/s** trong điều kiện **tài nguyên tính toán và ngân sách hạn chế** (phù hợp gói tài nguyên miễn phí khởi tạo hoặc ngân sách tín dụng Cloud khởi điểm ~200 USD).

---

## 1. Hồ sơ Tải mục tiêu (Workload Profile — 1.000 req/s)

Để đạt **1.000 req/s** mà không gây bùng nổ chi phí CPU/RAM/Database, hệ thống được thiết kế theo phân bổ lưu lượng thực tế của mô hình E-Commerce (Read-heavy):

| Nhóm lưu lượng | Tỉ lệ ước tính | Lưu lượng (req/s) | Endpoint / Luồng đại diện | Service chịu tải chính |
|---|---:|---:|---|---|
| **Đọc công khai & Tìm kiếm** | 70% | **700 req/s** | Tìm kiếm sản phẩm (`P-37`), xem chi tiết SP, danh mục (`P-21e`), trang cửa hàng | Gateway, Product |
| **Đọc xác thực (Authenticated Read)** | 15% | **150 req/s** | Xem giỏ hàng, danh sách đơn, thông báo in-app (`P-22`), ví Seller | Gateway, Cart, Order, Notification, Finance |
| **Ghi nhẹ & Xác thực** | 10% | **100 req/s** | Đăng nhập/Refresh token, thêm/sửa giỏ hàng (`P-10`), cập nhật trạng thái đơn | Identity, Cart, Order |
| **Giao dịch lõi (Write-heavy / Critical)** | 5% | **50 req/s** | Preview/Checkout đa cửa hàng, giữ tồn (`Reservation`), thanh toán/webhook, rút tiền | Order, Payment, Finance |
| **Tổng cộng** | **100%** | **1.000 req/s** | — | Toàn hệ thống |

**Giả định kích thước & đồng thời:**
- Kích thước body request/response trung bình: **≤ 4 KB** (JSON); giới hạn tối đa request body tại Gateway: **1 MB**.
- Tệp media (ảnh/video sản phẩm, avatar, review) **không** đi qua API Gateway hay backend; client upload/tải trực tiếp qua **Object Storage bằng Presigned URL**.
- Với độ trễ trung bình mục tiêu toàn tuyến là `50 ms`, số kết nối đồng thời (concurrency) trung bình theo định luật Little là `1.000 × 0.05 = 50` kết nối active (đỉnh spike dự phòng `200–300` kết nối).

---

## 2. Hiệu năng & Độ trễ (`NFR-PERF`)

### 2.1. Mục tiêu Độ trễ theo Nhóm API (tại tải 1.000 req/s)

| Mã | Nhóm chức năng | p50 | p95 | p99 | Ghi chú ràng buộc |
|---|---|---:|---:|---:|---|
| `NFR-PERF-01` | **Gateway Overhead** | ≤ 5 ms | ≤ 15 ms | ≤ 30 ms | Gateway reactive non-blocking (Netty/WebFlux), không blocking I/O trên event loop |
| `NFR-PERF-02` | **Tìm kiếm & Catalog (`P-11`, `P-37`)** | ≤ 35 ms | ≤ 100 ms | ≤ 200 ms | Phân trang cứng 20 SP/trang; dùng cột chuẩn hóa không dấu + index PostgreSQL |
| `NFR-PERF-03` | **Đọc xác thực (Cart, Order, Notif)** | ≤ 40 ms | ≤ 120 ms | ≤ 250 ms | Kiểm tra JWT chữ ký tại Gateway; truy vấn theo index khóa ngoại nội bộ |
| `NFR-PERF-04` | **Xác thực & Phiên (Login/Refresh)** | ≤ 80 ms | ≤ 200 ms | ≤ 350 ms | Hashing mật khẩu (BCrypt) giới hạn cost hợp lý để tránh bão hòa CPU ở 100 req/s |
| `NFR-PERF-05` | **Checkout & Giữ tồn kho** | ≤ 120 ms | ≤ 300 ms | ≤ 500 ms | Local transaction ngắn; cập nhật có điều kiện trên `Inventory`; gọi ngoài transaction |
| `NFR-PERF-06` | **Payment Webhook & Settlement** | ≤ 100 ms | ≤ 250 ms | ≤ 450 ms | Trả ACK nhanh sau khi lưu Inbox bền vững; xử lý hậu kỳ bất đồng bộ |

### 2.2. Yêu cầu Tối ưu Bắt buộc cho Hạ tầng Tinh gọn

- **`NFR-PERF-07` — Đóng gói Production nhẹ:** Mọi service Java 21 phải build thành executable `.jar` qua **multi-stage container build** (JRE runtime slim). Tuyệt đối không chạy `mvn spring-boot:run` trong môi trường tải vì tốn RAM biên dịch và thời gian khởi động chậm.
- **`NFR-PERF-08` — Tối ưu bộ nhớ JVM & Threading:**
  - Cấu hình giới hạn heap rõ ràng (`-Xms` / `-Xmx` và `-XX:MaxRAMPercentage=75.0`) phù hợp từng service (Product/Gateway ưu tiên hơn Notification/Discovery).
  - Bật **Java 21 Virtual Threads** (`spring.threads.virtual.enabled=true`) cho các service WebMVC để xử lý I/O đồng thời cao với lượng RAM thread stack tối thiểu.
- **`NFR-PERF-09` — Quản lý Connection Pool chặt chẽ:**
  - Tổng số kết nối từ 7 service tới PostgreSQL không vượt quá giới hạn `max_connections` của gói Database tinh gọn (ví dụ: giới hạn `HikariCP maximum-pool-size` từ `5–15` mỗi service tùy mức tải, ưu tiên `Product` và `Order`).
- **`NFR-PERF-10` — Tách luồng Media (`N-08`):**
  - Mọi upload ảnh/video dùng **Presigned URL** trực tiếp tới Object Storage; backend chỉ ký URL và lưu metadata.
  - Bật nén HTTP (`gzip` / `zstd`) tại Gateway cho JSON payload > 1 KB và bật HTTP Keep-Alive giữa Gateway và các downstream services.
- **`NFR-PERF-11` — Cache có chọn lọc (Không vi phạm bảo mật):**
  - Gateway cache **JWKS public key** tại memory để xác thực chữ ký JWT ở tốc độ `1.000 req/s` mà không gọi Identity mỗi request.
  - **Không** cache quyết định phân quyền/trạng thái ban đối với các thao tác ghi nhạy cảm (Checkout, Payment, Rút tiền, Moderation) để giữ đúng quy tắc kiểm tra hiện hành.
  - Có thể áp dụng short-TTL cache (hoặc HTTP `Cache-Control` / ETag) cho dữ liệu danh mục tĩnh (`P-21e`) và địa giới (`P-26`).

---

## 3. Khả năng Mở rộng & Kiểm soát Tài nguyên (`NFR-SCAL`)

| Mã | Yêu cầu | Chỉ tiêu / Quy tắc bắt buộc |
|---|---|---|
| `NFR-SCAL-01` | **Stateless Services** | Toàn bộ 7 service nghiệp vụ và Gateway không lưu session người dùng trong RAM; có thể nhân bản (horizontal scale) bất kỳ service nào mà không cần sticky session. |
| `NFR-SCAL-02` | **Scale chọn lọc theo điểm nóng** | Kiến trúc cho phép scale độc lập `Product` và `Gateway` (chiếm >70% tải) mà không phải nhân bản toàn bộ `Finance`, `Payment` hay `Notification`. |
| `NFR-SCAL-03` | **Bảo vệ quá tải tại Biên (`N-04`)** | Áp dụng Rate Limiting theo IP thật tại Gateway:<br>- Endpoint Auth nhạy cảm: **10 req/phút/IP**.<br>- Route thông thường: có ngưỡng bảo vệ cấu hình được (mặc định **300 req/phút/IP** cho từng client đơn lẻ, đảm bảo tổng tải hợp lệ từ nhiều client vẫn đạt 1.000 req/s).<br>- Vượt ngưỡng trả `429 RATE_LIMITED` kèm header `Retry-After`. |
| `NFR-SCAL-04` | **An toàn khi chạy Multi-Instance** | Các tác vụ nền (Outbox relay, `ExpireCheckout`, dọn dẹp) phải có cơ chế **distributed lease / lock ở tầng Database** (ví dụ bảng lease) để khi chạy ≥ 2 instance không xử lý trùng lặp. |
| `NFR-SCAL-05` | **Kiểm soát chi phí hạ tầng** | Thiết kế ưu tiên chạy gọn trên ít node compute (VM/Container host) + 1 instance PostgreSQL tách schema + 1 broker gọn nhẹ; không đưa thêm thành phần phân tán nặng (Service Mesh, Kubernetes phức tạp, CQRS toàn hệ thống) khi chưa có nhu cầu chứng minh. |

---

## 4. Độ tin cậy, Nhất quán & Chịu lỗi (`NFR-REL`)

| Mã | Yêu cầu | Chỉ tiêu / Quy tắc bắt buộc |
|---|---|---|
| `NFR-REL-01` | **Tính sẵn sàng (Availability)** | Mục tiêu **≥ 99.5%** trong thời gian vận hành; tỉ lệ lỗi hệ thống (`5xx`) **< 0.1%** ở mức tải steady-state 1.000 req/s. |
| `NFR-REL-02` | **Nhất quán cục bộ & Ownership** | Mỗi service sở hữu schema PostgreSQL riêng; không FK, không join, không ghi chéo bảng; không dùng distributed transaction (2PC). |
| `NFR-REL-03` | **Chống bán vượt tồn & Âm ví (`G-11`)** | Mọi thay đổi trạng thái `CheckoutSession`, `Order`, `Payment`, `Refund`, `Settlement`, `Withdrawal` và tồn kho phải dùng **cập nhật có điều kiện** (conditional update / optimistic lock) trong local transaction. |
| `NFR-REL-04` | **Idempotency & Chống lặp (`G-09`)** | Các API tạo checkout, thanh toán, hoàn tiền, rút tiền bắt buộc hỗ trợ Idempotency Key: cùng key + cùng payload → trả kết quả cũ; cùng key + khác payload → `409 Conflict`. |
| `NFR-REL-05` | **Outbox / Inbox & Business Dedupe (`AT-21`)** | Event được ghi vào Outbox cùng transaction nghiệp vụ nguồn; consumer ghi nhận Inbox cùng transaction cập nhật đích và chống trùng theo nghĩa vụ nghiệp vụ (không chỉ dựa vào `eventId`). |
| `NFR-REL-06` | **Timeout & Chống Retry Storm** | Mọi HTTP client nội bộ (OpenFeign/WebClient) phải đặt `connectTimeout` (≤ 2s) và `readTimeout` (≤ 5s). **Cấm retry tự động** với các thao tác không idempotent hoặc khi hệ thống đang quá tải để tránh khuếch đại lưu lượng vượt 1.000 req/s. |
| `NFR-REL-07` | **Cách ly lỗi (Fault Isolation)** | Lỗi ở `Notification` hoặc chậm ở kênh phụ không được làm hỏng luồng đặt hàng (`Order`) hay thanh toán (`Payment`). Timeout gọi cổng thanh toán không được tự động kết luận thất bại — phải đối soát qua truy vấn nguồn chính thức. |
| `NFR-REL-08` | **Chu kỳ thử lại nghiệp vụ** | Hoàn tiền (`P-RF-01`): 1 lần đầu + tối đa 3 retry (1, 5, 15 phút); hết lượt giữ nguyên trạng thái để khách chủ động mở chu kỳ mới. Dọn tệp media mồ côi trên Object Storage sau **24 giờ** (`N-08`). |

---

## 5. Bảo mật & Toàn vẹn Dữ liệu (`NFR-SEC`)

| Mã | Yêu cầu | Chỉ tiêu / Quy tắc bắt buộc |
|---|---|---|
| `NFR-SEC-01` | **Xác thực Token & Quyền (`RS256`)** | Access Token ký bất đối xứng `RS256`; kiểm tra chữ ký, thời hạn, `accountType`, quyền hiện hành và quyền sở hữu tài nguyên (`sub == ownerId`). |
| `NFR-SEC-02` | **Bảo vệ Phiên & Cookie** | Refresh Token lưu trong Cookie `HttpOnly`, `SameSite`, kiểm tra `Origin` chống CSRF. Áp dụng mô hình 1 phiên refresh hiện hành trên `User` (login mới vô hiệu hóa phiên trước). |
| `NFR-SEC-03` | **Chính sách Tài khoản & Ban (`G-14`, `P-18`)** | Không khóa tạm tài khoản khi nhập sai mật khẩu nhiều lần (`P-18`). Tài khoản `BANNED` chỉ được thao tác theo allowlist nghĩa vụ hiện tại; `DISABLED` bị từ chối toàn bộ API bảo vệ. |
| `NFR-SEC-04` | **Bảo mật Nội bộ (Internal API)** | Mọi endpoint `/internal/**` bị chặn tuyệt đối từ bên ngoài tại Gateway; gọi liên service bắt buộc có Service Credential hợp lệ và kiểm tra allowlist caller. |
| `NFR-SEC-05` | **Bảo vệ Bí mật & Log** | Tuyệt đối không ghi log mật khẩu, token, `resetUrl`, presigned URL hoặc secret key. Mọi credential vận hành cấp qua biến môi trường hoặc Secret Store ngoài mã nguồn. |

---

## 6. Khả năng Vận hành, Giám sát & Phục hồi (`NFR-OPS`)

| Mã | Yêu cầu | Chỉ tiêu / Quy tắc bắt buộc |
|---|---|---|
| `NFR-OPS-01` | **Healthcheck & Graceful Shutdown** | Mỗi service cung cấp `/actuator/health` (tách liveness/readiness). Bật `server.shutdown=graceful` (timeout 20–30s) để không làm đứt request đang xử lý khi restart/deploy. |
| `NFR-OPS-02` | **Truy vết Request (`X-Request-Id`)** | Gateway gắn/chuyển tiếp `X-Request-Id` hợp lệ xuyên suốt mọi lời gọi nội bộ và đưa vào MDC log của từng service. |
| `NFR-OPS-03` | **Chỉ số Giám sát tối thiểu** | Thu thập các metrics cốt lõi: RPS theo route, độ trễ p50/p95/p99, tỉ lệ lỗi 4xx/5xx, CPU/RAM container, mức sử dụng HikariCP connection pool, số kết nối DB và độ trễ (lag) của Message Broker. |
| `NFR-OPS-04` | **Bền vững & Phục hồi (`AT-24`)** | Dữ liệu PostgreSQL và Object Storage lưu trên volume/dịch vụ bền vững độc lập với container ứng dụng. Mục tiêu phục hồi sau sự cố container: **RTO ≤ 5 phút**, **RPO = 0** đối với dữ liệu đã commit. |

---

## 7. Tiêu chí Nghiệm thu & Kịch bản Kiểm chứng 1.000 req/s (`NFR-TEST`)

Hệ thống chỉ được kết luận đạt NFR khi vượt qua các bài kiểm thử sau trên môi trường mục tiêu (không dùng mock để thay thế DB/Broker thật):

| Bài kiểm thử | Mô tả kịch bản | Tiêu chí Đạt (Pass Criteria) |
|---|---|---|
| **1. Steady-State Load Test** | Duy trì **1.000 req/s** liên tục trong **15 phút** theo đúng tỉ lệ Workload Mix ở Mục 1 (kèm DB có ≥ 10.000 sản phẩm mẫu). | - Error rate (`5xx`) **< 0.1%**<br>- Product search p95 **≤ 100 ms**<br>- Checkout p95 **≤ 300 ms**<br>- CPU node < 80%, không OOMKill, không tràn DB connection |
| **2. Spike Test** | Tăng đột ngột từ `200 req/s` lên `1.200 req/s` trong `2 phút`, sau đó giảm về `200 req/s`. | - Hệ thống không sập/treo, tự hồi phục độ trễ bình thường trong ≤ 60s sau khi hết spike<br>- Rate limiter trả `429` đúng hợp đồng với client vượt ngưỡng |
| **3. Concurrency & Ledger Test** | `200` luồng đồng thời mua cùng 1 sản phẩm còn `10` tồn kho; `50` luồng đồng thời rút tiền từ 1 ví Seller. | - Tổng số lượng bán thành công **= 10** (`available >= 0`)<br>- Số dư ví **≥ 0**, không có bút toán trùng |
| **4. Fault & Recovery (`AT-21`, `AT-24`)** | Ngắt kết nối Message Broker / Simulator hoặc kill container giữa lúc checkout/refund; phát lặp cùng event với ID khác nhau. | - Không mất ý định giao dịch đã commit<br>- Không thu tiền, hoàn tiền hoặc ghi có ví 2 lần |
