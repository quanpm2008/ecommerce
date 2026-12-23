# 0006 Tích hợp cổng thanh toán VNPay Sandbox trong `payment-service` (giữ `payment-simulator` cho kiểm thử/CI)

Date: 2026-12-23

## Status

Accepted (người dùng xác nhận triển khai ngày 2026-12-23 theo hướng Cách 1 cho mục tiêu đồ án sinh viên không phát sinh tiền thật; triển khai theo [kế hoạch thực hiện](../plans/active/vnpay-sandbox-integration.md)).

## Context

- Theo baseline hiện hành ([payments.md](../requirements/payments.md), [api_specs.md §6.5.1](../requirements/api_specs.md#L2388-L2405), [database.md §8.4](../requirements/database.md)), hệ thống đang dùng `payment-simulator` (`DEMO_PROVIDER`) chạy như một ứng dụng độc lập giao tiếp REST + HMAC-SHA256 webhook với `payment-service`.
- Người dùng có nhu cầu thay thế phần bộ giả lập bằng **VNPay Sandbox chính thức** (`sandbox.vnpayment.vn`, dùng `vnp_TmnCode`, `vnp_HashSecret` và thẻ test NCB do VNPay cấp) cho mục đích **đồ án sinh viên, không phát sinh tiền thật**, nhằm có trải nghiệm thanh toán sát thực tế hơn khi demo/bảo vệ.
- Theo [REQ-ENG-008](../engineering.md#req-eng-008), cần dùng interface ở biên thay thế thật như `PaymentGateway`; theo [REQ-ENG-009](../engineering.md#req-eng-009), không tạo thêm microservice ngoài phạm vi hệ thống hiện hữu khi không cần thiết.
- Tuy nhiên, VNPay Sandbox khác `payment-simulator` ở 4 điểm kỹ thuật lớn:
  1. Tạo link thanh toán là ký URL cục bộ (**HMAC-SHA512**), không gọi HTTP tạo phiên trước và chưa có `vnp_TransactionNo` ở thời điểm tạo link.
  2. Nhận kết quả thanh toán qua **IPN `GET`** từ máy chủ VNPay ở Internet (bắt buộc đường dẫn công khai qua `gateway-service` không dùng Bearer JWT và trả HTTP `200` + JSON `RspCode`) kết hợp đối soát chủ động **`querydr`** (`POST` JSON ký chuỗi `|`).
  3. API hoàn tiền (`vnp_Command=refund`) trả kết quả đồng bộ HTTP, không có webhook hoàn tiền và không có endpoint tra cứu riêng từng `attemptId` (`404 REFUND_ATTEMPT_NOT_FOUND`) như `payment-simulator`.
  4. Không thể chủ động tiêm lỗi (`DROP_AFTER_COMMIT`, `LATE_SUCCESS`, `REFUND_FAIL`) trên VNPay Sandbox để kiểm thử tự động trong CI hoặc `deploy/smoke.sh`.

## Decision

1. **Triển khai VNPay Sandbox Adapter trực tiếp trong `payment-service` sau interface `PaymentGateway`:**
   - Không dựng thêm microservice trung gian mới (tuân thủ [REQ-ENG-008](../engineering.md#req-eng-008) và [REQ-ENG-009](../engineering.md#req-eng-009)).
   - Chọn provider qua cấu hình `payment.provider.type=demo-provider | vnpay` (mặc định giữ `demo-provider` để 100% tương thích ngược với bộ test hiện tại và CI).
   - Bỏ hardcode `"DEMO_PROVIDER"` và `isSimulated = true` trong `payment-service`; lưu giá trị `provider` thực tế trên từng bản ghi `payments` (`DEMO_PROVIDER` hoặc `VNPAY`) để không xung đột dữ liệu lịch sử.

2. **Giữ `payment-simulator` làm fallback cho local offline, CI, smoke test và fault-injection:**
   - Không xóa module `payment-simulator/`; tiếp tục sử dụng cho `deploy/smoke.sh`, `ProviderHttpContractTests`, `deploy/performance-k6.md` và demo các kịch bản lỗi `TIMEOUT`/`LATE_SUCCESS`/`REFUND_FAIL`.
   - Khi chạy môi trường demo/staging với VNPay Sandbox, cấu hình `PAYMENT_PROVIDER_TYPE=vnpay` và không cần public cổng `8089` của simulator.

3. **Giữ nguyên bản chất "giả lập đồ án — không phát sinh tiền thật" (`isSimulated = true` cho Sandbox):**
   - Với VNPay Sandbox (`environment = SANDBOX`), mặc định `payment.vnpay.simulated=true` để UI tiếp tục hiển thị thông điệp môi trường thử nghiệm/không phát sinh tiền thật theo tinh thần `UC-B05.MAIN-02`.
   - Không thay đổi cơ chế rút tiền giả lập của Seller trong `finance-service` (`UC-D05`).

4. **Tách rõ đường Return URL (điều hướng) và IPN/`querydr` (xác nhận nguồn sự thật):**
   - `vnp_ReturnUrl` trỏ về trang chi tiết checkout trên Frontend (`${VNPAY_RETURN_URL_BASE}/{checkoutSessionId}`), chỉ phục vụ điều hướng và poll trạng thái; **tuyệt đối không dùng query params trên trình duyệt để chốt thanh toán**.
   - Mở công khai đúng 1 endpoint mới trên `gateway-service`: `GET /api/v1/payments/webhooks/vnpay/ipn` trong `PublicEndpoints.java` (xác thực bằng chữ ký HMAC-SHA512 `vnp_SecureHash`, kiểm tra `vnp_TmnCode`, `vnp_TxnRef`, `vnp_Amount`).
   - Giữ job đối soát `PaymentCollectionJob` (J2) gọi `querydr` như đường dự phòng khi mất IPN hoặc khi chạy local chưa mở tunnel HTTPS.

5. **Chính sách hoàn tiền (`UC-G02`) an toàn cho VNPay Sandbox (không hoàn trùng):**
   - Ánh xạ `vnp_TransactionType`: `"02"` (hoàn toàn phần) khi `refund.amountVnd == payment.amountVnd`, `"03"` (hoàn một phần) khi `refund.amountVnd < payment.amountVnd` (đơn lẻ trong checkout nhiều Seller).
   - Khi VNPay trả `vnp_ResponseCode = "00"` cho lệnh `refund` (và chữ ký response hợp lệ), ghi nhận `Refund = SUCCESS` và phát Outbox `refund.succeeded` để Finance cập nhật `Settlement = REFUNDED` / giảm pending.
   - Khi VNPay trả mã lỗi từ chối rõ ràng (`95`, `91`, `97`, `99`, `vnp_TransactionStatus = "09"`, ...), ghi `RefundAttempt = FAILED` và tự động retry theo lịch `P-RF-01` (1/5/15 phút, tối đa 3 lần, hết lượt cho Customer mở chu kỳ mới).
   - Khi gọi `refund` bị timeout/mất kết nối HTTP hoặc nhận mã `94` (trùng/đang xử lý) mà không thể xác minh chắc chắn qua `querydr`, **dừng retry tự động và bật cờ `holdForReview` (`MANUAL_REVIEW`)** thay vì gửi lại mù quáng để bảo đảm không hoàn tiền hai lần.

6. **Bảo toàn tuyệt đối các tài liệu nguồn & migration đã chạy:**
   - Không sửa nội dung các migration `V1`–`V10` đã áp dụng của `payment-service`; bổ sung migration mới `V11__vnpay_provider_metadata.sql`.
   - Không sửa 5 file nguồn có SHA-256 manifest trong [coverage.md](../requirements/coverage.md); toàn bộ thiết kế tích hợp VNPay nằm tại [vnpay-integration.md](../requirements/vnpay-integration.md).

## Alternatives Considered

1. **Viết microservice trung gian `vnpay-adapter` thay container `payment-simulator`, giữ nguyên `ProviderHttpGateway`:**
   - Bị loại vì tăng thêm 1 service/container và 1 kho trạng thái ánh xạ ngoài [REQ-ENG-009](../engineering.md#req-eng-009), thêm độ trễ và điểm lỗi (2 bước webhook), trong khi vẫn phải sửa `payment-service` (`isSimulated`, `provider`, `providerTransactionId` null ban đầu, lệch semantics `refund`) và `gateway-service` (mở route IPN).
2. **Xóa hẳn `payment-simulator` và chỉ dùng VNPay Sandbox cho mọi môi trường kể cả CI:**
   - Bị loại vì làm gãy CI/smoke test (`deploy/smoke.sh`, `ProviderHttpContractTests`), phụ thuộc internet/uptime của VNPay Sandbox và mất khả năng kiểm thử tự động các ca `TIMEOUT`, `LATE_SUCCESS`, `REFUND_FAIL`.
3. **Tin luôn query params trên `vnp_ReturnUrl` để chốt thanh toán trên Frontend/Backend:**
   - Bị loại vì vi phạm nguyên tắc bảo mật thanh toán (trình duyệt có thể bị đóng giữa chừng hoặc giả mạo tham số) và trái với nguyên tắc đã chốt tại [api_specs.md §6.5.1](../requirements/api_specs.md#L2390).

## Consequences

Positive:

- Hệ thống có cổng thanh toán VNPay Sandbox thật (trang thanh toán VNPay, thẻ ảo NCB, OTP, IPN HMAC-SHA512, `querydr`, `refund`) mà không phát sinh tiền thật.
- Không phá vỡ kiến trúc 7 service nghiệp vụ, không đổi contract Kafka sang `order-service`, `finance-service`, `cart-service`, `notification-service`.
- Giữ xanh 100% bộ test hiện tại, CI và kịch bản fault-injection nhờ cơ chế chuyển đổi `payment.provider.type`.

Tradeoffs:

- Để nhận IPN trực tiếp từ VNPay Sandbox khi chạy local cần công cụ tunnel HTTPS (như `cloudflared`) hoặc chấp nhận độ trễ kéo kết quả qua `querydr` (J2).
- VNPay yêu cầu tổng tiền đơn hàng tối thiểu 5.000đ và có độ phân giải thời gian theo giây (`yyyyMMddHHmmss` GMT+7), cần xử lý cẩn thận biên `expiresAt` / `LATE_SUCCESS`.
- Tài khoản VNPay Sandbox cần đăng ký thủ công trên `sandbox.vnpayment.vn/devreg` và xác minh quyền gọi API `refund` (đặc biệt hoàn một phần `03`).

## Follow-Up

- Chi tiết kiến trúc, schema DB, hợp đồng VNPay v2.1.0, xử lý lỗi và hướng dẫn cấu hình: [vnpay-integration.md](../requirements/vnpay-integration.md).
- Kế hoạch thực thi, checklist theo từng giai đoạn và chiến lược kiểm chứng: [vnpay-sandbox-integration.md](../plans/active/vnpay-sandbox-integration.md).
- Sau khi người dùng duyệt tài liệu thiết kế + plan này, chuyển `Status` sang `Accepted` và bắt đầu triển khai từ Giai đoạn 1.
