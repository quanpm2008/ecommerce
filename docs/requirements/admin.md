# Hồ sơ tổng hợp quản trị viên (Admin)

> **Vai trò của tài liệu này:** Đây là tài liệu **tổng hợp theo vai trò Administrator (Admin)** để dễ tra cứu toàn bộ nghiệp vụ, phân quyền, API, ràng buộc dữ liệu và hiện trạng của Admin trong một nơi duy nhất.
>
> **Nguyên tắc Authority:** Tài liệu này **không thay thế** tài liệu nguồn và **không đổi quyền sở hữu mã** (`UC-E01`…`UC-E08`, `G-12`, `G-14`, `WD-08`/`WD-09`, `AC-*`, `AT-*`). Authority gốc vẫn thuộc [SAD v1.1 §7.1/D.1](software-architecture.md), [FRD v5.5](FRD.md), [API v1.1](api_specs.md), [Database v5.1](database.md), [Thẻ 15](coverage.md#the-15), [Thẻ 16 / Tham số](parameters.md) và 4 hồ sơ domain sở hữu ([Identity](identity.md), [Catalog](catalog.md), [Finance](finance.md), [Payments](payments.md)). Yêu cầu TO-BE không chứng minh implementation đã chạy đúng.

[Quy ước chung](README.md) · [Bản đồ tài liệu](../README.md) · [Coverage & quyết định](coverage.md) · [Tham số đã chốt](parameters.md) · [Kỹ thuật & validation](../engineering.md)

## Mục lục

1. [Tổng quan vai trò Admin, tài khoản & phân quyền](#1-tổng-quan-vai-trò-admin-tài-khoản--phân-quyền)
2. [Bản đồ Use Case Admin (Nhóm E)](#2-bản-đồ-use-case-admin-nhóm-e)
3. [Chi tiết nghiệp vụ từng nhóm chức năng](#3-chi-tiết-nghiệp-vụ-từng-nhóm-chức-năng)
   - [3.1. UC-E01 — Quản lý người dùng](#31-uc-e01--quản-lý-người-dùng)
   - [3.2. UC-E06 — Duyệt Seller mới đăng ký](#32-uc-e06--duyệt-seller-mới-đăng-ký)
   - [3.3. UC-E03 — Cấm và gỡ cấm tài khoản (Thẻ 15, G-14, J7)](#33-uc-e03--cấm-và-gỡ-cấm-tài-khoản-thẻ-15-g-14-j7)
   - [3.4. UC-E04, UC-E05 (đã bỏ), UC-E07 (Should) — Kiểm duyệt sản phẩm & danh mục](#34-uc-e04-uc-e05-đã-bỏ-uc-e07-should--kiểm-duyệt-sản-phẩm--danh-mục)
   - [3.5. UC-E02 — Báo cáo tổng quan & đối soát](#35-uc-e02--báo-cáo-tổng-quan--đối-soát)
   - [3.6. UC-E08 — Xem đơn & giám sát khoản tiền gặp sự cố](#36-uc-e08--xem-đơn--giám-sát-khoản-tiền-gặp-sự-cố)
4. [Tổng hợp API Endpoints & tích hợp liên service](#4-tổng-hợp-api-endpoints--tích-hợp-liên-service)
5. [Acceptance Criteria (AC) & Acceptance Tests (AT) liên quan](#5-acceptance-criteria-ac--acceptance-tests-at-liên-quan)
6. [Hiện trạng triển khai trong Codebase (AS-IS)](#6-hiện-trạng-triển-khai-trong-codebase-as-is)
7. [Liên kết nhanh trong Harness](#7-liên-kết-nhanh-trong-harness)

---

## 1. Tổng quan vai trò Admin, tài khoản & phân quyền

### 1.1. Mô hình tài khoản độc lập

- **Tài khoản riêng theo vai trò** ([G-01](identity.md#g-01), [REQ-IDN-001](identity.md#req-idn-001)): `User` có `accountType = ADMIN` cố định, độc lập hoàn toàn với tài khoản `CUSTOMER` và `SELLER`. Một người vừa quản trị vừa mua/bán phải dùng tài khoản riêng (email đăng nhập khác nhau), không hợp quyền và không chia sẻ phiên đăng nhập.
- **Không có hồ sơ Customer/Seller:** Tài khoản `ADMIN` không có bản ghi `Customer` hay `Seller`, không mua hàng, không bán hàng, không tự duyệt hồ sơ cho chính mình.
- **Cấp phát nội bộ** ([REQ-IDN-008](identity.md#req-idn-008)): Tạo qua bootstrap/seed nội bộ có kiểm soát; không có API đăng ký công khai và không có public CRUD role/permission.
- **Không thể bị cấm:** Tài khoản `ADMIN` không xuất hiện trong danh sách thao tác khóa và không tham gia vòng đời cấm `UC-E03`.
- **Phiên đăng nhập & bảo mật:** Đăng nhập qua kênh `ADMIN` (`POST /identity/auth/login`), dùng JWT RS256/JWKS + refresh token trong `HttpOnly` cookie kiểm tra `Origin` ([Quyết định 0001](../decisions/0001-refresh-cookie-va-origin.md), [REQ-IDN-006](identity.md#req-idn-006), [REQ-IDN-007](identity.md#req-idn-007)). Theo đặc tả mới [Quyết định 0003](../decisions/0003-mot-phien-refresh-tren-user.md), mỗi `User` chỉ có một phiên hiện hành lưu trực tiếp trên `User` (login mới thay phiên cũ).

### 1.2. Ma trận quyền (Permissions) và ranh giới CẤM làm

Nguồn: [Quyền chung](README.md#quyền-chung), [API §3.2.1](api_specs.md). Lưu ý: prefix `/admin` trên URL **không** thay thế kiểm tra permission, trạng thái tài khoản và `authzVersion`.

| Permission | Phạm vi được phép | Use Case |
|---|---|---|
| `operations:read:any` | Tra cứu danh sách/chi tiết Customer, Seller, lịch sử đăng ký Seller, sản phẩm, đơn hàng, Payment/Refund, ví/bút toán/rút tiền/quyết toán, tổng quan vận hành & đối soát | E01, E02, E04, E06, E08 |
| `seller:approve` | Duyệt (`approve`) hoặc từ chối (`reject`) hồ sơ Seller đang `PENDING` | E06 |
| `account:moderate` | Cấm (`ban`) và gỡ cấm (`unban`) tài khoản Customer hoặc Seller đã `APPROVED` | E03 |
| `product:moderate` | Gỡ sản phẩm vi phạm (`remove`) và khôi phục về `HIDDEN` trong 30 ngày (`restore`) | E04 |
| `category:manage` | Quản lý danh mục sản phẩm (xem tất cả, tạo/sửa/ẩn/hiện/xóa — phần CRUD là Should) | E07 |
| `operations:annotate` | Ghi chú/gỡ cờ đối soát khoản thu trên `CheckoutSession` (`mark-handled`); **không** làm đổi kết quả hoàn tiền hay số dư | E08 |
| `notification:read:own` | Đọc/đánh dấu đã đọc/xóa thông báo in-app của chính tài khoản Admin đó | G01 |

**Ranh giới CẤM làm của Admin (bất biến nghiệp vụ quan trọng):**

1. **Không sửa trực tiếp hồ sơ người dùng:** Chỉ xem trong `UC-E01`; không tạo/sửa thông tin cá nhân của Customer/Seller.
2. **Không cấm `ADMIN` và không cấm Seller chưa `APPROVED`** (`PENDING`/`REJECTED` trả `409 INVALID_STATE_TRANSITION`).
3. **Không chọn scope khi cấm:** Đã bỏ hoàn toàn mô hình cấm theo scope cũ (gửi `scope` trả `400`).
4. **Không can thiệp luồng hoàn tiền thay khách** ([P-RF-01](parameters.md#thử-lại-hoàn-tiền--p-rf-01)): Không gọi gateway query/retry Refund, không mở chu kỳ thử lại thay Customer, không nhập tay trạng thái đã hoàn để bỏ qua simulator.
5. **Không can thiệp ví/rút tiền** ([WD-08](finance.md#wd-08)): Không duyệt, không hủy, không đảo giao dịch rút; không rút tiền thay Seller; không sửa tay số dư ví hoặc thêm bút toán thủ công để chữa lệch sổ.

### 1.3. Nhật ký kiểm toán bắt buộc — `G-12` (`AdminAuditLog`)

Nguồn: [G-12](identity.md#g-12), [Database §6](database.md).

- **Mọi hành động quản trị của Admin đều phải ghi `AdminAuditLog`** trong cùng local transaction với thay đổi nghiệp vụ (ví dụ: `APPROVE`, `REJECT`, `BAN`, `UNBAN`, `DISABLE`, `ENABLE`, `GRANT_ROLE`, `REVOKE_ROLE`, `REMOVE`/`RESTORE` sản phẩm, `MARK_HANDLED` đối soát khoản thu).
- **Trường tối thiểu:** `actor_user_id`, `action`, `target_type`, `target_id`, `reason`, `before_after`, `request_id`, `happened_at`.
- **Bảo mật:** Tuyệt đối không ghi mật khẩu, access token, refresh token hay reset secret vào audit log.

---

## 2. Bản đồ Use Case Admin (Nhóm E)

Nguồn theo dõi độ phủ: [coverage.md](coverage.md#uc-và-điều-khoản-đã-chuyển).

| Mã UC | Tên Use Case | Ưu tiên | Service sở hữu chính | Hồ sơ domain gốc (chứa full clause) |
|---|---|---|---|---|
| **UC-E01** | Quản lý người dùng | **Must** | Identity (+ đọc Order, Finance) | [identity.md#uc-e01](identity.md#uc-e01) |
| **UC-E02** | Báo cáo tổng quan & đối soát | **Must** *(hoãn dashboard phân tích)* | Finance (+ đọc Order, Payment) | [finance.md#uc-e02](finance.md#uc-e02) |
| **UC-E03** | Cấm và gỡ cấm tài khoản | **Must** | Identity (+ internal Order, Finance) | [identity.md#uc-e03](identity.md#uc-e03) |
| **UC-E04** | Gỡ / khôi phục sản phẩm | **Must** | Product | [catalog.md#uc-e04](catalog.md#uc-e04) |
| **UC-E05** | Xử lý báo cáo vi phạm | **Đã loại bỏ (v5.2)** | — *(giữ chỗ mã)* | [catalog.md#uc-e05](catalog.md#uc-e05) |
| **UC-E06** | Duyệt Seller mới đăng ký | **Must** | Identity (+ event tới Finance) | [identity.md#uc-e06](identity.md#uc-e06) |
| **UC-E07** | Quản lý danh mục | **Should** *(seed 10 danh mục là Must)* | Product | [catalog.md#uc-e07](catalog.md#uc-e07) |
| **UC-E08** | Xem đơn & giám sát khoản tiền sự cố | **Must** *(giám sát hoàn lỗi)* / **Should** *(mở rộng)* | Payment, Order, Finance | [payments.md#uc-e08](payments.md#uc-e08) |

---

## 3. Chi tiết nghiệp vụ từng nhóm chức năng

### 3.1. UC-E01 — Quản lý người dùng

Hồ sơ gốc: [identity.md#uc-e01](identity.md#uc-e01) · Nguồn: [FRD UC-E01](FRD.md), [API §6.1](api_specs.md).

- **Mục tiêu:** Tra cứu danh sách và chi tiết Customer/Seller theo `accountType` độc lập, theo dõi trạng thái tài khoản và mở các tác vụ duyệt/cấm/gỡ cấm tương ứng.
- **Tra cứu & lọc:** Tìm theo tên, email, số điện thoại và lọc theo trạng thái. Không có hai hồ sơ Customer và Seller trên cùng một `User`.
- **Chi tiết hồ sơ (`CustomerAdminView` / `SellerAdminView`):**
  - Hiển thị `accountType`, `accountStatus`, lý do cấm/khóa, các mốc `bannedAt`, `disabledAt`, `restoreUntil`.
  - Kèm khối `banImpact` (tính toán nghĩa vụ hiện tại của `UC-E03` để Admin xem trước tác động khi bấm Cấm). Nếu nguồn nghĩa vụ lỗi, **không** hiển thị số 0 giả và **không** cho xác nhận cấm.
  - Số đơn của khách được FE gọi thêm qua `GET /orders/admin/orders?customerId=`; tóm tắt ví Seller gọi thêm qua `GET /finance/admin/wallets?sellerId=`.
- **Ngoại lệ & giới hạn:**
  - Danh sách trống hiển thị trạng thái trống bình thường.
  - Tài khoản `ADMIN` không xuất hiện trong danh sách thao tác khóa.
  - Audit lưu nội bộ; MVP không thêm màn hình lịch sử ban riêng.
  - Admin chỉ xem, không sửa trực tiếp hồ sơ người dùng.

---

### 3.2. UC-E06 — Duyệt Seller mới đăng ký

Hồ sơ gốc: [identity.md#uc-e06](identity.md#uc-e06) · Nguồn: [FRD UC-E06](FRD.md), [API §6.1 / §7.2](api_specs.md), [Database §3.1.3 / §8.2C](database.md).

- **Điều kiện:** Có hồ sơ Seller đang ở trạng thái `PENDING` ("Chờ duyệt"). Admin dùng quyền `seller:approve`.
- **Thông tin hiển thị:** Tên cửa hàng (`users.full_name`), email, số điện thoại (`users.phone_number`), mô tả, ngày nộp, và lịch sử các lần đăng ký trước (`GET /identity/admin/sellers/{sellerId}/applications`).
- **Luồng Duyệt (`POST /identity/admin/sellers/{sellerId}/approve`):**
  1. Trong **một local transaction của Identity**: chuyển trạng thái duyệt sang `APPROVED`, kích hoạt role `SELLER` trên tài khoản Seller độc lập, tăng `authzVersion`, ghi `AdminAuditLog` và ghi `OutboxEvent` (`seller.approved`).
  2. **Finance** tiêu thụ event `seller.approved` (bất đồng bộ, không chung transaction với Identity) để tạo ví Seller số dư `0` một cách idempotent.
  3. Hệ thống gửi thông báo quyết định cho Seller (email xác nhận/quyết định theo luồng Identity; lưu ý kênh thông báo nghiệp vụ chung dùng in-app Must theo [quyết định 25/11/2026](coverage.md#notification-channels)).
- **Luồng Từ chối (`POST /identity/admin/sellers/{sellerId}/reject`):**
  - **Bắt buộc nhập lý do.**
  - Hồ sơ chuyển `REJECTED`: không cho đăng nhập, không bán hàng, không tạo ví, không giữ khóa trùng tên cửa hàng ([REQ-IDN-002](identity.md#req-idn-002)).
  - Muốn đăng ký lại, người bán phải đi qua luồng public xác minh email và tạo `SellerApplication` mới (`UC-A02`), giữ nguyên lịch sử application cũ.
- **Ngoại lệ quan trọng:**
  - **Xử lý đồng thời:** Nếu một Admin khác đã duyệt/từ chối trước đó, yêu cầu thứ hai bị từ chối (không nhận quyết định thứ hai).
  - **Tách bạch với Ban:** Không tồn tại nhánh duyệt Seller `PENDING` đang bị `BANNED` (vì chỉ Seller `APPROVED` mới được cấm). Ban/unban không làm thay đổi trạng thái duyệt hay tự cấp quyền chưa duyệt.

---

### 3.3. UC-E03 — Cấm và gỡ cấm tài khoản (Thẻ 15, G-14, J7)

Hồ sơ gốc: [identity.md#uc-e03](identity.md#uc-e03) · Nguồn hiệu lực: [FRD UC-E03](FRD.md), [API §3.2 / §6.1 / §7.1–7.3](api_specs.md), [Database §3.1 / §8.2D](database.md), [Thẻ 15](coverage.md#the-15).

> Đây là luồng nghiệp vụ phức tạp nhất của Admin. Chính sách hiện hành theo **Thẻ 15 (17/11/2026)** đã thay thế hoàn toàn mô hình cấm theo `scope` và snapshot `hasPaidOrderBeforeBan` cũ.

#### A. Ba trạng thái suy ra và `accessMode`

Hệ thống **không thêm cột `accountStatus` mới**; trạng thái được suy ra từ cặp `(users.status, profile.status)` do **duy nhất Identity** chuyển đổi cùng `authzVersion`, `AdminAuditLog` và `Outbox`:

| `accountStatus` | `users.status` | `customer/seller.status` | Ý nghĩa & phiên đăng nhập |
|---|---|---|---|
| **ACTIVE** | `ACTIVE` | `ACTIVE` | Hoạt động bình thường (`accessMode = FULL`). |
| **BANNED** | `ACTIVE` | `BANNED` | Tài khoản bị cấm nhưng **còn nghĩa vụ hiện tại** → vẫn đăng nhập được với quyền giới hạn theo allowlist đúng chủ. Chưa bắt đầu cửa sổ 30 ngày. |
| **DISABLED** | `DISABLED` | `BANNED` | Đã xác minh **hết mọi nghĩa vụ** → thu hồi toàn bộ phiên, chặn đăng nhập (`accessMode = LOGIN_BLOCKED`), bắt đầu tính `restore_until = disabled_at + 30 ngày UTC`. |

```mermaid
stateDiagram-v2
    [*] --> ACTIVE
    ACTIVE --> BANNED : Admin ban (con nghia vu)
    ACTIVE --> DISABLED : Admin ban (da xac minh het nghia vu)
    BANNED --> DISABLED : J7 / login / refresh (het nghia vu)
    DISABLED --> BANNED : J7 / login / refresh (phat sinh nghia vu muon - giu moc dot cam)
    BANNED --> ACTIVE : Admin unban (bat ky luc nao)
    DISABLED --> ACTIVE : Admin unban (khi now <= restore_until)
```

**Bảng nhãn `accessMode` (nhãn truy cập tính theo nghĩa vụ hiện tại, không phải trạng thái cấm mới):**

| `accessMode` | Áp dụng khi | Quyền được phép |
|---|---|---|
| `FULL` | `ACTIVE` | Đầy đủ quyền theo vai trò |
| `OPEN_ORDERS_ONLY` | Customer `BANNED` có đơn mở; hoặc Seller `BANNED` chỉ có đơn mở (`available = 0`) | Chỉ xem/xử lý đơn gắn nghĩa vụ đúng chủ (Customer: hủy/xác nhận theo state, thử lại Refund theo `P-RF-01`; Seller: giao/từ chối đơn tồn) |
| `ORDERS_AND_WITHDRAWAL` | Seller `BANNED` có cả đơn mở và `available > 0` | Xử lý đơn tồn + rút `available` theo [WD-03](finance.md#wd-03)/[WD-09](finance.md#wd-09) |
| `WITHDRAWAL_ONLY` | Seller `BANNED` không còn đơn mở, chỉ còn `available > 0` | Xem ví/biên nhận và rút `available` (kể cả rút toàn bộ số dư dương `< 10.000đ`) |
| `OBLIGATIONS_READ_ONLY` | Chỉ còn nghĩa vụ hệ thống/Payment/Refund/Settlement/pending, không có thao tác đơn hay rút | Chỉ xem tiến độ nghĩa vụ; riêng Customer vẫn được mở chu kỳ thử lại Refund khi đủ điều kiện `P-RF-01`; Seller không rút `pending` |
| `LOGIN_BLOCKED` | `DISABLED` | Không đăng nhập, không truy cập API bảo vệ |

#### B. Quy trình Cấm (`POST /identity/admin/ban/{userId}`)

1. **Xem trước (`banImpact`):** Màn chi tiết trả `banImpact = { evaluatedAt, resultingAccountStatus, obligations }`. Popup không có chọn scope, hiển thị `accountType`, nghĩa vụ đơn/Payment/Refund, `pending`/`available` (nếu là Seller), trạng thái dự kiến và ô nhập lý do bắt buộc (**1..1000 ký tự**).
2. **Kiểm tra lại trước commit:** Khi gọi `POST /identity/admin/ban/{userId}` với `{ reason }`, Identity gọi lại internal API của Order và (nếu là Seller) Finance **ngoài transaction giữ khóa** để đọc nghĩa vụ mới nhất (preview không giữ khóa liên service nên kết quả thực tế có thể khác preview).
3. **Fail-closed khi lỗi nguồn:** Nếu Order/Payment/Finance lỗi, timeout hoặc 404 bất thường với tài khoản/ví đáng lẽ tồn tại → **không coi là 0**, trả **`503`** và không ghi ban một phần.
4. **Quyết định trạng thái:**
   - Còn ít nhất một nghĩa vụ → `BANNED`, ghi `banned_at`, giữ phiên giới hạn.
   - Mọi nguồn đều xác minh hết nghĩa vụ → `DISABLED`, ghi `banned_at`, `disabled_at`, `restore_until = disabled_at + 30 ngày UTC`, thu hồi phiên ngay.
5. **Điều kiện cấm bị từ chối:**
   - Target là `ADMIN` → không cho phép.
   - Seller `PENDING` hoặc `REJECTED` → `409 INVALID_STATE_TRANSITION`.
   - Payload gửi trường `scope` cũ → `400`.

#### C. Quy trình Gỡ cấm (`POST /identity/admin/unban/{userId}`)

- Body: `{ reason?: string (≤ 1000 ký tự) }`. Không cần gọi Order/Finance, nhưng vẫn kiểm tra tồn tại tài khoản/Seller.
- **Điều kiện thời hạn:**
  - Đang `BANNED`: gỡ cấm được **bất kỳ lúc nào** (kể cả đã `BANNED` quá 30 ngày vì cửa sổ 30 ngày chưa bắt đầu).
  - Đang `DISABLED`: chỉ gỡ được khi `now <= restore_until`. Nếu quá hạn → **`409 ACCOUNT_RESTORE_WINDOW_EXPIRED`**; hệ thống **không** xóa tài khoản, không xóa dữ liệu/tiền và không đổi đơn hàng.
  - Đang `ACTIVE`: trả `200` idempotent.
- **Kết quả khi gỡ cấm thành công:** Trở về `ACTIVE`, xóa các mốc và lý do hiện tại (vẫn giữ `AdminAuditLog`). **Không** tự khôi phục đơn đã hủy, sản phẩm `HIDDEN`/`REMOVED` hay quyền Seller chưa duyệt. Nếu sau này bị cấm lại sẽ mở đợt cấm mới với mốc mới.

#### D. Nguồn nghĩa vụ & Job nền J7

- **Định nghĩa nghĩa vụ (`obligations`):**
  - `hasOpenOrders`: Order ở trạng thái `AWAITING_PAYMENT`, `PAID`, `PACKING`, `DELIVERED` (`CONFIRMED`, `CANCELLED`, `PAYMENT_FAILED`, `EXPIRED` không tự giữ phiên).
  - `hasPendingPayment` / `hasUnresolvedRefund`: Payment `PENDING` hoặc `SUCCESS` chưa apply, thu muộn chưa hoàn xong, Refund `PENDING`/`FAILED` chưa giải quyết (kể cả `FULL_CHECKOUT` của phiên đã đóng).
  - Riêng Seller (`hasPendingFinance`, `pendingBalanceVnd`, `availableBalanceVnd`): Settlement `PENDING`/`PENDING_REFUND`, hiệu ứng tài chính chưa apply (kể cả bằng 0), `pending > 0` hoặc `available > 0`.
- **Job J7 — Đối soát trạng thái tài khoản bị cấm** (owner: Identity):
  - Định kỳ kiểm tra tài khoản `BANNED`/`DISABLED`: hết nghĩa vụ đã xác minh → `DISABLED`; xuất hiện nghĩa vụ muộn (ví dụ `available` về muộn sau khi đã `DISABLED`) → chuyển lại `BANNED` giới hạn (`user.enabled` mang `BANNED`, **không** phát `*.unbanned`, **không** tự unban).
  - **Bảo toàn mốc đợt cấm:** Các lần chạy J7 lặp hoặc chuyển `DISABLED → BANNED → DISABLED` **không** reset `banned_at`/`disabled_at`/`restore_until`, không gia hạn cửa sổ 30 ngày.
  - **Chống ghi đè Admin unban:** Gọi HTTP ngoài transaction; trước khi commit kiểm tra lại `version`/đợt cấm để không ghi đè trạng thái `ACTIVE` nếu Admin vừa unban.
- **Tác động sang Order & Finance:**
  - Cấm Seller sau thanh toán **không** tự hủy/hoàn Order (khác với trigger invalid-after-capture ở [Database §8.2B](database.md)).
  - Không đóng băng `available` của Seller; Seller `BANNED` vẫn rút được `available`, bao gồm **ngoại lệ rút toàn bộ số dư dương dưới 10.000đ** (`0 < available < 10000` và `amount == available`; rút một phần dưới 10.000đ trả `422 WITHDRAWAL_BELOW_MINIMUM` — xem [WD-03](finance.md#wd-03), [WD-09](finance.md#wd-09)).

---

### 3.4. UC-E04, UC-E05 (đã bỏ), UC-E07 (Should) — Kiểm duyệt sản phẩm & danh mục

Hồ sơ gốc: [catalog.md#uc-e04](catalog.md#uc-e04), [catalog.md#uc-e05](catalog.md#uc-e05), [catalog.md#uc-e07](catalog.md#uc-e07).

#### A. UC-E04 — Gỡ / khôi phục sản phẩm (Must)

- **Gỡ sản phẩm (`POST /admin/products/{productId}/remove`):**
  - Quyền `product:moderate`, bắt buộc nhập lý do.
  - Sản phẩm chuyển trạng thái gỡ (`REMOVED`), ngừng hiển thị công khai ngay lập tức (không thỏa [G-06](catalog.md#g-06)), thông báo lý do cho Seller và ghi `AdminAuditLog`.
  - **Ảnh hưởng giỏ & checkout:** Giỏ chứa sản phẩm cập nhật khi khách mở lại; checkout chưa thanh toán bị kiểm tra lại trước khi thu và không được mua tiếp sản phẩm đã gỡ.
  - **Đơn đã thanh toán trước khi gỡ:** Không tự động thay đổi tiến độ đơn; lịch sử đơn vẫn giữ snapshot sản phẩm.
  - Thao tác gỡ lặp trên sản phẩm đã gỡ không tạo hiệu ứng mới.
- **Khôi phục sản phẩm (`POST /admin/products/{productId}/restore`):**
  - Chỉ Admin có quyền khôi phục; Seller **không** thể tự bật lại sản phẩm bị Admin gỡ.
  - **Thời hạn 30 ngày:** Trong vòng 30 ngày kể từ khi gỡ, khôi phục đưa sản phẩm về trạng thái **`HIDDEN` (Tạm ẩn)** để Seller tự kiểm tra và bật bán lại. Quá 30 ngày → từ chối khôi phục, vẫn giữ lịch sử sản phẩm.

#### B. UC-E05 — Xử lý báo cáo vi phạm (ĐÃ LOẠI BỎ từ v5.2)

- Đã loại bỏ cùng `UC-C02` và thực thể `Report`. Không có chức năng Customer báo cáo sản phẩm/Seller; Admin chủ động rà soát để gỡ sản phẩm (`UC-E04`) hoặc cấm tài khoản (`UC-E03`). Không tái sử dụng mã `UC-E05`.

#### C. UC-E07 — Quản lý danh mục (Should)

- Quyền `category:manage`: xem tất cả danh mục (gồm ẩn), thêm, sửa tên/ẩn/hiện, xóa danh mục chưa được sản phẩm nào tham chiếu.
- **Ranh giới MVP:** Giao diện CRUD là **Should**, nhưng **Must** vẫn phải seed đúng **10 ngành hàng** tại [P-21e](parameters.md) và validate danh mục hợp lệ khi tạo Product. Danh mục phẳng 1 cấp, tên unique, **không** có tỷ lệ hoa hồng riêng (toàn hệ thống dùng hoa hồng chung 5% theo [P-COM-01](parameters.md)).

---

### 3.5. UC-E02 — Báo cáo tổng quan & đối soát

Hồ sơ gốc: [finance.md#uc-e02](finance.md#uc-e02) · Nguồn hiệu lực: [FRD UC-E02](FRD.md), [SAD §1.2 / ADR-05 / §6.6](software-architecture.md), [Database §8.3](database.md).

- **Phạm vi MVP (đã hiệu chỉnh theo ADR-05):**
  - Tập trung vào **tra cứu vận hành và kiểm tra bảo toàn tiền** tại các service sở hữu (`Finance`, `Order`, `Payment`).
  - **Hoãn sau MVP:** Dashboard phân tích theo kỳ, biểu đồ, top sản phẩm, export và Reporting Service. (Nếu triển khai thống kê sau này thì dùng GMT+7, tuần từ thứ Hai, quý lịch theo `P-14` và ngưỡng bán chạy `> 500` lượt theo `P-15` — xem [REQ-FIN-005](finance.md#req-fin-005)).
- **Số liệu vận hành hiển thị:**
  - Tổng tiền thu từ các lần thanh toán, số đã hoàn và đang chờ hoàn (`GET /payments/admin/summary`).
  - Các ngăn tiền toàn hệ thống: tổng số dư chờ quyết toán (`pending`), hoa hồng đã chốt (ví nền tảng), tổng số dư khả dụng (`available`) của các Seller và tổng đã rút (`GET /finance/admin/summary`).
  - Tiến độ đơn hàng (có thể nhóm theo `CheckoutSession`) và hàng chờ cần theo dõi: đơn Seller quá 7 ngày chưa giao/từ chối, đơn khách quá 7 ngày chưa xác nhận, hoàn tiền lỗi, phiên cần đối soát (`GET /orders/admin/stats`, `GET /payments/admin/issues`).
- **Kiểm tra bảo toàn tiền (`GET /finance/admin/reconciliation`):**
  - Đối chiếu bất biến tiền ([Database §8.3](database.md), [WD-11](finance.md#wd-11)): với mỗi Seller, `Σ seller_amount(SETTLED) = available + total_withdrawn`, `Σ seller_amount(PENDING + PENDING_REFUND) = pending`, `total_withdrawn = Σ Withdrawal.amount_vnd`.
  - **Quy tắc chống sai lệch** ([REQ-FIN-004](finance.md#req-fin-004)):
    - Một Payment chung không được đếm lặp cho mỗi đơn/Seller.
    - Đối soát qua HTTP không có snapshot nguyên tử xuyên DB (có thể lệch tạm do event lag). **Thiếu nguồn dữ liệu tuyệt đối không được trả `balanced = true`** hoặc coi như không có giao dịch.
    - Lệch thì hiển thị cảnh báo; không tự thêm bút toán sửa lệch.
  - Ví Seller `BANNED` vẫn tra cứu bình thường để theo dõi `pending`/`available`; **không** gắn nhãn "Đóng băng" chỉ vì ban.

---

### 3.6. UC-E08 — Xem đơn & giám sát khoản tiền gặp sự cố

Hồ sơ gốc: [payments.md#uc-e08](payments.md#uc-e08) · Liên quan: [checkout-orders.md](checkout-orders.md), [finance.md](finance.md), [P-RF-01](parameters.md#thử-lại-hoàn-tiền--p-rf-01).

- **Mục tiêu:** Giám sát hoàn tiền bất thường (theo từng `Order` hoặc `FULL_CHECKOUT`), xem đơn toàn hệ thống, tra cứu ví/bút toán/rút tiền/quyết toán của Seller và ghi chú xử lý đối soát khoản thu.
- **Phạm vi Must vs Should:** Phần **Must** là giám sát Refund lỗi/chờ lâu và hàng chờ sự cố tiền (`GET /payments/admin/issues`).
- **Khả năng tra cứu (`operations:read:any`):**
  - Lọc theo đơn hàng, phiên thanh toán (`checkoutSessionId`), mã giao dịch rút (`withdrawalCode`) hoặc cửa hàng.
  - Xem Payment chung của lần checkout, các Refund đi kèm cùng lịch sử chu kỳ/lần thử lại do Payment/J5 ghi nhận.
  - Xem ví Seller, danh sách `WalletTransaction`, lịch sử `Withdrawal` và `Settlement` (chỉ đọc).
- **Ghi chú đối soát khoản thu (`POST /payments/admin/checkout-sessions/{checkoutSessionId}/mark-handled`):**
  - Yêu cầu quyền `operations:annotate`.
  - Payment gọi internal Order (`POST /internal/v1/orders/checkout-sessions/{checkoutSessionId}/mark-handled`) để cập nhật cờ & ghi chú đối soát khoản thu trên `CheckoutSession` cùng `AdminAuditLog` trong một local transaction của Order ([Database §6](database.md)).
  - **Không** thay đổi cờ chờ Customer (`customerRetryRequired`), không đổi nghĩa vụ Refund, trạng thái Payment hay số dư ví.
- **Ranh giới tuyệt đối về Refund & Wallet:**
  - Mọi tra cứu/thử lại tự động Refund (1 lần đầu + tối đa 3 lần retry sau 1/5/15 phút) do **Payment / J5** thực hiện; hết lượt thì **chính Customer chủ Payment** mở chu kỳ mới ([P-RF-01](parameters.md#thử-lại-hoàn-tiền--p-rf-01)).
  - Admin **không** có endpoint query/retry Refund, không mở chu kỳ thay khách, không xác nhận tay đã hoàn.
  - Rút tiền là giao dịch giả lập tức thời ([WD-04](finance.md#wd-04), [WD-08](finance.md#wd-08)), không có hàng chờ duyệt rút hay lệnh rút lỗi cần Admin xử lý.
  - Nếu phát hiện lệch số dư ví và tổng bút toán: chỉ cảnh báo và tra cứu; điều chỉnh sổ nằm ngoài phạm vi MVP.

---

## 4. Tổng hợp API Endpoints & tích hợp liên service

> **Lưu ý:** Bảng dưới đây tổng hợp từ **contract nguồn** [API v1.1](api_specs.md) (public paths là phần sau `/api/v1`; internal dùng `/internal/v1`). Bảng contract không tự chứng minh mọi endpoint đã triển khai hoặc đã pass kiểm thử runtime.

### 4.1. Identity Service (9 endpoints — [API §6.1](api_specs.md))

| Method | Path | Mô tả | Quyền | UC |
|---|---|---|---|---|
| `GET` | `/identity/admin/customers` | Danh sách Customer | `operations:read:any` | E01 |
| `GET` | `/identity/admin/customers/{customerId}` | Chi tiết Customer (kèm `banImpact`) | `operations:read:any` | E01 |
| `GET` | `/identity/admin/sellers` | Danh sách Seller (gồm hồ sơ chờ duyệt) | `operations:read:any` | E01, E06 |
| `GET` | `/identity/admin/sellers/{sellerId}` | Chi tiết Seller (kèm `banImpact`) | `operations:read:any` | E01, E06 |
| `GET` | `/identity/admin/sellers/{sellerId}/applications` | Lịch sử các lần đăng ký Seller (`SellerApplication`) | `operations:read:any` | E06 |
| `POST` | `/identity/admin/sellers/{sellerId}/approve` | Duyệt hồ sơ Seller | `seller:approve` | E06 |
| `POST` | `/identity/admin/sellers/{sellerId}/reject` | Từ chối hồ sơ Seller (bắt buộc lý do) | `seller:approve` | E06 |
| `POST` | `/identity/admin/ban/{userId}` | Cấm tài khoản theo nghĩa vụ (`{ reason }`, không scope) | `account:moderate` | E03 |
| `POST` | `/identity/admin/unban/{userId}` | Gỡ cấm tài khoản theo thời hạn (`{ reason? }`) | `account:moderate` | E03 |

### 4.2. Product Service (8 endpoints — [API §6.2](api_specs.md))

| Method | Path | Mô tả | Quyền | UC |
|---|---|---|---|---|
| `GET` | `/admin/products` | Tra cứu sản phẩm toàn hệ thống | `operations:read:any` | E04 |
| `GET` | `/admin/products/{productId}` | Chi tiết sản phẩm (Admin) | `operations:read:any` | E04 |
| `POST` | `/admin/products/{productId}/remove` | Gỡ sản phẩm vi phạm (bắt buộc lý do) | `product:moderate` | E04 |
| `POST` | `/admin/products/{productId}/restore` | Khôi phục sản phẩm về `HIDDEN` (trong 30 ngày) | `product:moderate` | E04 |
| `GET` | `/admin/categories` | Tất cả danh mục (gồm ẩn) | `category:manage` | E07 |
| `POST` | `/admin/categories` | Thêm danh mục *(Should)* | `category:manage` | E07 |
| `PATCH` | `/admin/categories/{categoryId}` | Đổi tên / ẩn / hiện danh mục *(Should)* | `category:manage` | E07 |
| `DELETE` | `/admin/categories/{categoryId}` | Xóa danh mục chưa có sản phẩm *(Should)* | `category:manage` | E07 |

### 4.3. Order Service (3 endpoints — [API §6.4](api_specs.md))

| Method | Path | Mô tả | Quyền | UC |
|---|---|---|---|---|
| `GET` | `/orders/admin/orders` | Tra cứu đơn hàng toàn hệ thống | `operations:read:any` | E08, E01 |
| `GET` | `/orders/admin/orders/{orderId}` | Chi tiết đơn hàng (Admin) | `operations:read:any` | E08 |
| `GET` | `/orders/admin/stats` | Tiến độ đơn và hàng chờ (tổng quan Admin; tùy chọn phân tích theo `C-11`) | `operations:read:any` | E02 |

### 4.4. Payment Service (5 endpoints — [API §6.5](api_specs.md))

| Method | Path | Mô tả | Quyền | UC |
|---|---|---|---|---|
| `GET` | `/payments/admin/issues` | Hàng chờ việc cần xử lý về tiền *(Must)* | `operations:read:any` | E08, E02 |
| `GET` | `/payments/admin/payments/by-checkout/{checkoutSessionId}` | Payment chung và các Refund của phiên | `operations:read:any` | E08 |
| `GET` | `/payments/admin/refunds` | Danh sách khoản hoàn | `operations:read:any` | E08 |
| `POST` | `/payments/admin/checkout-sessions/{checkoutSessionId}/mark-handled` | Ghi chú đối soát khoản thu (không đổi Refund/số dư) | `operations:annotate` | E08 |
| `GET` | `/payments/admin/summary` | Số liệu thu / hoàn | `operations:read:any` | E02 |

### 4.5. Finance Service (6 endpoints — [API §6.6](api_specs.md))

| Method | Path | Mô tả | Quyền | UC |
|---|---|---|---|---|
| `GET` | `/finance/admin/summary` | Các ngăn tiền toàn hệ thống | `operations:read:any` | E02 |
| `GET` | `/finance/admin/reconciliation` | Kiểm tra bảo toàn tiền | `operations:read:any` | E02 |
| `GET` | `/finance/admin/wallets` | Tra cứu ví Seller (chỉ xem) | `operations:read:any` | E08, E01 |
| `GET` | `/finance/admin/wallets/{walletId}/transactions` | Bút toán của một ví | `operations:read:any` | E08 |
| `GET` | `/finance/admin/withdrawals` | Danh sách giao dịch rút (chỉ xem) | `operations:read:any` | E08 |
| `GET` | `/finance/admin/settlements` | Danh sách quyết toán theo đơn | `operations:read:any` | E08 |

### 4.6. Internal APIs & Domain Events phục vụ luồng Admin

Nguồn: [API §7.1–7.3](api_specs.md), [identity.md#nguon-nghia-vu-va-j7](identity.md#nguon-nghia-vu-va-j7).

- **Internal APIs:**
  - `GET /internal/v1/orders/accounts/{userId}/obligations?accountType=CUSTOMER|SELLER` (Order → Identity): kiểm tra đơn mở, Payment/Refund chưa giải quyết.
  - `GET /internal/v1/finance/sellers/{sellerId}/obligations` (Finance → Identity): kiểm tra Settlement/hiệu ứng pending và số dư `pending`/`available`.
  - `POST /internal/v1/orders/checkout-sessions/{checkoutSessionId}/mark-handled` (Order ← Payment): ghi chú đối soát khoản thu + `AdminAuditLog` trong local transaction của Order.
- **Domain Events:**
  - `seller.approved`: Identity phát → Finance tạo ví số dư 0 idempotent; Notification gửi thông báo.
  - `customer.banned`, `customer.unbanned`, `seller.banned`, `seller.unbanned`, `user.disabled`, `user.enabled`: Identity phát kèm `accountStatus`, `accessMode`, `bannedAt`, `disabledAt`, `restoreUntil`. Lưu ý `user.enabled` do nghĩa vụ đến muộn mang `BANNED` (không phải gỡ cấm); chỉ thao tác unban mới phát `*.unbanned`.

---

## 5. Acceptance Criteria (AC) & Acceptance Tests (AT) liên quan

Các AC/AT dưới đây thuộc quyền sở hữu của từng hồ sơ domain (không tạo trùng mã ở đây); dùng để lập test và nghiệm thu các tính năng Admin:

| Mã | Chủ đề kiểm chứng | Hồ sơ sở hữu |
|---|---|---|
| **AC-IDN-007** | `UC-E01` — Admin tra cứu Customer/Seller, không sửa trực tiếp, không khóa Admin; user thường bị từ chối | [identity.md#ac-idn-007](identity.md#ac-idn-007) |
| **AC-IDN-008** | `UC-E03` — Preview/ban fail-closed `503` khi lỗi nguồn; `scope` cũ `400`; Seller chưa `APPROVED` `409`; J7 không ghi đè Admin unban | [identity.md#ac-idn-008](identity.md#ac-idn-008) |
| **AC-IDN-009** | `UC-E06` — Approve/reject đồng thời chỉ 1 quyết định; transaction Identity + Finance tạo ví idempotent; không ban trước khi duyệt | [identity.md#ac-idn-009](identity.md#ac-idn-009) |
| **AC-IDN-010** | `UC-E03` — Cửa sổ 30 ngày UTC của `DISABLED`, unban đúng/quá hạn (`409`), J7 không reset mốc, unban idempotent | [identity.md#ac-idn-010](identity.md#ac-idn-010) |
| **AC-IDN-011** | `UC-E03` — Nghĩa vụ đến muộn trên `DISABLED` → `BANNED` giới hạn, giữ mốc đợt cấm, không phát `*.unbanned` | [identity.md#ac-idn-011](identity.md#ac-idn-011) |
| **AC-CAT-004** | `UC-E04` — Seller không tự khôi phục sản phẩm `REMOVED`; Admin khôi phục trong 30 ngày về `HIDDEN`, quá hạn từ chối | [catalog.md#ac-cat-004](catalog.md#ac-cat-004) |
| **AC-PAY-004** | `UC-E08` — Admin chỉ đọc Refund, không query/retry/mở chu kỳ thay khách, không nhập tay đã hoàn/sửa ví | [payments.md#ac-pay-004](payments.md#ac-pay-004) |
| **AC-NOT-003** | `UC-E03` / `G01` — Thông báo phân biệt `user.enabled` (`BANNED` giới hạn) với `*.unbanned` (`ACTIVE`), nêu `restoreUntil` khi `DISABLED` | [notifications.md#ac-not-003](notifications.md#ac-not-003) |
| **AT-18** | Kiểm thử liên service vòng đời ban/unban, J7, token stale, logout/reset, IDOR | [identity.md#at-18](identity.md#at-18) |
| **AT-25** | Cookie/CORS/CSRF, service allowlist, internal API không public | [identity.md#at-25](identity.md#at-25) |

---

## 6. Hiện trạng triển khai trong Codebase (AS-IS)

> Khảo sát tĩnh cây mã nguồn ngày 03/12/2026. Cùng ngày, hai khoảng trống Admin được bổ sung và chạy test (Product `AdminAuditLog`, `GET /orders/admin/stats`); phần còn lại **chưa chạy test**, không coi sự tồn tại của file là bằng chứng mọi AC/AT đã pass.

| Service | Code Admin đã tìm thấy | Test đã tìm thấy | Ghi chú / giới hạn đã ghi nhận |
|---|---|---|---|
| **Identity** | [AdminController.java](../../identity-service/src/main/java/com/example/identity_service/controller/AdminController.java), [AdminBootstrap.java](../../identity-service/src/main/java/com/example/identity_service/service/AdminBootstrap.java), [AdminDirectory.java](../../identity-service/src/main/java/com/example/identity_service/service/AdminDirectory.java), [AdminViews.java](../../identity-service/src/main/java/com/example/identity_service/service/AdminViews.java), [ModerationService.java](../../identity-service/src/main/java/com/example/identity_service/service/ModerationService.java), [AdminAuditLog.java](../../identity-service/src/main/java/com/example/identity_service/entity/AdminAuditLog.java) | [AdminReadEndpointsTests.java](../../identity-service/src/test/java/com/example/identity_service/controller/AdminReadEndpointsTests.java), [AdminBootstrapTests.java](../../identity-service/src/test/java/com/example/identity_service/service/AdminBootstrapTests.java), [SellerReviewEndpointsTests.java](../../identity-service/src/test/java/com/example/identity_service/controller/SellerReviewEndpointsTests.java), [ModerationEndpointsTests.java](../../identity-service/src/test/java/com/example/identity_service/controller/ModerationEndpointsTests.java) | Xem [identity.md](identity.md#phạm-vi-sửa-và-bằng-chứng-hiện-trạng): cần đối chiếu lại `ModerationService` và tích hợp Order/Finance thật theo contract nghĩa vụ/J7 của Thẻ 15. |
| **Product** | [ProductAdminController.java](../../product-service/src/main/java/com/example/product_service/product/controller/ProductAdminController.java), [CategoryAdminController.java](../../product-service/src/main/java/com/example/product_service/category/controller/CategoryAdminController.java), [AdminProductResponse.java](../../product-service/src/main/java/com/example/product_service/product/dto/response/AdminProductResponse.java), [CategoryAdminResponse.java](../../product-service/src/main/java/com/example/product_service/category/dto/CategoryAdminResponse.java) | [ProductServiceImplTests.java](../../product-service/src/test/java/com/example/product_service/product/service/ProductServiceImplTests.java) | `AdminAuditLog` (G-12) đã có: [AdminAuditTrail.java](../../product-service/src/main/java/com/example/product_service/common/AdminAuditTrail.java), migration `V6__admin_audit_log.sql`, ghi cùng transaction cho gỡ/khôi phục sản phẩm và CRUD danh mục; test [AdminAuditPostgresTests.java](../../product-service/src/test/java/com/example/product_service/admin/AdminAuditPostgresTests.java) pass trên PostgreSQL 16. |
| **Order** | [OrderReadController.java](../../order-service/src/main/java/com/example/order_service/controller/OrderReadController.java), [CollectionReviewInternalController.java](../../order-service/src/main/java/com/example/order_service/controller/CollectionReviewInternalController.java), [AccountObligationsInternalController.java](../../order-service/src/main/java/com/example/order_service/controller/AccountObligationsInternalController.java), [OrderAdminIdentityClient.java](../../order-service/src/main/java/com/example/order_service/client/OrderAdminIdentityClient.java) | [OrderReadPostgresTests.java](../../order-service/src/test/java/com/example/order_service/OrderReadPostgresTests.java) (gồm `GET /orders/admin/stats`: cửa sổ GMT+7, hàng chờ quá hạn, `400`/`403`); các suite còn lại chưa rà | `GET /orders/admin/stats` đã triển khai theo quyết định ở [checkout-orders.md](checkout-orders.md#chênh-lệch-đề-xuất-và-câu-hỏi-còn-mở). Cần kiểm chứng end-to-end với Identity (obligations) và Payment (`mark-handled`). |
| **Payment** | [PaymentReadController.java](../../payment-service/src/main/java/com/example/payment_service/controller/PaymentReadController.java) | [PaymentAdminReviewHttpTests.java](../../payment-service/src/test/java/com/example/payment_service/PaymentAdminReviewHttpTests.java) | Cần kiểm chứng đầy đủ các kịch bản `UC-E08` và `operations:annotate`. |
| **Finance** | [FinanceAdminController.java](../../finance-service/src/main/java/com/example/finance_service/controller/FinanceAdminController.java), [FinanceAdminIdentityClient.java](../../finance-service/src/main/java/com/example/finance_service/client/FinanceAdminIdentityClient.java) | Chưa rà toàn bộ suite trong phiên này | Cần đối chiếu với `UC-E02` (`reconciliation`, `summary`) và `UC-E08` (wallets/withdrawals/settlements). |

---

## 7. Liên kết nhanh trong Harness

- **Điều hướng & quy trình:** [docs/README.md](../README.md) · [docs/WORKFLOW.md](../WORKFLOW.md) · [docs/engineering.md](../engineering.md)
- **Hồ sơ domain liên quan:** [identity.md](identity.md) · [catalog.md](catalog.md) · [checkout-orders.md](checkout-orders.md) · [payments.md](payments.md) · [finance.md](finance.md) · [notifications.md](notifications.md)
- **Tài liệu nguồn hiệu lực:** [FRD v5.5](FRD.md) · [API v1.1](api_specs.md) · [Database v5.1](database.md) · [SAD v1.1](software-architecture.md) · [System Architecture](system-architecture.md)
- **Quyết định & tham số:** [coverage.md](coverage.md) · [parameters.md](parameters.md) · [0001 — Refresh cookie & Origin](../decisions/0001-refresh-cookie-va-origin.md) · [0003 — Một phiên refresh trên User](../decisions/0003-mot-phien-refresh-tren-user.md)
