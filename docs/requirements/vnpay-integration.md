# Tài liệu Cấu trúc & Thiết kế Triển khai Tích hợp VNPay Sandbox (`payment-service`)

Tài liệu này mô tả chi tiết cấu trúc kiến trúc, thay đổi cơ sở dữ liệu, hợp đồng giao tiếp VNPay API v2.1.0, các điểm xử lý đặc thù trong mã nguồn hiện tại và hướng dẫn cấu hình/vận hành khi tích hợp **VNPay Sandbox** (đồ án sinh viên, không phát sinh tiền thật) song song với `payment-simulator`.

- **Quyết định kiến trúc:** [ADR 0006](../decisions/0006-vnpay-sandbox-payment-gateway.md) (`Accepted` — 2026-12-23).
- **Kế hoạch & Checklist triển khai:** [vnpay-sandbox-integration.md](../plans/active/vnpay-sandbox-integration.md).
- **Hồ sơ nghiệp vụ & kỹ thuật liên quan:** [payments.md](payments.md) · [checkout-orders.md](checkout-orders.md) · [engineering.md](../engineering.md) · [payment-simulator/README.md](../../payment-simulator/README.md).
- **Trạng thái hiện trạng:** Backend (`payment-service` `V11` + adapter VNPay + IPN), `gateway-service` public IPN route và Compose/env templates đã triển khai và vượt qua kiểm thử tự động (`payment-service` 63/63, `gateway-service` 307/307); chờ cấu hình credential Sandbox của người dùng để chạy E2E live (Giai đoạn 5) và xác minh Frontend.

---

## 1. Tổng quan Kiến trúc & Ranh giới Thành phần

### 1.1. Nguyên tắc thiết kế
1. **Cô lập sau `PaymentGateway` ([REQ-ENG-008](../engineering.md#req-eng-008)):** Toàn bộ giao thức đặc thù của VNPay (ký HMAC-SHA512, chuyển đổi tiền `× 100`, múi giờ GMT+7, gọi `querydr`/`refund`, nhận IPN) nằm gọn trong `payment-service`.
2. **Chuyển đổi bằng cấu hình, không xóa `payment-simulator`:**
   - `payment.provider.type=demo-provider` (mặc định): dùng `ProviderHttpGateway` + `payment-simulator` cho test tự động, CI (`deploy/smoke.sh`), benchmark (`deploy/performance-k6.md`) và các kịch bản fault-injection.
   - `payment.provider.type=vnpay`: dùng `VnpayPaymentGateway` + `VnpayIpnController` giao tiếp trực tiếp với VNPay Sandbox (`https://sandbox.vnpayment.vn`).
3. **Không thay đổi contract liên service:** `order-service`, `finance-service`, `cart-service`, `notification-service` giữ nguyên luồng `CheckoutCommandRelay` → `POST /internal/v1/payments/checkouts/{checkoutSessionId}/provider-session` và các Kafka event `payment.succeeded`, `payment.failed`, `refund.succeeded`, `refund.failed`.
4. **Browser Return URL không là nguồn xác nhận thu:** Redirect quay về Frontend chỉ để điều hướng và poll trạng thái; kết quả tài chính chỉ chốt từ **IPN có chữ ký hợp lệ** hoặc **`querydr` server-to-server**.

### 1.2. Sơ đồ kiến trúc tổng thể

```mermaid
flowchart LR
    Browser["Khách hàng (Browser / SPA)"]
    GW["gateway-service (:8081)"]
    Order["order-service (:8085)"]
    Pay["payment-service (:8086)"]
    PG[("PostgreSQL<br/>schema: payment_service")]
    Kafka[("Kafka")]
    VNPay["VNPay Sandbox<br/>sandbox.vnpayment.vn"]
    Sim["payment-simulator (:8089)<br/>(profile test/CI)"]

    Browser -->|"1. Pay / Poll checkout (JWT)"| GW
    GW --> Order
    GW --> Pay
    Order -->|"2. POST /internal/v1/payments/checkouts/{id}/provider-session"| Pay
    Pay <-->|"Local TX + Outbox"| PG
    Pay -->|"Outbox relay"| Kafka

    Browser -->|"3. Redirect tới paymentUrl"| VNPay
    VNPay -.->|"4a. Redirect trình duyệt (Return URL)"| Browser
    VNPay -->|"4b. GET /api/v1/payments/webhooks/vnpay/ipn (Public)"| GW
    Pay -->|"5. POST /merchant_webapi/api/transaction<br/>(querydr / refund)"| VNPay

    Pay -.->|"Khi payment.provider.type=demo-provider"| Sim
```

### 1.3. Ranh giới sở hữu theo từng module

| Module | Trách nhiệm khi bật VNPay Sandbox | Phạm vi thay đổi |
|---|---|---|
| `payment-service` | Lưu `Payment`/`Refund`/`RefundAttempt` + metadata VNPay; ký URL `pay`; nhận & verify IPN; chạy job J2 (`querydr`) và J5 (`refund`); phát Outbox event | **Chính**: Migration `V11`, `VnpayProperties`, `VnpaySigner`, `VnpayPaymentGateway`, `VnpayIpnController`, mở rộng `PaymentGateway` & tháo hardcode `"DEMO_PROVIDER"` |
| `gateway-service` | Cho phép máy chủ VNPay gọi công khai `GET /api/v1/payments/webhooks/vnpay/ipn` (không JWT, giữ nguyên query string) | **Nhỏ**: thêm 1 dòng trong [PublicEndpoints.java](../../gateway-service/src/main/java/com/example/gateway_service/security/PublicEndpoints.java) + test trong `JwtTests`/`RoutingTests` |
| `order-service` | Giữ nguyên O1, `CheckoutCommandRelay`, `CheckoutPaymentReadService` (`paymentUrl`, `isSimulated`), `PaymentOutcomeListener` | **Không đổi** ở MVP Sandbox *(chỉ mở rộng nếu sau này cần truyền `clientIp` thật cho Production)* |
| `finance-service` / `cart-service` / `notification-service` | Giữ nguyên consumer Kafka và nghiệp vụ ví/giỏ/thông báo | **Không đổi** |
| `payment-simulator` | Giữ nguyên làm provider cho CI, test tích hợp, benchmark & fault-injection | **Không đổi code**; giữ chạy mặc định ở dev/CI, có thể tắt khi deploy riêng VNPay |
| `ecommerce-frontend` (repo riêng) | Redirect tới `paymentUrl`; đón `vnp_ReturnUrl` về `/checkout/{checkoutSessionId}` và poll trạng thái đơn (không chốt đơn từ query param) | **Nhỏ**: đảm bảo route `/checkout/:checkoutSessionId` bỏ qua query `vnp_*` và tiếp tục poll trạng thái; hiển thị nhãn Sandbox theo `isSimulated` |

---

## 2. Luồng xử lý chi tiết (Sequence Diagrams)

### 2.1. Luồng Thanh toán (`UC-B05`) — Tạo URL, IPN, Return URL và `querydr` dự phòng

```mermaid
sequenceDiagram
    actor User as Khách hàng (SPA)
    participant Order as order-service
    participant Pay as payment-service
    participant GW as gateway-service
    participant VNP as VNPay Sandbox

    User->>Order: POST /api/v1/orders/checkout/pay (Idempotency-Key + quoteToken)
    Order->>Order: TX O1: giữ tồn, tạo CheckoutSession(AWAITING_PAYMENT), N Order, CheckoutCommand
    Order-->>User: 202 / 200 CheckoutResponse (chờ paymentUrl hoặc đã có)

    Order->>Pay: POST /internal/v1/payments/checkouts/{checkoutId}/provider-session
    Pay->>Pay: TX: lưu Payment(PENDING, provider=VNPAY, provider_order_ref, provider_create_date)
    Pay->>Pay: VnpayPaymentGateway.createPayment(): dựng URL + ký HMAC-SHA512 (local, không gọi HTTP)
    Pay->>Pay: TX: lưu payment_url (provider_transaction_id vẫn NULL)
    Pay-->>Order: CollectionView(paymentUrl, isSimulated=true)

    User->>Order: GET /api/v1/orders/checkout-sessions/{checkoutId}
    Order-->>User: CheckoutResponse(paymentUrl = https://sandbox.vnpayment.vn/paymentv2/vpcpay.html?...)
    User->>VNP: Mở paymentUrl, nhập thẻ test NCB + OTP 123456

    par Đường Return URL (chỉ điều hướng)
        VNP-->>User: 302 Redirect -> {VNPAY_RETURN_URL_BASE}/{checkoutId}?vnp_...
        User->>Order: Poll GET /api/v1/orders/checkout-sessions/{checkoutId}
    and Đường IPN (nguồn sự thật chính)
        VNP->>GW: GET /api/v1/payments/webhooks/vnpay/ipn?vnp_...
        GW->>Pay: Forward không cần JWT, giữ nguyên query string
        Pay->>Pay: Verify HMAC-SHA512, vnp_TmnCode, vnp_TxnRef, vnp_Amount == amountVnd*100
        Pay->>Pay: TX: ghi provider_webhook_inbox, cập nhật Payment(SUCCESS/FAILED, vnp_TransactionNo) + Outbox
        Pay-->>VNP: HTTP 200 {"RspCode":"00","Message":"Confirm Success"}
    and Đường J2 đối soát dự phòng (nếu mất IPN / chạy local không tunnel)
        Pay->>VNP: POST /merchant_webapi/api/transaction (vnp_Command=querydr)
        VNP-->>Pay: JSON kết quả + vnp_SecureHash (ký chuỗi |)
        Pay->>Pay: Verify chữ ký, áp dụng observation nếu terminal
    end
```

### 2.2. Luồng Hoàn tiền (`UC-G02`) — `ORDER` và `FULL_CHECKOUT`

```mermaid
sequenceDiagram
    participant Kafka as Kafka (order.cancelled / checkout.closed)
    participant Pay as payment-service (J5 FullCheckoutRefundService)
    participant VNP as VNPay Sandbox (/merchant_webapi/api/transaction)
    participant Fin as finance-service

    Kafka->>Pay: order.cancelled hoặc checkout.closed (khi Payment đã SUCCESS)
    Pay->>Pay: TX: tạo Refund(PENDING, scope=ORDER|FULL_CHECKOUT) + payment_refund_work
    Pay->>Pay: J5 claim lease + tạo RefundAttempt(PENDING, provider_request_id)
    Pay->>VNP: POST vnp_Command=refund (vnp_TransactionType=02|03, vnp_Amount=amountVnd*100, ký chuỗi |)

    alt vnp_ResponseCode == "00" (và chữ ký response hợp lệ)
        Pay->>Pay: TX: RefundAttempt(SUCCESS) + Refund(SUCCESS) + Outbox(refund.succeeded)
        Pay->>Fin: Kafka refund.succeeded -> Settlement REFUNDED, giảm pending
    else Lỗi từ chối rõ ràng (95, 91, 97, 99, vnp_TransactionStatus=09)
        Pay->>Pay: TX: RefundAttempt(FAILED) + Refund(FAILED) + hẹn retry 1/5/15 phút (P-RF-01)
        Note over Pay: Hết 3 lần retry -> customer_retry_required=true, chờ Customer mở chu kỳ mới
    else Timeout / mất kết nối HTTP / mã 94 (trùng hoặc đang xử lý)
        Pay->>VNP: (Tùy chọn đối chiếu) POST querydr trên vnp_TxnRef gốc
        Pay->>Pay: Nếu không khẳng định chắc chắn -> holdForReview (MANUAL_REVIEW), DỪNG retry tự động để tránh hoàn trùng
    end
```

---

## 3. Thiết kế Cơ sở Dữ liệu (Flyway Migration `V11`)

Tuân thủ [engineering.md](../engineering.md#L83): **tuyệt đối không chỉnh sửa các migration `V1`–`V10` đã áp dụng** trong `payment-service/src/main/resources/db/migration/`. Tạo mới:

### `V11__vnpay_provider_metadata.sql`

```sql
-- Metadata đặc thù để ánh xạ và đối soát với cổng thanh toán ngoài (VNPay v2.1.0)
ALTER TABLE payments
    ADD COLUMN provider_order_ref VARCHAR(100),
    ADD COLUMN provider_create_date VARCHAR(14);

CREATE UNIQUE INDEX uq_payments_provider_order_ref
    ON payments (provider, provider_order_ref)
    WHERE provider_order_ref IS NOT NULL;

ALTER TABLE payment_refund_attempts
    ADD COLUMN provider_request_id VARCHAR(64),
    ADD COLUMN provider_create_date VARCHAR(14);

CREATE UNIQUE INDEX uq_refund_attempt_provider_request_id
    ON payment_refund_attempts (provider_request_id)
    WHERE provider_request_id IS NOT NULL;
```

**Giải thích vai trò từng cột:**
- `payments.provider_order_ref`: Lưu `vnp_TxnRef` duy nhất cho từng `Payment` (khuyến nghị lấy 32 ký tự hex từ `payment_id` bỏ dấu `-`, chỉ chứa `[0-9a-f]`, thỏa mãn yêu cầu alphanumeric của VNPay và ánh xạ 1–1 bền vững). Dùng để tra cứu `Payment` khi IPN trả về `vnp_TxnRef` và khi gọi `querydr`/`refund`.
- `payments.provider_create_date`: Lưu chính xác chuỗi `vnp_CreateDate` (`yyyyMMddHHmmss` theo múi giờ `Asia/Ho_Chi_Minh` GMT+7) tại lúc ký URL `pay`. VNPay **bắt buộc** truyền lại đúng chuỗi này trong trường `vnp_TransactionDate` của cả `querydr` lẫn `refund`.
- `payments.provider_transaction_id`: **Giữ nguyên cột hiện có**, để `NULL` lúc tạo link VNPay và chỉ gán `vnp_TransactionNo` khi nhận kết quả terminal từ IPN hoặc `querydr` (khớp partial unique index `uq_payments_provider_transaction_id WHERE provider_transaction_id IS NOT NULL` tại [V1__init_payment_schema.sql](../../payment-service/src/main/resources/db/migration/V1__init_payment_schema.sql#L30-L32)).
- `payment_refund_attempts.provider_request_id` & `provider_create_date`: Lưu `vnp_RequestId` (32 ký tự hex từ `attempt_id` bỏ `-`) và `vnp_CreateDate` (GMT+7) của từng lần gửi hoàn tiền để phục vụ tra cứu/đối soát lịch sử.
- Tương thích ngược: Toàn bộ các cột mới đều `NULLABLE` nên không ảnh hưởng các bản ghi `DEMO_PROVIDER` hiện có và không phá các test `V1`–`V10`.

---

## 4. Hợp đồng Kỹ thuật VNPay API v2.1.0

### 4.1. Cấu hình & Endpoints Sandbox
| Tham số | Giá trị Sandbox mặc định | Ghi chú |
|---|---|---|
| `payment.provider.type` | `demo-provider` (mặc định) / `vnpay` | Bật `VnpayPaymentGateway` khi đặt `vnpay` |
| `payment.vnpay.tmn-code` | *(Từ email đăng ký Sandbox)* | `vnp_TmnCode` (8 ký tự), bắt buộc khi `type=vnpay` |
| `payment.vnpay.hash-secret` | *(Từ email đăng ký Sandbox)* | `vnp_HashSecret`, tuyệt đối không commit hay log |
| `payment.vnpay.pay-url` | `https://sandbox.vnpayment.vn/paymentv2/vpcpay.html` | URL chuyển hướng trình duyệt |
| `payment.vnpay.api-url` | `https://sandbox.vnpayment.vn/merchant_webapi/api/transaction` | Endpoint POST JSON cho `querydr` và `refund` |
| `payment.vnpay.return-url-base` | `http://localhost:5173/checkout` (dev) / `${PUBLIC_APP_ORIGIN}/checkout` (prod) | Tự nối `/{checkoutSessionId}` thành `vnp_ReturnUrl` |
| `payment.vnpay.version` | `2.1.0` | `vnp_Version` |
| `payment.vnpay.order-type` | `other` | `vnp_OrderType` |
| `payment.vnpay.locale` | `vn` | `vnp_Locale` (`vn` / `en`) |
| `payment.vnpay.default-ip` | `127.0.0.1` | IPv4 dùng cho `vnp_IpAddr` khi tạo link bất đồng bộ và gọi API server-to-server |
| `payment.vnpay.timeout` | `10s` | Timeout connect + read cho `querydr` / `refund` (VNPay Sandbox thường chậm hơn loopback simulator) |
| `payment.vnpay.simulated` | `true` | Trả `isSimulated = true` cho mục tiêu đồ án Sandbox |

### 4.2. Hai công thức ký HMAC-SHA512 của VNPay v2.1.0 (Điểm hay sai nhất)

#### A. Công thức Query String — dùng cho `pay` (tạo URL) và `IPN` (xác thực callback)
1. Loại bỏ `vnp_SecureHash`, `vnp_SecureHashType` và các tham số có giá trị `null` hoặc rỗng.
2. Sắp xếp tên tham số tăng dần theo bảng mã ASCII (`TreeMap<String, String>`).
3. Với mỗi cặp `(k, v)` nối thành `k=URLEncoder.encode(v, StandardCharsets.US_ASCII)` phân tách bằng `&` (giữ đúng quy chuẩn Java sample chính thức của VNPay v2.1.0: `US_ASCII` / `UTF-8` encode value và khoảng trắng thành `+`, áp dụng giống nhau cho cả `hashData` và `query`).
4. Tính `HmacSHA512(hashSecret, hashData)` → chuỗi hex 128 ký tự (lowercase).
5. Khi verify IPN: tính lại chữ ký từ query params nhận được (lưu ý dùng raw query params đã decode 1 lần đúng chuẩn `HttpServletRequest` / hoặc parse từ `request.getQueryString()` để tránh double-decode), sau đó so sánh hằng thời gian bằng `MessageDigest.isEqual` (sau khi chuẩn hóa về chữ thường).

#### B. Công thức Pipe `|` — dùng cho `querydr` và `refund` (`POST` JSON)
**Không** sort theo alphabet và **không** URL-encode; nối chính xác theo thứ tự cố định bằng ký tự `|`:
- **Request `querydr`:**
  ```text
  vnp_RequestId|vnp_Version|vnp_Command|vnp_TmnCode|vnp_TxnRef|vnp_TransactionDate|vnp_CreateDate|vnp_IpAddr|vnp_OrderInfo
  ```
- **Response `querydr` (verify trước khi tin kết quả):**
  ```text
  vnp_ResponseId|vnp_Command|vnp_ResponseCode|vnp_Message|vnp_TmnCode|vnp_TxnRef|vnp_Amount|vnp_BankCode|vnp_PayDate|vnp_TransactionNo|vnp_TransactionType|vnp_TransactionStatus|vnp_OrderInfo|vnp_PromotionCode|vnp_PromotionAmount
  ```
  *(Các trường tùy chọn như `vnp_PromotionCode`, `vnp_PromotionAmount`, `vnp_BankCode`, `vnp_PayDate` nếu vắng/null thì thay bằng chuỗi rỗng `""` theo đặc tả VNPay v2.1.0; cần kiểm thử thực tế với response Sandbox thật và khóa bằng unit test fixture).*
- **Request `refund`:**
  ```text
  vnp_RequestId|vnp_Version|vnp_Command|vnp_TmnCode|vnp_TransactionType|vnp_TxnRef|vnp_Amount|vnp_TransactionNo|vnp_TransactionDate|vnp_CreateBy|vnp_CreateDate|vnp_IpAddr|vnp_OrderInfo
  ```
- **Response `refund` (verify trước khi tin kết quả):**
  ```text
  vnp_ResponseId|vnp_Command|vnp_ResponseCode|vnp_Message|vnp_TmnCode|vnp_TxnRef|vnp_Amount|vnp_TransactionNo|vnp_TransactionType|vnp_TransactionStatus|vnp_OrderInfo
  ```

### 4.3. Chi tiết từng thao tác & Bảng ánh xạ mã lỗi

#### 1) Tạo link thanh toán (`createPayment`)
- Tham số bắt buộc: `vnp_Version=2.1.0`, `vnp_Command=pay`, `vnp_TmnCode`, `vnp_Amount=Math.multiplyExact(amountVnd, 100L)`, `vnp_CurrCode=VND`, `vnp_TxnRef=providerOrderRef`, `vnp_OrderInfo="Thanh toan phien " + checkoutSessionId` *(ASCII không dấu để tránh lệch encoding trên một số trình duyệt/gateway)*, `vnp_OrderType`, `vnp_Locale`, `vnp_ReturnUrl=returnUrlBase + "/" + checkoutSessionId`, `vnp_IpAddr`, `vnp_CreateDate` (GMT+7), `vnp_ExpireDate` (GMT+7 từ `expiresAt`), `vnp_SecureHash`.
- Kiểm tra ràng buộc tối thiểu: nếu `amountVnd < 5000` (hoặc `>= 1_000_000_000L` theo hạn mức Sandbox), ném ngoại lệ cấu hình/validation rõ ràng thay vì tạo link chết.
- Kết quả trả về `CreatePaymentResponse(providerTransactionId = null, status = PENDING, expiresAt = request.expiresAt(), paymentUrl = signedUrl)`.

#### 2) Nhận IPN (`GET /api/v1/payments/webhooks/vnpay/ipn`)
Luôn trả **HTTP `200 OK`** với `Content-Type: application/json` theo bảng mã chuẩn VNPay:

| Điều kiện kiểm tra (theo đúng thứ tự) | Xử lý nội bộ | Response JSON trả VNPay |
|---|---|---|
| Sai hoặc thiếu `vnp_SecureHash`, hoặc `vnp_TmnCode` không khớp | Từ chối, không ghi DB | `{"RspCode":"97","Message":"Invalid Checksum"}` |
| Không tìm thấy `Payment` theo `vnp_TxnRef` (`provider_order_ref`) | Không ghi DB | `{"RspCode":"01","Message":"Order not Found"}` |
| `vnp_Amount` không hợp lệ hoặc `!= payment.amountVnd * 100` | Từ chối, không ghi DB | `{"RspCode":"04","Message":"Invalid Amount"}` |
| `Payment` đã terminal (`SUCCESS` hoặc `FAILED`) trước đó | Nếu trùng kết quả → idempotent; nếu mâu thuẫn (`FAILED` vs `SUCCESS`) → log cảnh báo/conflict | `{"RspCode":"02","Message":"Order already confirmed"}` |
| `vnp_ResponseCode == "00"` **và** `vnp_TransactionStatus == "00"` | Áp dụng `GatewayStatus.SUCCESS`, lưu `vnp_TransactionNo`, `completedAt` (parse `vnp_PayDate` GMT+7 → UTC; fallback `clock.instant()`), ghi inbox + Outbox (`payment.succeeded` hoặc tạo `FULL_CHECKOUT` refund nếu checkout đã đóng) | `{"RspCode":"00","Message":"Confirm Success"}` |
| `vnp_ResponseCode != "00"` hoặc `vnp_TransactionStatus` thuộc nhóm lỗi (`02`, `04`, `07`, `09`...) | Áp dụng `GatewayStatus.FAILED`, `errorCode = "VNPAY_" + vnp_ResponseCode` (gắn `vnp_TransactionNo` nếu khác `"0"` và không rỗng; nếu VNPay trả `"0"` khi khách hủy trước khi qua bank thì sinh mã tham chiếu ổn định hoặc cho phép `null` — xem mục 5.1) | `{"RspCode":"00","Message":"Confirm Success"}` |
| Lỗi DB / tạm thời không lưu được giao dịch | Rollback transaction để VNPay tự retry IPN | `{"RspCode":"99","Message":"Unknown error"}` |

- **Khóa chống trùng `provider_webhook_inbox`**:
  - `provider = "VNPAY"`
  - `event_id = "ipn:" + vnpTxnRef + ":" + vnpTransactionNo + ":" + vnpResponseCode + ":" + vnpTransactionStatus`
  - `payload_digest = SHA-256` trên chuỗi query params đã chuẩn hóa theo thứ tự key.

#### 3) Tra cứu trạng thái (`queryPayment` → `vnp_Command=querydr`)
| Phản hồi VNPay | Ánh xạ `GatewayStatus` | Ghi chú |
|---|---|---|
| `vnp_ResponseCode = "91"` (Không tìm thấy GD) | **`PENDING`** | Khách mới mở link hoặc chưa bấm thanh toán trên VNPay → **không** đánh `FAILED` và **không** gọi lại `createPayment` |
| `vnp_ResponseCode = "00"` & `vnp_TransactionStatus = "00"` | **`SUCCESS`** | Lấy `vnp_TransactionNo`, `vnp_Amount / 100`, `vnp_PayDate` (GMT+7 → UTC) |
| `vnp_ResponseCode = "00"` & `vnp_TransactionStatus = "01"` | **`PENDING`** | Giao dịch đang xử lý |
| `vnp_ResponseCode = "00"` & `vnp_TransactionStatus ∈ {"02","04","07"}` | **`FAILED`** | `errorCode = "VNPAY_STATUS_" + vnp_TransactionStatus` |
| Lỗi HTTP, timeout, sai `vnp_SecureHash`, `vnp_ResponseCode ∈ {"94","99",...}` | Ném `UncertainResultException` | Giữ `PENDING`, để J2 thử lại ở chu kỳ sau |

#### 4) Hoàn tiền (`createRefund` → `vnp_Command=refund`)
- `vnp_TransactionType`:
  - `"02"` (hoàn toàn phần): `scope == FULL_CHECKOUT` hoặc `refund.amountVnd == payment.amountVnd`.
  - `"03"` (hoàn một phần): `scope == ORDER` và `refund.amountVnd < payment.amountVnd`.
- `vnp_CreateBy`: `"system"` (hoặc `"customer:" + customerId` khi khách bấm mở chu kỳ mới).
- `vnp_TransactionNo`: truyền `payment.providerTransactionId` (lấy từ lúc thanh toán thành công).
- `vnp_TransactionDate`: truyền `payment.providerCreateDate` (thời điểm tạo giao dịch gốc).
- Ánh xạ kết quả:
  - `vnp_ResponseCode = "00"` (và `vnp_TransactionStatus` không phải `"09"`): → **`SUCCESS`**, `providerRefundId = vnp_TransactionNo` (nếu rỗng/`"0"` dùng `vnp_ResponseId` hoặc `"vnpay-refund-" + vnp_RequestId`).
  - `vnp_ResponseCode ∈ {"91", "95", "97", "99", "02", "03", "04"}` hoặc `vnp_TransactionStatus = "09"`: → **`FAILED`** rõ ràng, `errorCode = "VNPAY_REFUND_" + code`, `providerRefundId = "vnpay-fail-" + attemptId` (đảm bảo thỏa constraint `ck_refund_attempt_completed` ở [V5__refund_attempt_and_delivery.sql](../../payment-service/src/main/resources/db/migration/V5__refund_attempt_and_delivery.sql#L21-L25) yêu cầu `provider_refund_id IS NOT NULL` khi `FAILED`).
  - `vnp_ResponseCode = "94"` (trùng yêu cầu / đang xử lý) hoặc timeout/lỗi mạng/sai chữ ký response: → ném `UncertainResultException` để `FullCheckoutRefundService` chuyển sang `holdForReview` (`MANUAL_REVIEW`) thay vì gửi lại mù quáng.

---

## 5. Cấu trúc Mã nguồn & Danh sách File cần Tạo / Chỉnh sửa

### 5.1. Các "cạm bẫy" trong code hiện tại phải xử lý đồng bộ
1. **Hardcode `"DEMO_PROVIDER"` và `isSimulated = true`:**
   - [PaymentCollectionService.java](../../payment-service/src/main/java/com/example/payment_service/service/PaymentCollectionService.java#L95-L96), dòng 304
   - [PaymentOutcomeService.java](../../payment-service/src/main/java/com/example/payment_service/service/PaymentOutcomeService.java#L31), dòng 72, 79, 186
   - [FullCheckoutRefundService.java](../../payment-service/src/main/java/com/example/payment_service/service/FullCheckoutRefundService.java#L253)
   - [PaymentReadService.java](../../payment-service/src/main/java/com/example/payment_service/service/PaymentReadService.java#L131), dòng 148
   - [RefundReadService.java](../../payment-service/src/main/java/com/example/payment_service/service/RefundReadService.java#L42)
2. **`providerTransactionId` bằng `null` khi vừa tạo URL & khi khách hủy sớm (`vnp_TransactionNo = "0"`):**
   - Trong [PaymentCollectionService.java](../../payment-service/src/main/java/com/example/payment_service/service/PaymentCollectionService.java#L244-L246) & `matchesRef`: cần cho phép `createPayment` lưu `paymentUrl` khi `providerTransactionId == null`.
   - Khi khách bấm "Hủy thanh toán" trên cổng VNPay trước khi ngân hàng tạo mã giao dịch, VNPay có thể trả `vnp_TransactionNo = "0"` (giá trị trùng nhau giữa nhiều đơn hủy!). Do cột `payments.provider_transaction_id` có `UNIQUE INDEX` ([V1__init_payment_schema.sql](../../payment-service/src/main/resources/db/migration/V1__init_payment_schema.sql#L30-L32)), **tuyệt đối không lưu `"0"` trực tiếp vào `provider_transaction_id`**: chuẩn hóa `"0"` / blank về `null` (hoặc chỉ gán `providerTransactionId` khi khác `"0"`, và cập nhật kiểm tra `matches`/`applyTerminal` chấp nhận `providerTransactionId == null` đối với trạng thái `FAILED`).
3. **Biên thời gian `completedAt >= payment.getExpiresAt()` (`LATE_SUCCESS` thật):**
   - [PaymentCollectionService.java](../../payment-service/src/main/java/com/example/payment_service/service/PaymentCollectionService.java#L257-L258) và [PaymentOutcomeService.java](../../payment-service/src/main/java/com/example/payment_service/service/PaymentOutcomeService.java#L192) hiện từ chối `SUCCESS` nếu `!completedAt.isBefore(expiresAt)`.
   - Với VNPay, `vnp_PayDate` có độ phân giải giây và phía ngân hàng có thể chốt chậm vài giây sau `expiresAt`. Cần điều chỉnh:
     - Với `DEMO_PROVIDER`: giữ nguyên hành vi chặt để mọi test `PaymentCollectionPostgresTests` / `PaymentWebhookPostgresTests` không đổi.
     - Với `VNPAY`: nếu `status == SUCCESS` và checkout đã đóng (`guard.isClosed()`) hoặc `completedAt >= expiresAt` sau khi phiên quá hạn → vẫn ghi nhận `SUCCESS` và tạo `FULL_CHECKOUT` refund (nếu `guard.isClosed()`), không ném `OutcomeConflict` làm rơi tiền thật/Sandbox của khách.
4. **Chu kỳ poll `PaymentCollectionJob` (J2) với VNPay:**
   - Hiện `RETRY_SECONDS = {5, 15, 30, 60}` ở [PaymentCollectionService.java](../../payment-service/src/main/java/com/example/payment_service/service/PaymentCollectionService.java#L38). Với VNPay, khách thường mất 30–120 giây để nhập thẻ + OTP; nên cho cấu hình delay ban đầu / backoff riêng cho `vnpay` (ví dụ `30s, 60s, 120s`) để không spam `querydr` và tránh bị VNPay rate-limit.
5. **Chế độ đối soát Refund khi provider không hỗ trợ `GET /attempts/{id}`:**
   - Ở [FullCheckoutRefundService.java](../../payment-service/src/main/java/com/example/payment_service/service/FullCheckoutRefundService.java#L117-L152):
     - Nếu `gateway.supportsAttemptQuery()` là `true` (`DEMO_PROVIDER`): giữ nguyên flow `QUERY` / `VERIFY_FAILURE`.
     - Nếu `false` (`VNPAY`):
       - Khi `latest` đang `PENDING` (chứng tỏ lần `POST` trước bị crash/timeout/mã `94` chưa có kết quả dứt khoát): gọi `work.holdForReview(refundId, latest.getAttemptId(), now)` thay vì gửi lại `POST` mù quáng.
       - Khi `latest` là `FAILED` rõ ràng (đã đủ thời gian chờ `1/5/15 phút` theo `P-RF-01` hoặc Customer vừa mở chu kỳ mới): tạo trực tiếp `RefundAttempt` mới và gửi `POST` `createRefund` (không cần bước `VERIFY_FAILURE` gọi `GET /attempts/{id}`).

### 5.2. Cây thư mục các file tạo mới & chỉnh sửa

```text
payment-service/
├── src/main/java/com/example/payment_service/
│   ├── client/
│   │   ├── PaymentGateway.java                 [SỬA] thêm providerName(), isSimulated(), supportsAttemptQuery(), queryPayment(PaymentQueryRequest)
│   │   ├── ProviderContracts.java              [SỬA] mở rộng CreatePaymentRequest, PaymentQueryRequest, CreateRefundRequest
│   │   ├── ProviderHttpGateway.java            [SỬA] implement các method mới của PaymentGateway (giữ nguyên hành vi DEMO_PROVIDER)
│   │   └── vnpay/
│   │       ├── VnpayProperties.java            [MỚI] @ConfigurationProperties("payment.vnpay") + validation khi type=vnpay
│   │       ├── VnpaySigner.java                [MỚI] HMAC-SHA512 query-string & pipe |, constant-time verify
│   │       └── VnpayPaymentGateway.java        [MỚI] implement PaymentGateway (pay URL, querydr, refund)
│   ├── config/
│   │   └── ProviderHttpConfiguration.java      [SỬA] chọn bean PaymentGateway theo payment.provider.type=demo-provider|vnpay
│   ├── controller/
│   │   └── VnpayIpnController.java             [MỚI] GET /api/v1/payments/webhooks/vnpay/ipn (trả HTTP 200 JSON RspCode)
│   ├── entity/
│   │   ├── Payment.java                        [SỬA] thêm providerOrderRef, providerCreateDate
│   │   └── RefundAttempt.java                  [SỬA] thêm providerRequestId, providerCreateDate
│   ├── repository/
│   │   └── PaymentRepository.java              [SỬA] thêm findByProviderOrderRef, findCheckoutIdByProviderOrderRef
│   └── service/
│       ├── PaymentCollectionService.java       [SỬA] dùng provider/isSimulated động, lưu providerOrderRef/CreateDate, hỗ trợ providerTransactionId null
│       ├── PaymentOutcomeService.java          [SỬA] bỏ hardcode DEMO_PROVIDER, hỗ trợ IPN VNPay & FAILED không có providerTransactionId
│       ├── FullCheckoutRefundService.java      [SỬA] bỏ hardcode DEMO_PROVIDER, nhánh supportsAttemptQuery()=false -> holdForReview khi uncertain
│       ├── PaymentReadService.java             [SỬA] tính isSimulated theo provider/config
│       └── RefundReadService.java              [SỬA] tính isSimulated theo provider/config
├── src/main/resources/
│   ├── application.properties                  [SỬA] khai báo default payment.provider.type=demo-provider & payment.vnpay.*
│   └── db/migration/
│       └── V11__vnpay_provider_metadata.sql    [MỚI] thêm cột & partial unique index
└── src/test/java/com/example/payment_service/
    ├── VnpaySignerTests.java                   [MỚI] unit test HMAC-SHA512 pay/IPN/querydr/refund + constant-time verify
    ├── VnpayGatewayContractTests.java          [MỚI] mock HTTP server VNPay: createPayment, querydr (00/01/02/91), refund (00/02/03/94/95)
    └── VnpayFlowPostgresTests.java             [MỚI] Testcontainers Postgres + IPN (00/01/02/04/97/99), replay, LATE_SUCCESS->FULL_CHECKOUT, refund retry & holdForReview

gateway-service/
├── src/main/java/com/example/gateway_service/security/
│   └── PublicEndpoints.java                    [SỬA] thêm get("/api/v1/payments/webhooks/vnpay/ipn")
└── src/test/java/com/example/gateway_service/
    ├── security/JwtTests.java                  [SỬA] test public GET IPN & từ chối POST IPN / path payment khác khi thiếu JWT
    └── routing/RoutingTests.java               [SỬA] test giữ nguyên query string khi forward IPN tới payment-service

compose.yaml, compose.prod.yaml, .env.example, .env.prod.example  [SỬA] thêm env PAYMENT_PROVIDER_TYPE & VNPAY_* (giữ default demo-provider)
```

---

## 6. Cấu hình Môi trường, Vận hành & Kiểm thử Sandbox

### 6.1. Biến môi trường mới (`.env` / `compose.yaml` / `compose.prod.yaml`)

| Biến môi trường | Mặc định (Dev/CI) | Giá trị khi chạy VNPay Sandbox |
|---|---|---|
| `PAYMENT_PROVIDER_TYPE` | `demo-provider` | `vnpay` |
| `PAYMENT_PROVIDER_ENVIRONMENT` | `DEV` | `SANDBOX` |
| `VNPAY_TMN_CODE` | *(trống)* | Mã `vnp_TmnCode` VNPay gửi qua email |
| `VNPAY_HASH_SECRET` | *(trống)* | Chuỗi `vnp_HashSecret` VNPay gửi qua email *(bí mật, không commit)* |
| `VNPAY_PAY_URL` | `https://sandbox.vnpayment.vn/paymentv2/vpcpay.html` | Giữ mặc định Sandbox |
| `VNPAY_API_URL` | `https://sandbox.vnpayment.vn/merchant_webapi/api/transaction` | Giữ mặc định Sandbox |
| `VNPAY_RETURN_URL_BASE` | `http://localhost:5173/checkout` | `${PUBLIC_APP_ORIGIN}/checkout` (trên staging/prod) |
| `VNPAY_DEFAULT_IP` | `127.0.0.1` | IPv4 server hoặc `127.0.0.1` |
| `VNPAY_SIMULATED` | `true` | `true` (đồ án sinh viên không phát sinh tiền thật) |

### 6.2. Tác động CI/CD & Deploy
- [deploy/ci-env.sh](../../deploy/ci-env.sh) và [deploy/smoke.sh](../../deploy/smoke.sh): Vì `PAYMENT_PROVIDER_TYPE` mặc định là `demo-provider`, toàn bộ CI (`ci.yml`, `build.yml`) và smoke test chạy với `payment-simulator` **không bị gãy**.
- [deploy/ecs-deploy.py](../../deploy/ecs-deploy.py): Khi deploy lên AWS ECS bằng VNPay Sandbox, chỉ cần nạp biến `PAYMENT_PROVIDER_TYPE=vnpay` và `VNPAY_*` vào task definition của `payment-service` (Secrets Manager cho `VNPAY_HASH_SECRET`) và cấu hình IPN URL trên cổng VNPay Sandbox trỏ về `https://<public-api-domain>/api/v1/payments/webhooks/vnpay/ipn`.
- **Rate limit trên `gateway-service`:** Endpoint IPN nằm ở nhóm `general` mặc định `300 req/phút/IP` ([application.properties](../../gateway-service/src/main/resources/application.properties#L61-L62)), đủ rộng cho lưu lượng Sandbox/đồ án mà không cần miễn trừ riêng khỏi `RateLimitFilter`.

### 6.3. Quy trình kiểm thử thủ công trên VNPay Sandbox thật
1. Đăng ký tài khoản developer tại `https://sandbox.vnpayment.vn/devreg/` để nhận `vnp_TmnCode`, `vnp_HashSecret` và tài khoản Merchant Admin.
2. Nếu chạy local: mở tunnel HTTPS tạm thời vào Gateway:
   ```bash
   cloudflared tunnel --url http://localhost:8081
   ```
   Lấy URL HTTPS vừa cấp (ví dụ `https://<random>.trycloudflare.com`), dán `https://<random>.trycloudflare.com/api/v1/payments/webhooks/vnpay/ipn` vào mục cấu hình **IPN URL** trên VNPay Merchant Sandbox.
3. Điền `PAYMENT_PROVIDER_TYPE=vnpay`, `VNPAY_TMN_CODE`, `VNPAY_HASH_SECRET` vào `.env` (file `.env` đã nằm trong `.gitignore`), khởi động lại `gateway-service` và `payment-service`.
4. Thanh toán thử một đơn hàng `>= 5.000đ` bằng thẻ test NCB do VNPay cung cấp:
   - **Ngân hàng:** `NCB`
   - **Số thẻ:** `9704198526191432198`
   - **Tên chủ thẻ:** `NGUYEN VAN A`
   - **Ngày phát hành:** `07/15`
   - **Mã OTP:** `123456`
5. Xác minh đủ 4 kịch bản thực tế:
   - Thanh toán thành công → nhận IPN `00` → `Payment = SUCCESS`, `Order = PAID`, `Finance` cộng pending.
   - Bấm "Hủy giao dịch" trên trang VNPay → nhận IPN lỗi (`24`) → `Payment = FAILED`, `Order = PAYMENT_FAILED`, nhả tồn kho, giữ giỏ.
   - Tắt tạm tunnel (không nhận IPN) → thanh toán thành công → chờ J2 gọi `querydr` tự cập nhật `Payment = SUCCESS`.
   - Hủy 1 đơn sau khi thanh toán thành công (cả đơn lẻ `03` và toàn phiên `02`) → kiểm tra J5 gọi `refund` sang VNPay Sandbox và đối chiếu kết quả trên Merchant Admin Sandbox.

---

## 7. Tiêu chí Nghiệm thu (`AC-VNP`)

| Mã | Kịch bản | Kết quả mong đợi |
|---|---|---|
| `AC-VNP-01` | Ký & verify chữ ký VNPay | `VnpaySigner` tạo/kiểm tra đúng HMAC-SHA512 cho cả query-string (`pay`/IPN) và pipe `\|` (`querydr`/`refund`); sửa 1 ký tự bất kỳ hoặc sai `vnp_TmnCode` đều bị từ chối (`RspCode=97`). |
| `AC-VNP-02` | Thanh toán thành công qua IPN | `GET /api/v1/payments/webhooks/vnpay/ipn` đi qua `gateway-service` không cần JWT, giữ nguyên query string; ghi `Payment = SUCCESS`, `provider_transaction_id = vnp_TransactionNo`, phát 1 Outbox `payment.succeeded`, trả `RspCode=00`; IPN gửi lặp trả `RspCode=02` và không phát event lần hai. |
| `AC-VNP-03` | Sai số tiền / không thấy đơn / khách hủy | Sai `vnp_Amount` trả `RspCode=04` và giữ `PENDING`; không thấy `vnp_TxnRef` trả `RspCode=01`; khách hủy (`vnp_ResponseCode=24`, `vnp_TransactionNo="0"`) cập nhật `Payment = FAILED` (không vi phạm unique constraint `"0"`), phát `payment.failed`, trả `RspCode=00`. |
| `AC-VNP-04` | Đối soát `querydr` khi mất IPN | `vnp_ResponseCode=91` trước `expiresAt` giữ `PENDING` (không tạo link mới, không đóng đơn); khi VNPay trả `00/00`, J2 tự chuyển `Payment = SUCCESS` và phát `payment.succeeded`. |
| `AC-VNP-05` | Thanh toán muộn sau khi checkout đóng | Checkout đã `CLOSED` (`guard.isClosed()=true`) rồi mới nhận IPN/`querydr` `SUCCESS` → ghi `Payment = SUCCESS` và tạo đúng 1 `Refund(FULL_CHECKOUT)` (không ném `OutcomeConflict` làm mất giao dịch). |
| `AC-VNP-06` | Hoàn tiền `ORDER` (`03`) & `FULL_CHECKOUT` (`02`) | `vnp_ResponseCode=00` chốt `Refund = SUCCESS` + phát `refund.succeeded`; lỗi rõ ràng (`95`/`09`) retry đúng `1/5/15 phút` và cho Customer mở chu kỳ mới; timeout/mã `94` chuyển `MANUAL_REVIEW` (`holdForReview`), tuyệt đối không gửi lại gây hoàn trùng. |
| `AC-VNP-07` | Không hồi quy `DEMO_PROVIDER` & Gateway | Khi `payment.provider.type=demo-provider` (mặc định), toàn bộ test hiện có của `payment-service`, `gateway-service` và `deploy/smoke.sh` đều pass 100%. |
