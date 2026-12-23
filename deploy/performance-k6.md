# Kiểm thử hiệu năng backend với k6

[performance.js](performance.js) gửi request vào Gateway và đo thời gian theo từng API. Luồng checkout gửi preview và đọc sổ địa chỉ song song giống frontend, đồng thời đo thời gian từ lúc gửi đến khi cả hai phản hồi sẵn sàng.

## Kịch bản

| Luồng | Request và kiểm tra | Lỗi cần phát hiện |
| --- | --- | --- |
| `catalog` | Danh mục, catalog 20 sản phẩm, tìm có kết quả, chi tiết đúng sản phẩm, đánh giá, liên quan và địa giới. Smoke thêm tìm không có kết quả, sản phẩm không tồn tại và Cart chưa đăng nhập. | Mất kết quả tìm kiếm, sai sản phẩm, payload thiếu dữ liệu, 404/401 sai hợp đồng, Product/Identity/Order chậm hoặc lỗi. |
| `customer` | Tóm tắt giỏ, giỏ, sổ địa chỉ, danh sách đơn, thông báo chưa đọc và phiên đang chờ. Có thể truyền ID phiên đã tạo. | Bộ đếm sai định dạng, payload phân trang thiếu, lỗi xác thực, lỗi tải giỏ hay polling phiên chậm. |
| `checkout` | Mua ngay và giỏ hàng. Kiểm tra có quote hợp lệ, các sản phẩm và số lượng đúng, mỗi Seller có một nhóm, tổng từng dòng/nhóm đúng, địa chỉ mặc định tồn tại trong sổ. Smoke thêm payload số lượng 0 phải trả 400. | HTTP 200 nhưng không thể đặt hàng, sai tổng tiền, sai địa chỉ, lỗi gọi service liên quan hoặc preview không đạt ngưỡng. |
| `admin` | Danh sách đơn, thống kê Order, tổng hợp Payment và số dư Finance. Mặc định khoảng 7 ngày gần nhất theo GMT+7 cho API cần ngày. | Phân trang, bộ đếm thiếu, lỗi chéo Order–Identity–Payment–Finance và truy vấn tổng hợp chậm. |
| `mixed` | Trộn catalog với các lượt đọc Customer và checkout preview. Chi tiết sản phẩm được gọi thường xuyên hơn các lượt đọc còn lại. | Độ trễ và lỗi chỉ xuất hiện khi nhiều service làm việc cùng lúc, chẳng hạn tranh kết nối DB hoặc hết VU. |

Luồng mặc định là `catalog`, có thể chạy trên backend dev hiện tại. Dùng tài khoản thử nghiệm cho các luồng xác thực. GET giỏ có thể tự loại sản phẩm ngừng bán theo nghiệp vụ hiện hành. Checkout trong `performance.js` đo bước xem trước. Bài đặt hàng và thanh toán dùng script riêng trên stack QA với Payment Simulator.

## Đo đặt hàng và thanh toán trên QA

Chạy một giao dịch mỗi lượt. Script lấy báo giá, gọi Pay, chờ link, gửi lại Pay với cùng khóa idempotency, xác nhận trên Simulator và chờ Order cập nhật. Gửi xác nhận lần hai để kiểm tra Simulator giữ nguyên giao dịch cũ.

| Ca | Kết quả kỳ vọng |
| --- | --- |
| `SUCCESS` | Phiên chuyển sang `PAID`, số tiền giữ nguyên và link thanh toán biến mất. |
| `FAILED` | Phiên chuyển sang `CLOSED` với lý do `PAYMENT_FAILED` và link thanh toán biến mất. |

Dùng stack QA có DB riêng, worker checkout đã bật, Simulator trả link theo đúng địa chỉ QA, và Customer thử nghiệm có địa chỉ, số điện thoại, sản phẩm còn hàng và chưa có phiên chờ. Ví dụ bên dưới dùng cổng Gateway QA 28081 và Simulator QA 28089.

```powershell
$env:PERF_QA_GATEWAY = 'http://localhost:28081'
$env:PERF_QA_SIMULATOR = 'http://localhost:28089'
$env:PERF_ALLOW_QA_WRITES = '1'
$token = Read-Host 'Access token Customer QA' -AsSecureString
$env:PERF_CUSTOMER_TOKEN = [System.Net.NetworkCredential]::new('', $token).Password
Remove-Variable token
$env:PERF_CHECKOUT_SOURCE = 'buy_now'
$env:PERF_PRODUCT_ID = 'UUID-san-pham-QA'
$env:PERF_PAYMENT_OUTCOME = 'SUCCESS'
$env:K6_WEB_DASHBOARD = 'true'
k6 run .\deploy\performance-payment.js
Remove-Item Env:PERF_ALLOW_QA_WRITES, Env:PERF_CUSTOMER_TOKEN
```

Để thử từ giỏ, đặt `PERF_CHECKOUT_SOURCE=cart` và `PERF_CART_ITEM_IDS` bằng danh sách UUID dòng giỏ phân cách bằng dấu phẩy. Để thử từ chối thanh toán, đặt `PERF_PAYMENT_OUTCOME=FAILED` trong lượt riêng. Script tạo đơn và giao dịch thử lưu trên QA. Đối chiếu tồn kho và dữ liệu hoàn tiền bằng kiểm thử riêng.

`checkout_link_ready` đo từ lúc gửi Pay tới khi thấy link, còn `checkout_outcome_visible` đo từ lúc gửi xác nhận Simulator tới khi thấy trạng thái cuối ở Order. Hai chỉ số tính cả khoảng chờ giữa các lượt poll. Dashboard dùng cổng 5665 như bài k6 chính.

Chế độ chạy của `performance.js`:

- `smoke` mặc định chạy một VU, ba vòng. Mỗi vòng đi qua tất cả case được chọn, gồm ca lỗi kỳ vọng. Script yêu cầu từng API có phản hồi hợp lệ.
- `load` tăng dần số lượt gọi theo lịch cố định, giữ ở đỉnh rồi hạ. Mặc định đỉnh **30 lượt mỗi 10 giây**, bốn giai đoạn 60 giây và 15 giây hạ tải. Một lượt checkout tạo hai HTTP request song song. Chạy smoke trước khi tăng tải. Gateway hiện giới hạn mặc định 300 request/phút/IP cho nhóm API thường.
- Khi đặt `PERF_VUS`, cả ba profile chạy số VU cố định. Profile `stress` mặc định 100 VUs. Xem bài so sánh local bên dưới.

## Chạy trên PowerShell và mở dashboard

### So sánh các mức người dùng đồng thời trên local

#### Cấu hình pool và môi trường tải riêng

[compose.load.yaml](../compose.load.yaml) dành cho một project Docker local có PostgreSQL riêng. Compose dev mặc định giữ pool 1/service trên DB dùng chung. Overlay production cấu hình pool theo bảng bên dưới khi không truyền biến ghi đè; áp dụng cùng cấu hình tối đa trong stack tải riêng. Đặt `DB_POOL_SIZE` để ghi đè mặc định chung trong dev/production hoặc dùng `{SERVICE}_DB_POOL_SIZE` để chỉnh từng service (ví dụ `PRODUCT_DB_POOL_SIZE`).

| Service | Pool tối đa đề xuất ban đầu (mỗi instance) |
| --- | ---: |
| Product | 12 |
| Order | 10 |
| Identity | 8 |
| Cart, Payment | 6 mỗi service |
| Finance, Notification, Assistant | 5 mỗi service |
| Simulator | 2 |

Tổng trần runtime là 59 kết nối cho một instance mỗi service; cần cộng kết nối Flyway, quản trị, monitoring và replica chạy đồng thời. Cấu hình dành cho DB có đủ ngân sách, ví dụ PostgreSQL riêng với `max_connections=100`. Không dùng mặc định này cho Supabase Session Pooler gói giới hạn 15 kết nối. Xác minh giới hạn DB thực tế trước khi triển khai, và điều chỉnh theo số connection đang hoạt động, thời gian chờ Hikari và throughput.

Khởi động môi trường tải với project riêng, từ thư mục gốc (cần `.env` chứa cấu hình nội bộ hợp lệ và dữ liệu fixture, xem phần kịch bản). Gateway QA chỉ nghe loopback `28081`; Product metrics port `28087`; Simulator `28089`. PostgreSQL và broker nằm trong network của project. Rate limit thường của Gateway QA mặc định 60.000 token/phút/IP để tạo tải từ một máy; production giữ chính sách NFR-SCAL-03. Nếu DB mới trống, đặt `LOAD_ADMIN_EMAIL` và `LOAD_ADMIN_PASSWORD` cho Admin QA trước khi khởi động Identity, rồi tạo Seller được duyệt và sản phẩm bán được qua API trước bài Catalog.

```powershell
docker compose -p ecommerce-load -f compose.yaml -f compose.load.yaml up -d --wait database
docker compose -p ecommerce-load -f compose.yaml -f compose.load.yaml up -d
curl.exe -fsS http://localhost:28081/api/v1/categories
.\deploy\performance-local.ps1 -BaseUrl http://127.0.0.1:28081
```

Để tạo baseline trên cùng môi trường, đặt `$env:LOAD_DB_POOL_SIZE = '1'` rồi chạy lại `docker compose ... up -d` với hai file trên. Sau đó bỏ biến (`Remove-Item Env:LOAD_DB_POOL_SIZE`) và dùng lại `up -d` để so sánh cấu hình theo service. Giữ cùng dữ liệu, thời lượng, nhịp nghỉ và cấu hình Gateway. Dừng riêng stack bằng `docker compose -p ecommerce-load -f compose.yaml -f compose.load.yaml stop` sau khi hoàn tất. Cấu hình local giữ min-idle=0 và idle timeout 10 giây để so sánh riêng maximum pool size. Production mặc định min-idle=1 và idle timeout 5 phút nhằm giữ kết nối qua các khoảng nghỉ ngắn. Cần đo lại trên AWS với cấu hình production. Các giới hạn LLM và auth vẫn có hiệu lực tương ứng với cấu hình môi trường.

#### Chạy các mức VU

`performance-local.ps1` chạy từng mức VU riêng biệt với cùng tập API, dữ liệu và thời gian đo. Trong mỗi lượt, một VU gửi một thao tác, đợi phản hồi, nghỉ mặc định 1 giây rồi tiếp tục. Với checkout, thao tác gồm hai request song song. Tổng request/giây phụ thuộc vào thời gian phản hồi; VU là người dùng ảo đang hoạt động đồng thời.

| Mức | VU đo lần lượt | Thời gian mỗi mức | Mục tiêu |
| --- | --- | --- | --- |
| Smoke | 1, 2 | 60s | Đường cơ sở, kiểm tra hợp đồng API |
| Load | 10, 20, 50 | 60s | Đo độ trễ, throughput và lỗi khi tăng đồng thời |
| Stress | 100, 200 | 60s | Tìm mức bắt đầu nghẽn, timeout hoặc bị giới hạn |

Các mức nghỉ 65 giây giữa các lượt theo cửa sổ rate limit mặc định. Trước khi chạy, xác nhận backend sẵn sàng và dùng DB/môi trường test được phép tạo tải. Chạy Smoke truyền thống trước để kiểm tra các ca lỗi 401/404/400 kỳ vọng. Bài so sánh dùng cùng tập API thành công ở mọi mức.

```powershell
# Kiểm tra hợp đồng trước
$env:PERF_FLOW = 'catalog'
$env:PERF_PROFILE = 'smoke'
k6 run .\deploy\performance.js

# Thử nhanh riêng Smoke, Load, Stress hoặc toàn bộ
.\deploy\performance-local.ps1 -Levels 1,2
.\deploy\performance-local.ps1 -Levels 10,20,50
.\deploy\performance-local.ps1 -Levels 50,100,200
.\deploy\performance-local.ps1
```

Có thể thêm `-Duration 30s`, `-ThinkSeconds 1`, `-Flow mixed` (cần token và fixture như phần dưới), `-OutputDirectory .\reports\local-run-01`, hoặc `-LiveDashboard` để mở http://localhost:5665 trong lúc chạy. Đóng dashboard trước khi chuyển mức. Mặc định runner chỉ xuất HTML, tránh chờ trình duyệt khi test tự động. Mỗi lượt lưu HTML, JSON, log và cập nhật `comparison.csv`, `comparison-by-api.csv` trong thư mục được in ra (mặc định dưới TEMP). Dùng cùng `PERF_PRODUCT_ID` và `PERF_SEARCH_TERM` nếu muốn cố định sản phẩm giữa các lần chạy. Runner tiếp tục các mức khi threshold fail (exit 99), giữ báo cáo và trả 99 nếu bất kỳ mức nào fail. Lỗi khởi tạo hoặc thực thi k6 dừng chuỗi.

So sánh p95/p99 của phản hồi hợp lệ theo từng API, số phản hồi hợp lệ mỗi giây, tổng request/giây, tỷ lệ lỗi (0–1), 429, 5xx và timeout. Nếu thiếu mẫu hợp lệ, latency có thể trống. `PERF_STRICT_LATENCY=1` bật ngưỡng chẩn đoán theo API. Kết quả local chưa đại diện cho thông số AWS.

Gateway mặc định giới hạn 300 request/phút/IP (xấp xỉ 5 request/giây). Với nhiều VU trên một máy, 429 có thể xuất hiện từ mức thấp. Đọc `HTTP429` riêng trước khi quy lỗi cho DB hoặc service. Để đo công suất backend vượt giới hạn này, dùng stack local/QA riêng với cấu hình rate limit phù hợp và ghi lại cấu hình cho từng lần đo. Script không tự thay đổi rate limit. Các luồng xác thực dùng token fixture chung nên phản ánh tải lặp trên một tài khoản. Bài so sánh này đo đọc và checkout preview; mua hàng/Pay thực thi giao dịch trên QA bằng `performance-payment.js` với một giao dịch mỗi lượt.

Chạy riêng một mức, không qua runner:

```powershell
k6 run -e PERF_FLOW=catalog -e PERF_PROFILE=load -e PERF_VUS=20 -e PERF_DURATION=60s .\deploy\performance.js
```

Khi không truyền `PERF_VUS`, `smoke` và `load` giữ cách chạy cũ. `stress` mặc định chạy 100 VUs trong 60 giây. Nên dùng `PERF_VUS` rõ ràng khi cần so sánh.

### Dashboard và bài tải theo arrival rate

Từ thư mục gốc backend, xác nhận k6 và Gateway hoạt động:

```powershell
k6 version
curl.exe -fsS http://localhost:8081/actuator/health
```

Bật dashboard, mở tự động trong trình duyệt và xuất báo cáo HTML:

```powershell
$env:K6_WEB_DASHBOARD = 'true'
$env:K6_WEB_DASHBOARD_PORT = '5665'
$env:K6_WEB_DASHBOARD_OPEN = 'true'
$env:K6_WEB_DASHBOARD_PERIOD = '5s'
$env:K6_WEB_DASHBOARD_EXPORT = "$env:TEMP\k6-catalog-smoke.html"
$env:PERF_PROFILE = 'smoke'
$env:PERF_FLOW = 'catalog'
$env:PERF_STRICT_LATENCY = '0'
k6 run .\deploy\performance.js
```

Dashboard ở [http://localhost:5665](http://localhost:5665). Nếu trình duyệt chưa tự mở, mở địa chỉ này trong lúc test chạy. Đóng tab dashboard sau khi kết thúc để k6 thoát. File HTML đã xuất mở được sau khi k6 kết thúc. Test rất ngắn có thể chưa đủ điểm để vẽ biểu đồ. Khi chạy tự động, đặt `K6_WEB_DASHBOARD_OPEN=false` và `K6_WEB_DASHBOARD_PORT=-1` để chỉ xuất báo cáo. [Tài liệu dashboard k6](https://grafana.com/docs/k6/latest/results-output/web-dashboard/)

Chạy tải tăng dần và yêu cầu k6 đánh trượt nếu vượt ngưỡng p95 chẩn đoán:

```powershell
$env:PERF_PROFILE = 'load'
$env:PERF_FLOW = 'catalog'
$env:PERF_STRICT_LATENCY = '1'
$env:K6_WEB_DASHBOARD_EXPORT = "$env:TEMP\k6-catalog-load.html"
k6 run .\deploy\performance.js
```

`PERF_RATE_PER_10S` đặt số lượt ở đỉnh. `PERF_STAGE_DURATION` đặt thời gian mỗi giai đoạn, ví dụ `20s` cho một lượt chẩn đoán ngắn. Tăng mẫu nếu muốn so p95/p99 ổn định. Ngưỡng trong script phục vụ chẩn đoán ở môi trường hiện tại. Mục tiêu chính thức theo nhóm API và tải nằm trong [NFR của dự án](../docs/NFR.md).

## Chạy luồng Customer, Checkout hoặc Admin

Đăng nhập bằng tài khoản thử nghiệm, lấy access token từ header Authorization của một request trong DevTools Network, rồi nhập **chỉ phần token** qua prompt PowerShell. Với checkout cần tài khoản có số điện thoại, địa chỉ, sản phẩm còn hàng và phiên chờ đã được xử lý. Nếu kiểm tra giỏ, hãy thêm trước sản phẩm còn hàng vào giỏ QA.

```powershell
$token = Read-Host 'Access token Customer QA' -AsSecureString
$env:PERF_CUSTOMER_TOKEN = [System.Net.NetworkCredential]::new('', $token).Password
Remove-Variable token
$env:PERF_FLOW = 'checkout'
$env:PERF_CHECKOUT_SOURCE = 'both'
$env:PERF_PROFILE = 'smoke'
$env:PERF_STRICT_LATENCY = '0'
$env:K6_WEB_DASHBOARD_EXPORT = "$env:TEMP\k6-checkout-smoke.html"
k6 run .\deploy\performance.js
Remove-Item Env:PERF_CUSTOMER_TOKEN
```

Các lựa chọn:

- Dùng `PERF_FLOW=customer` để đo đọc giỏ, đơn, thông báo và phiên. Đặt `PERF_CHECKOUT_SESSION_ID` nếu có một phiên thuộc tài khoản QA và cần đo API polling.
- Dùng `PERF_CHECKOUT_SOURCE=buy_now` nếu chỉ muốn đo Mua ngay, hoặc `cart` nếu chỉ đo từ giỏ.
- Dùng `PERF_PRODUCT_ID` và `PERF_SEARCH_TERM` để lặp lại phép đo trên cùng sản phẩm và từ khóa. Khi bỏ trống, script lấy sản phẩm từ catalog và dùng tên sản phẩm làm truy vấn tìm có kết quả.
- Với Admin, dùng cùng cách nhập token vào `$env:PERF_ADMIN_TOKEN`, chọn `PERF_FLOW=admin`, rồi xóa biến token sau khi chạy. Có thể đặt `PERF_FROM` và `PERF_TO` theo định dạng `YYYY-MM-DD` để giữ cùng khoảng dữ liệu.
- `PERF_BASE_URL` mặc định là `http://127.0.0.1:8081`. Khi đo tải lớn, dùng URL staging có dữ liệu riêng và chạy từ một máy tạo tải ổn định.

## Đọc kết quả và tìm service cần sửa

| Tín hiệu | Cách điều tra |
| --- | --- |
| `api_valid_duration{name:...}` | So p95 theo từng API trên cùng dữ liệu và mức tải. `api_valid_samples` cho biết có bao nhiêu mẫu thực sự đáp ứng hợp đồng để tránh hiểu sai do request lỗi trả về nhanh. |
| `checkout_page_ready` | Độ trễ khi cả preview và địa chỉ đã sẵn sàng. So `preview_buy_now`, `preview_cart` và `addresses` để tìm API giữ màn hình chờ. |
| `api_5xx` hoặc `api_transport_errors` | Lấy request ID trong terminal, dò Gateway và các service liên quan. Kiểm tra timeout upstream, log Hikari và PostgreSQL. |
| `api_429` | Đối chiếu rate limit Gateway, lưu lượng khác cùng IP và tốc độ k6 đang phát. |
| `api_invalid_body` hoặc `checkout_blocked_200` | HTTP thành công nhưng dữ liệu sai hợp đồng hoặc báo giá bị chặn. Kiểm tra dữ liệu fixture và kết quả nghiệp vụ bằng request ID. |
| `dropped_iterations` | k6 không phát đủ lượt đã lên lịch. Kiểm tra max VU của máy tạo tải, rồi đối chiếu lúc p95 và tỷ lệ lỗi tăng. |

```powershell
docker compose logs --since 15m gateway-service product-service identity-service order-service cart-service notification-service payment-service finance-service |
  Select-String 'DAN_REQUEST_ID_TU_LOG_K6_VAO_DAY'
```

Dashboard k6 cho thấy tín hiệu phía người gọi. Để xác nhận nguyên nhân DB, JVM hoặc queue, cần đối chiếu log và metrics server cùng khoảng thời gian. Nếu backend đã xuất Prometheus thì có thể so HTTP histogram, thời gian chờ lấy kết nối Hikari, CPU/JVM và độ sâu queue cùng lượt đo. [Chỉ số k6](https://grafana.com/docs/k6/latest/using-k6/metrics/reference/) · [Lượt bị bỏ của k6](https://grafana.com/docs/k6/latest/using-k6/scenarios/concepts/dropped-iterations/)

## Kết quả kiểm chứng ngày 16/12/2026

- Smoke catalog qua Gateway đạt 44/44 kiểm tra trên 22 request kịch bản, gồm 401 và 404 kỳ vọng.
- Lượt load catalog đạt 346/346 kiểm tra trên 173 request kịch bản. Đỉnh 3 lượt/giây, từng giai đoạn 20 giây. Không có 429, 5xx hay lượt bị bỏ. Chi tiết sản phẩm có p95 **1,86 giây** trên 22 mẫu, vượt ngưỡng chẩn đoán 1 giây, nên k6 trả exit code 99. P95 đánh giá sản phẩm là 821 ms và sản phẩm liên quan là 403 ms.
- Với request chậm nhất, Gateway ghi nhận **1.896 ms** và Product **1.891 ms**. Hai lượt Identity kiểm tra trạng thái Seller và đọc thông tin cửa hàng mất lần lượt **492 ms** và **316 ms**. Lượt Order đọc tồn kho mất **124 ms** và chồng thời gian với lượt đọc thông tin cửa hàng. Hãy ưu tiên kiểm tra hai lượt Identity nối tiếp rồi đo truy vấn và thời gian chờ kết nối bên Product. Chưa có số đo riêng để quy nguyên nhân còn lại về DB hay ứng dụng.
- Product hiện trả histogram HTTP và metrics Hikari ở cổng 8087 qua Actuator Prometheus. Một lần đọc sau test cho thấy maximum pool là 1 và pending là 0. Đây là ảnh chụp sau test. Cần scrape theo thời gian để xác định có chờ kết nối ở đỉnh tải hay không.
- Kịch bản checkout qua HTTP fixture tách biệt đạt 12/12 kiểm tra với payload đúng. Khi cố ý trả sai tổng tiền với HTTP 200, 429 ở sổ địa chỉ và 503 ở Cart preview, k6 xác định cả ba và trả exit code 99. Customer, Checkout và Admin vẫn cần token và dữ liệu thử nghiệm để đo trên stack thật.
