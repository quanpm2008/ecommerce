# Kiểm thử hiệu năng Ecommerce

Bộ test chạy qua API Gateway với Grafana k6. Dữ liệu được chuẩn bị bằng API công khai trên môi trường QA riêng; xác nhận thu tiền chỉ qua Payment Simulator. Cùng source chạy được trên Docker local và backend AWS ECS/Fargate. Python 3 chỉ dùng để chuẩn bị fixture (thư viện chuẩn, không cài package).

**Kiểm chứng local 22/12/2026:** Baseline 16/16, Concurrency 11/11, Mixed 2.281/2.281 và Stress 6.015/6.015 hành trình hoàn thành. Tất cả request có HTTP/kết quả nghiệp vụ đúng kỳ vọng; Stress vượt ngưỡng p95 của Pay tại 150 và 200 VUs, đồng thời thời gian từ xác nhận Simulator đến Order cập nhật trạng thái có p95 36,4 giây. Đây là dữ liệu chẩn đoán của lượt giữ tải rút ngắn. Xem thông số thực tế, CPU/DB và đường dẫn báo cáo trong [nhật ký kiểm thử](../docs/plans/active/system-performance-audit.md#bộ-k6-local-và-ecsfargate-đã-duyệt-ngày-22122026).

## Bốn kịch bản

| `SCENARIO` | Tải mặc định | Nội dung và tiêu chí |
| --- | --- | --- |
| `baseline` | 1 VU, 3 phút | Luân phiên Catalog, tài khoản, thêm/sửa giỏ, thanh toán CART thành công/thất bại và BUY_NOW thành công. Tất cả thao tác hợp lệ; ở 1 VU đối chiếu tồn kho tuyệt đối trước/sau thanh toán. Đo p50/p95/p99, số mẫu và thời gian checkout. |
| `mixed` | Ramp 30s, giữ 10/20/50 VUs mỗi mức 3 phút, hạ tải 30s | Dùng tài khoản riêng theo VU, luân phiên đọc và ghi, thực sự gọi Pay và xác nhận giả lập. Mục tiêu ban đầu ít nhất 99% hành trình hoàn tất, lỗi HTTP ngoài kỳ vọng dưới 1%. |
| `stress` | Ramp 30s, giữ 50/100/150/200 VUs mỗi mức 2 phút, hạ tải 30s | Cùng hành trình Mixed, tăng tải để tìm mức p95 và lỗi tăng, throughput bắt đầu chững, service hoặc tầng kết nối chịu áp lực. Threshold fail là bằng chứng cần điều tra. |
| `concurrency` | 10 khách, sản phẩm 5 chiếc và một khách độc lập kiểm tra replay | Chuẩn bị quote trước, dùng mốc thời gian chung để gửi Pay cạnh tranh tồn, thanh toán những phiên thắng. Chính xác 5 phiên được chấp nhận, 5 `409 CHECKOUT_ITEMS_INVALID`, cùng key hai request chỉ một checkout, key cũ/payload khác trả `409 IDEMPOTENCY_KEY_REUSED`, xác nhận lại chỉ một Payment. Đối chiếu tồn Seller sau lượt test. 100% ca phải đúng kết quả nghiệp vụ. |

Cơ sở chọn tải là [đợt đo local 22/12](../docs/plans/active/system-performance-audit.md#điều-chỉnh-pool-và-đo-tải-local-ngày-22122026): Catalog 200 VUs p95 133 ms; Checkout Preview ở 50 VUs đạt, từ 100 VUs vượt 1 giây cho preview và 200 VUs có 5,12% lỗi. Vì vậy 50, 100 và 200 là các mốc cần đo lại; 150 nằm giữa hai mốc để khoanh vùng. Các mức và thời lượng này là giả định chẩn đoán ban đầu; tăng thời lượng và lặp lại nếu số mẫu ít. Trên AWS mỗi đoạn giữ tải nên ít nhất vài phút để bao phủ các cửa sổ CloudWatch một phút.

Mixed/Stress chọn hành trình ban đầu theo tỷ trọng 70% duyệt sản phẩm, 15% đọc tài khoản, 10% giỏ hàng, 5% mua hàng (trong hành trình mua, khoảng 5% chủ đích từ chối ở Simulator). Mỗi hành trình gồm nhiều request, vì vậy tỷ trọng thực ở Gateway đo bằng `http_reqs{phase:measure,journey:...}`, có thể cần điều chỉnh theo [NFR](../docs/NFR.md) và lưu lượng thật. k6 chạy VU với think time 1 giây, nên RPS là kết quả đo, không đồng nhất với VU. Poll checkout dùng 2 giây giữa các lần, timeout chờ 45 giây kế thừa bài QA đã xác minh. Lệnh Pay dùng UUID idempotency, không tự tạo checkout mới sau timeout.

## 1. Local — chuẩn bị stack và fixture

Chạy từ thư mục gốc repo. Cần Docker Compose, k6 (đã kiểm chứng v1.4.2), Python 3 và `.env` chứa các credential nội bộ theo `.env.example`. [compose.load.yaml](../compose.load.yaml) dùng PostgreSQL riêng, Gateway `28081`, Simulator `28089` và pool QA theo service, tách khỏi stack dev Supabase. Chỉ đặt các biến giới hạn bên dưới trên stack test, để đăng ký và đăng nhập fixture theo lô. Identity mặc định chỉ cho phép 10 lượt đăng ký/giờ/IP và 10 login/phút/IP. Gateway sensitive mặc định 10/phút/IP. Giữ rate limit production khi đánh giá bảo vệ tại biên.

PowerShell:

```powershell
$env:LOAD_ADMIN_EMAIL = 'perf-admin@example.test'
$env:LOAD_ADMIN_PASSWORD = [System.Net.NetworkCredential]::new('', (Read-Host 'QA admin password' -AsSecureString)).Password
$env:LOAD_GATEWAY_SENSITIVE_LIMIT = '600'
$env:LOAD_IDENTITY_LOGIN_LIMIT = '600'
$env:LOAD_IDENTITY_REGISTER_LIMIT = '300'
docker compose -p ecommerce-load -f compose.yaml -f compose.load.yaml up -d --wait database
docker compose -p ecommerce-load -f compose.yaml -f compose.load.yaml up -d database object-storage discovery-service gateway-service identity-service product-service order-service cart-service payment-service payment-simulator finance-service kafka sqs opensearch
curl.exe -fsS http://127.0.0.1:28081/api/v1/categories
curl.exe -fsS http://127.0.0.1:28081/api/v1/identity/regions/provinces
curl.exe -fsS http://127.0.0.1:28089/__sim/health

$env:TEST_ENV = 'local'
$env:ALLOW_TEST_WRITES = '1'
$env:BASE_URL = 'http://127.0.0.1:28081'
$env:SIMULATOR_URL = 'http://localhost:28089'
$env:ADMIN_EMAIL = $env:LOAD_ADMIN_EMAIL
$env:ADMIN_PASSWORD = $env:LOAD_ADMIN_PASSWORD
$env:TEST_PASSWORD = [System.Net.NetworkCredential]::new('', (Read-Host 'Password for synthetic users' -AsSecureString)).Password
$resultDir = Join-Path $PWD ('performance-tests/results/' + (Get-Date -Format 'yyyyMMdd-HHmmss'))
New-Item -ItemType Directory -Path $resultDir -Force | Out-Null
python .\performance-tests\prepare.py --customers 200 --output "$resultDir/fixtures.json"
$env:FIXTURES_FILE = (Resolve-Path "$resultDir/fixtures.json").Path
```

Fixture mặc định gồm 3 sản phẩm thường (5.000 chiếc mỗi sản phẩm), 1 sản phẩm tranh tồn có 5 chiếc, 1 sản phẩm replay có 1 chiếc, một Seller được duyệt và số Customer có địa chỉ tương ứng. `--customers 50` đủ cho Mixed mặc định, `--customers 200` cho Stress mặc định. Riêng Concurrency cần ít nhất `2 * --race-stock + 1` Customer để kiểm tra tranh tồn và replay. Sản phẩm và tài khoản mới sử dụng tên riêng `perf-...@example.test`. Manifest lưu ID và email thử, không lưu mật khẩu/access token. k6 đăng nhập ngoài cửa sổ đo, dùng token riêng mỗi VU. Token Identity hiện có TTL 15 phút; chia các lượt đo dài thành từng lần chạy mới và bảo đảm token còn hiệu lực. `AUTH_PAUSE_SECONDS` điều chỉnh nhịp chuẩn bị/đăng nhập; nếu gặp 429, kiểm tra giới hạn Gateway và Identity của QA trước khi tiếp tục. Chỉ dùng manifest khớp đúng các origin đã xác nhận. Nếu một lần tạo dữ liệu dở dang, chọn manifest mới; không hủy/xóa dữ liệu ngoài fixture.

Khi dùng Docker Desktop Windows và cổng bind `127.0.0.1`, ưu tiên địa chỉ IPv4 cho Gateway để tránh thời gian fallback từ IPv6. Giá trị Simulator phải khớp origin được trả trong link thanh toán. Nếu prepare trả 503 ngay sau khi khởi động, đợi Eureka và service sẵn sàng rồi xem log; kiểm tra `ORDER_CHECKOUT_DELIVERY_ENABLED`, queue URL, các token liên service, khóa quote và Simulator webhook.

## 2. Chạy và xuất báo cáo

```powershell
$env:K6_WEB_DASHBOARD = 'true'
$env:K6_WEB_DASHBOARD_PORT = '-1'
$env:K6_WEB_DASHBOARD_OPEN = 'false'
$env:K6_WEB_DASHBOARD_PERIOD = '1s'

foreach ($scenario in @('baseline', 'mixed', 'stress', 'concurrency')) {
    $env:SCENARIO = $scenario
    $env:K6_WEB_DASHBOARD_EXPORT = "$resultDir/$scenario.html"
    k6 run --summary-export "$resultDir/$scenario.json" .\performance-tests\test.js
    Write-Host "$scenario exit=$LASTEXITCODE"
}
```

Mỗi lượt tạo báo cáo HTML và summary JSON; k6 exit `99` nếu có threshold không đạt. Nếu chạy lại `concurrency`, dùng fixture mới vì hai sản phẩm dành riêng đã được tiêu thụ. Baseline/Mixed/Stress có thể dùng chung manifest khi vẫn còn tồn đủ và không còn phiên checkout đang chờ từ lần trước. Kết quả trong `performance-tests/results/` được Git bỏ qua. Nếu muốn mở dashboard trực tiếp, đặt `K6_WEB_DASHBOARD_PORT=5665` và `K6_WEB_DASHBOARD_OPEN=true`, vào `http://localhost:5665`. Đóng tab dashboard sau khi lượt chạy kết thúc để k6 thoát. [Web dashboard k6](https://grafana.com/docs/k6/latest/results-output/web-dashboard/).

Để kiểm chứng nhanh một kịch bản:

```powershell
k6 run -e SCENARIO=baseline -e DURATION=60s .\performance-tests\test.js
k6 run -e SCENARIO=mixed -e VUS=10 -e DURATION=20s -e RAMP_DURATION=5s .\performance-tests\test.js
k6 run -e SCENARIO=stress -e VUS=50 -e DURATION=20s -e RAMP_DURATION=5s .\performance-tests\test.js
```

`VUS` là đỉnh tải (Mixed chia 20/40/100%, Stress chia 25/50/75/100%). `DURATION` là thời gian giữ từng mức. `THINK_SECONDS` mặc định 1. `POLL_TIMEOUT_SECONDS` mặc định 45. Concurrency lấy số người từ tồn race trong manifest. Không ghi đè VU của concurrency. Mặc định Local sử dụng ngưỡng chẩn đoán theo từng API để so với bài đã chạy, ví dụ catalog/search 500 ms, detail/preview/pay 1 s. Bật `NFR_THRESHOLDS=1` để đối chiếu các mục tiêu NFR cho nhóm API có trong script (Catalog/Search 100 ms, đọc xác thực 120 ms, Checkout 300 ms, lỗi HTTP dưới 0,1%). Đây mới là kiểm tra tập luồng khách hàng; nghiệm thu chính thức 1.000 req/s trong 15 phút yêu cầu dataset ≥10.000 sản phẩm, thêm các nhóm lưu lượng còn thiếu và điều chỉnh tỷ trọng theo request thực.

Sau khi hoàn tất, dừng đúng project QA (`docker compose -p ecommerce-load -f compose.yaml -f compose.load.yaml stop`). Volume test được giữ để đối chiếu và tái sử dụng. Bỏ biến môi trường chứa mật khẩu/token sau phiên làm việc.

## 3. AWS ECS/Fargate — dùng chung bộ script

Từ máy chạy k6 có kết nối tới Gateway và Payment Simulator của **staging được phép tạo giao dịch thử**, đặt cùng các biến như bước local và thay:

```powershell
$env:TEST_ENV = 'aws-test'
$env:BASE_URL = 'https://d3ovydgp2s4zbn.cloudfront.net'
$env:SIMULATOR_URL = 'https://d3ovydgp2s4zbn.cloudfront.net'
# ALLOW_TEST_WRITES, ADMIN_EMAIL, ADMIN_PASSWORD, TEST_PASSWORD từ phiên test đã phê duyệt.
# Tạo manifest mới bằng prepare.py với dữ liệu và tài khoản của staging.
```

`https://d3ovydgp2s4zbn.cloudfront.net` là Gateway mặc định khi `TEST_ENV=aws-test`; mặc định Simulator sử dụng cùng origin, có thể ghi đè `BASE_URL` và `SIMULATOR_URL` cho staging khác. Đã kiểm tra GET `/api/v1/categories` và `/api/v1/products?size=1` trả HTTP 200 JSON, `/api/v1/cart` trả 401 khi thiếu token. Cả hai API công khai có `X-Cache: Miss from cloudfront` và `Cache-Control: no-store` trong lần kiểm tra. GET `/pay/<token-không-tồn-tại>` trả HTTP 404 HTML với nội dung “Không tìm thấy phiên thanh toán giả lập”, khớp renderer Simulator trong source. `/__sim/health` trên CloudFront trả 404; đây là route điều khiển riêng. Bước preflight AWS kiểm tra chữ ký trang `/pay/` an toàn với token ngẫu nhiên, còn Local vẫn kiểm tra `/__sim/health`. Khi thực hiện Pay, script kiểm tra link thật thuộc chính xác origin Simulator trước khi gửi Confirm.

Bắt đầu bằng baseline trước khi tăng tải. `ALLOW_AWS_STRESS=1` bắt buộc cho Stress hoặc hơn 50 VUs trên AWS và chỉ đặt sau khi lượt tải đó được phê duyệt. Không dùng fixture local cho AWS; script xác minh origin Gateway/Simulator và manifest trước khi thực hiện ghi, kiểm tra link payment thuộc Simulator đã khai báo trước khi xác nhận. Cấu hình staging cần cho phép chuẩn bị số tài khoản dự kiến, có Simulator riêng, DB test và hàng đợi checkout hoạt động. Nếu đã có fixture, dùng manifest staging tương ứng với mật khẩu test; hạn chế rate limit theo IP có thể cần cấu hình được duyệt hoặc workload nhiều nguồn phát tải. Không bỏ qua 429 hay giả mạo header IP để tăng throughput. Chạy k6 trên máy riêng (hoặc runner trong VPC khi Gateway private) để CPU/RAM của máy tạo tải không tranh với ECS service. Không cần triển khai controller đo tải, CloudWatch exporter hoặc hạ tầng Grafana bổ sung chỉ để chạy bộ này.

## 4. Đọc kết quả và khoanh vùng nghẽn

| Chỉ số k6 | Ý nghĩa |
| --- | --- |
| `http_reqs{phase:measure}` | Request/s đo nghiệp vụ. Tổng `http_reqs` gồm cả setup/verify. Chia theo `journey` để hiệu chỉnh workload trên request thực. |
| `api_latency{name:...}` | p50/p95/p99 từ phản hồi 2xx của từng API. Xem số mẫu; dữ liệu trống không phải latency bằng 0. |
| `login_latency` | Thời gian đăng nhập fixture trong setup (trước tải nghiệp vụ). Đánh giá riêng để tránh tính việc cấp token hàng loạt vào Mixed/Stress. |
| `http_req_failed{phase:measure}` | Lỗi transport hoặc HTTP ngoài kỳ vọng. `409` tồn kho/idempotency chỉ được chấp nhận ở ca phù hợp và vẫn phải đúng mã lỗi. |
| `business_started`, `business_finished`, `business_successes`, `business_completed` | Tỷ lệ hoàn thành nghiệp vụ. So started/finished để phát hiện việc bị ngắt giữa chừng. Thanh toán bị từ chối chủ đích chỉ đạt khi đúng trạng thái và tồn/giỏ tương ứng. |
| `business_duration`, `checkout_link_ready`, `checkout_outcome_visible` | Thời gian hành trình, từ Pay đến lúc thấy link, từ Confirm đến Order terminal. Hai Trend checkout có cả thời gian polling. |
| `race_accepted`, `race_rejected` | Phải đúng lượng hàng trong ca tranh chấp. Inventory cuối phải đúng cả on-hand/reserved/available. |

Mixed/Stress xuất submetric `stage:hold-10`, `stage:hold-50`, `stage:hold-100`... cho throughput, p95, error rate, business completion, latency các endpoint trọng điểm và thời gian chờ link/kết quả thanh toán. Tính throughput từng mức xấp xỉ bằng `http_reqs{phase:measure,stage:hold-N}.count / số giây giữ mức`; trường `rate` trong summary k6 dùng thời lượng tổng lượt test. Nhãn stage xác định theo lúc bắt đầu hành trình; hành trình đang xử lý có thể kết thúc khi đã chuyển giai đoạn. Đối chiếu thêm biểu đồ theo thời gian của HTML và log để phân tích lúc chuyển mức.

Trên AWS, lưu mốc thời gian bắt đầu/kết thúc UTC, task count, CPU/RAM mỗi task, phiên bản image, cấu hình pool/rate limit và workload trước khi so sánh:

1. CloudWatch → Metrics → ECS → `ClusterName, ServiceName`; chọn CPUUtilization và MemoryUtilization của Gateway, Identity, Product, Order, Cart, Payment và Finance (mỗi điểm 1 phút). Đối chiếu average/max với p95 từ k6. Nếu cần theo task, dùng Container Insights đã được cấu hình cho staging. [ECS CloudWatch metrics](https://docs.aws.amazon.com/AmazonECS/latest/developerguide/available-metrics.html).
2. Nếu Gateway đứng sau ALB, xem `RequestCount` (Sum/60 để ước tính request/s), `TargetResponseTime` (p95), `HTTPCode_Target_5XX_Count`, `HTTPCode_ELB_5XX_Count` và `TargetConnectionErrorCount`. Tách lỗi LB khỏi lỗi downstream. Kiểm tra cách Gateway nhận IP khi đi qua ALB; hiện limiter đọc socket IP. [ALB CloudWatch metrics](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/load-balancer-cloudwatch-metrics.html).
3. CloudWatch Logs Insights, lọc log audit theo `X-Request-Id` từ terminal k6 và khoảng thời gian stage. Đối chiếu status/duration của Gateway, API nghiệp vụ và các lời gọi nội bộ. Ví dụ p95 Order tăng đồng thời `authorization-context`/Product batch chậm, CPU Identity cao là dấu hiệu điều tra các đường gọi đó. CPU thấp và p95 cao cần quan sát thêm thời gian chờ pool, lock, RTT và queue.
4. DB: xem số kết nối đang mở và giới hạn pooler, Hikari active/pending/acquire nếu service đã xuất metrics, thời gian query/lock; với RDS có thể xem `DatabaseConnections`, CPU và latency DB. Không coi tổng số connection mở bằng số request đang bị nghẽn. Hiện Product đã có cấu hình Prometheus nhưng cần image mới chứa dependency tương ứng.
5. Thanh toán: nếu Pay nhanh, link/kết quả chậm thì kiểm tra outbox/inbox, lag Kafka, độ sâu SQS và retry, cùng mốc trong log Payment/Order/Simulator. Nếu throughput không tăng khi thêm VU và lỗi/latency tăng, đánh dấu mức tải trước đó làm ứng viên tải bền vững rồi lặp lại lâu hơn. Kiểm tra CPU/RAM/network của máy tạo tải trước khi kết luận backend bão hòa.

Tài liệu về baseline trước đây: [system-performance-audit.md](../docs/plans/active/system-performance-audit.md). Kết quả của các bài chẩn đoán ngắn không đại diện cho giới hạn chính thức trên AWS.
