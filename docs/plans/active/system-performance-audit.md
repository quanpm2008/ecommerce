# Rà soát hiệu năng hệ thống

Ngày bắt đầu 16/12/2026. Trạng thái đang thực hiện.

## Kết quả cần đạt

Lập đường cơ sở cho các luồng chính, xác định điểm chậm có bằng chứng, sửa theo từng nhóm và đo lại với cùng dữ liệu. Giữ quy tắc nghiệp vụ, kiểm tra quyền hiện hành, hợp đồng public hiện có và xử lý lỗi của nguồn phụ thuộc.

Mục tiêu chính thức theo nhóm API nằm trong [NFR](../../NFR.md). Mốc dưới 1 giây cho checkout preview là mục tiêu của đợt tối ưu này. Điều kiện đo một người dùng và điều kiện tải mục tiêu 1.000 req/s là hai phép kiểm riêng.

## Cách đo

- Dùng k6 smoke và log thời gian hiện có. Từ thư mục gốc chạy `k6 run deploy/performance-smoke.js`. Kịch bản dùng URL Gateway localhost và đọc tuần tự 7 GET công khai. Các luồng ghi và thanh toán dùng tài khoản, đơn hàng và Payment Simulator trên môi trường thử nghiệm tách biệt. [Kịch bản k6 smoke](../../../deploy/performance-smoke.js)
- Khi so trước/sau, cố định dữ liệu, miền DB, route, số lần chạy và warm-up. Tách HTTP 2xx khỏi kết quả lỗi. Dùng luồng ít mẫu làm tín hiệu điều tra.
- Khi chạy tải trên staging, đối chiếu metrics HTTP theo route, HTTP nội bộ, Hikari pending/acquire, JVM/GC, queue và DB bằng Prometheus và Grafana. Chạy bằng image JRE và kiểm tra rate-limit cùng ngân sách kết nối trước khi tăng tải.

Các cổng Gateway, Cart, Product, Payment và Finance trả 404 khi kiểm tra trực tiếp đường dẫn Actuator Prometheus trên dev. Identity chặn 401 khi không có thông tin xác thực. Chưa có bộ thu metrics để nối số đo backend với lượt chạy k6.

## Số đo ban đầu

k6 v1.4.2 đã có trên máy. Gateway local với PostgreSQL Supabase hiện hành. Một VU, 15 lượt mỗi route, bỏ hai lượt đầu khỏi thống kê từng route, 105/105 request kịch bản trả 200. Đơn vị ms, n = 13 mỗi route.

| Route công khai | p50 | p95 | Max |
| --- | ---: | ---: | ---: |
| Danh mục | 176 | 263 | 291 |
| Catalog 20 sản phẩm | 132 | 303 | 363 |
| Tìm từ khóa không có kết quả | 26 | 40 | 42 |
| Chi tiết sản phẩm có dữ liệu | 1.260 | 1.610 | 1.610 |
| Sản phẩm liên quan | 116 | 243 | 252 |
| Tỉnh/thành | 257 | 469 | 603 |
| Phường/xã | 364 | 383 | 391 |

Lượt kiểm tra đầu sau thay đổi cũng trả 105/105. Hai lượt dùng cùng sản phẩm như đối chiếu trong log Gateway. Sau khi tách transaction và chạy đọc song song, chi tiết sản phẩm p50 1.040 ms, p95 1.210 ms. Tỉnh/thành p50/p95 169/177 ms và phường/xã 94/113 ms. Các route không sửa trực tiếp vẫn có dao động, như p95 related 243 → 257 ms.

Lượt cuối sau khi gộp thêm truy vấn đánh giá cũng đạt 105/105 và không có lỗi HTTP. Đơn vị ms. Đây là độ trễ quan sát với một VU, không phải SLO ở tải cao.

| Route | p50 trước → sau | p95 trước → sau |
| --- | ---: | ---: |
| Danh mục | 176 → 98 | 263 → 180 |
| Catalog 20 sản phẩm | 132 → 29 | 303 → 199 |
| Tìm không có kết quả | 26 → 22 | 40 → 37 |
| Chi tiết sản phẩm | 1.260 → 895 | 1.610 → 964 |
| Sản phẩm liên quan | 116 → 130 | 243 → 351 |
| Tỉnh/thành | 257 → 170 | 469 → 181 |
| Phường/xã | 364 → 161 | 383 → 248 |

Chưa quy kết chênh lệch ở các route không sửa trực tiếp. Related có p95 tăng ở lượt cuối và cần tăng mẫu để phân biệt dao động với hồi quy. Các lượt đo phường/xã cùng giảm so với ban đầu nhưng vẫn chênh lệch giữa hai lần sau sửa.

Log dev trong cửa sổ tối đa 90 phút chứa tải tự nhiên và các lượt thử cũ/mới. Thống kê bao gồm trạng thái lỗi và dùng để xếp thứ tự điều tra.

| Luồng | Mẫu | p50 / p95 (ms) | Kết quả HTTP |
| --- | ---: | ---: | --- |
| Checkout preview qua Gateway | 18 | 4.496 / 6.755 | 10 thành công, 8 lỗi 5xx |
| Checkout pay qua Gateway | 2 | 5.467 / 6.474 | 2 thành công |
| Payment tạo link nội bộ | 5 | 2.272 / 5.652 | 5 thành công |
| Order đọc checkout session qua Gateway | 12 | 1.764 / 2.804 | 12 thành công |
| Cart đọc giỏ qua Gateway | 3 | 2.847 / 5.126 | 3 thành công |
| Cart add qua Gateway | 3 | 3.963 / 4.812 | 3 thành công |
| Cart summary qua Gateway | 33 | 1.852 / 3.060 | 33 thành công |
| Identity đọc sổ địa chỉ qua Gateway | 12 | 3.164 / 3.761 | 12 thành công |
| Identity authorization-context nội bộ | 142 | 796 / 1.833 | 142 thành công |
| Thông báo chưa đọc qua Gateway | 39 | 1.576 / 2.512 | 39 thành công |
| Assistant chat qua Gateway | 9 | 2.232 / 7.265 | 9 thành công |
| Order account obligations nội bộ | 4 | 735 / 879 | 4 thành công, chưa tái tạo khách có nhiều phiên |

## Vấn đề, phương pháp và trạng thái

| Vấn đề | Phương pháp | Kết quả và giới hạn |
| --- | --- | --- |
| Chi tiết sản phẩm giữ kết nối DB khi gọi Identity và Order, đọc tuần tự tồn kho, đánh giá và cửa hàng | Bỏ transaction bao HTTP. Chạy các lượt đọc độc lập song song bằng cơ chế truyền ngữ cảnh request hiện có. Dùng lại phép tổng hợp một truy vấn cho điểm trung bình và số đánh giá. Giữ G-06 và chính sách đọc tồn của detail. | P95 1.610 → 1.210 → 964 ms. 12 test Product đạt, gồm ẩn sản phẩm không bán được, số lượng khả dụng và điểm đánh giá. |
| Tỉnh/thành và phường/xã đọc phiên bản, dữ liệu và kiểm tra tỉnh qua nhiều lượt DB | Gộp theo một câu SQL mỗi endpoint, cùng kiểm tra phiên bản nguồn và mã tỉnh. | Test địa giới đạt. Lượt đầu p95 tỉnh/thành 469 → 177 ms, phường/xã 383 → 113 ms. |
| Authorization-context đọc account, hai profile, role và permission tuần tự | Gộp account/profile trong một lượt, role/permission trong một lượt. Giữ JWT, phiên, authzVersion, quyền hiện hành và allowlist khi ban. | Kiểm thử Hibernate Statistics xác nhận hai câu SQL trên khách đang hoạt động. Các ca token hết hạn, thu hồi, bị ban, quyền live và hồ sơ Seller đều đạt. Chưa có so sánh latency có xác thực qua Gateway. |
| Màn danh sách/chi tiết đơn Admin tải cả banImpact dù chỉ cần tên/email, danh sách gọi theo từng khách | Tra dữ liệu liên hệ bằng một batch tối đa 100, dùng cùng quyền operations:read:any. | Test Identity xác nhận đọc được khi nguồn nghĩa vụ không sẵn sàng và Customer nhận 403. Test Order xác nhận trang có nhiều khách chỉ gọi Identity một lần, chi tiết vẫn trả đúng tên và email. Chưa có phép đo end-to-end Admin. |
| Checkout preview đọc trùng sổ địa chỉ và gọi Seller theo từng cửa hàng | Thay đổi từ lượt trước đã gộp địa chỉ, batch Seller và chạy đọc catalog song song. | Context mới 407–764 ms qua ba lượt nội bộ. Chưa có mốc cùng dữ liệu trước/sau cho toàn endpoint. |
| Cart summary chạy ba câu SQL khi giỏ tồn tại | Dùng một truy vấn đếm tổng số dòng và tổng số lượng cùng lúc, lọc theo chủ giỏ. | 32 test Cart đạt, gồm giỏ trống, số dòng/số lượng, thanh toán và giới hạn đồng thời. Chưa có phép đo latency có xác thực sau sửa. |
| Cart đọc/ghi, địa chỉ, thông báo, đọc Order và phiên thanh toán chậm | Đo lại sau khi giảm chi phí authorization-context. Checkout trên frontend đợi cả preview và sổ địa chỉ. Frontend hỏi trạng thái phiên mỗi 3 giây khi chờ thanh toán và đếm thông báo mỗi 30 giây. Đo thời gian màn hình hiện nội dung, tải polling và từng API riêng. | Có tín hiệu chậm từ log. Chưa xác định phần chậm còn lại của từng luồng. |
| Đọc nghĩa vụ gọi Payment tuần tự theo số checkout | Giữ logic xác nhận và so lại snapshot. Xem xét batch theo checkout trên Payment, dựng fixture nhiều phiên trước khi đổi. | Đã xác nhận mẫu gọi theo phiên trong code. Chưa có số đo tương ứng theo số phiên. |
| Checkout pay đọc trạng thái Seller rồi lại gọi lấy tên Seller | Đọc trạng thái và tên từ cùng phản hồi Identity, một lần cho mỗi Seller phân biệt. Giữ thứ tự kiểm tra quote, giá/tồn, khóa tài khoản và ghi giữ hàng. | 26 test Order đã qua ở lượt kiểm chứng cuối, gồm Mua ngay, giỏ hàng, replay, các yêu cầu đồng thời và rollback. Chưa có latency end-to-end có xác thực. |
| Checkout pay, provider session, webhook, hoàn tiền và đối soát | Đo ACK, thời gian chờ worker và thời gian trạng thái hội tụ riêng. Dùng Payment Simulator và kiểm thử giữ tồn, idempotency, phát sự kiện, sổ cái. | Mẫu hiện tại ít. Chưa kết luận nút thắt của webhook, Refund hay Finance. |
| Assistant phản hồi có đuôi dài | Tách theo tier, cache hit, fallback và thời gian LLM. Chạy lại eval trước khi điều chỉnh route hoặc timeout. | Đã thấy độ trễ. Chưa biết phân bố tier của các mẫu. |
| RTT Supabase và pool giới hạn chia sẻ giữa các service | Theo dõi thời gian acquire, query và giới hạn max_connections. So môi trường gần DB và thử pooler trên staging. | Giữ cấu hình DB hiện tại trong lần so mã. |

## Kiểm chứng và phần còn lại

### Lượt xử lý sau bài load Catalog ngày 17/12/2026

- Bài tải qua Gateway ở đỉnh 3 lượt/giây ghi nhận p95 chi tiết 1.550 ms và p95 đánh giá 767 ms, mỗi API có 59 mẫu hợp lệ. Toàn bài có 475 lượt đạt, không có 429, 5xx hoặc lượt bị bỏ.
- Chi tiết sản phẩm gộp truy vấn sản phẩm và danh mục. Identity trả thông tin cửa hàng đã qua kiểm tra G-06 trong một lượt, đồng thời Product đọc đánh giá và Order đọc tồn hiện hành. Seller ẩn vẫn trả 404. Khi nguồn Identity lỗi hoặc trả dữ liệu không xác minh được, API trả 503.
- Tóm tắt đánh giá lấy số lượng theo từng sao trong một câu SQL rồi tính tổng và trung bình có trọng số. Giữ phân trang, bộ lọc và snapshot tổng hợp trên toàn bộ đánh giá của sản phẩm.
- 14 test Product đạt, gồm dữ liệu chi tiết, lỗi Seller 404/503 và công thức thống kê sao.
- Đo lại cùng sản phẩm, 4 phút 15 giây, đỉnh 3 lượt/giây và 59 mẫu mỗi API. P95 chi tiết giảm từ 1.550 xuống 588 ms. P95 đánh giá giảm từ 767 xuống 476 ms. Cả 950 kiểm tra đạt trên 475 lượt, không có 429, 5xx hay lượt bị bỏ. Log ghi nhận 59 lượt Identity lấy thông tin Seller và không còn lượt kiểm tra trạng thái Seller riêng cho chi tiết sản phẩm.
- 42 mẫu Hikari trong đoạn cuối ghi nhận tối đa một yêu cầu chờ lấy kết nối, trung bình acquire khoảng 35 ms tính từ chênh lệch bộ đếm trong cửa sổ đo. Giữ mức pool hiện tại. Cần đo lại dưới tải cao hơn để xác định giới hạn.

### Kiểm thử checkout và thanh toán trên QA ngày 17/12/2026

Chạy `deploy/performance-payment.js` trên Docker QA với PostgreSQL cục bộ, Gateway, Order, Cart, Payment và Payment Simulator. Mỗi ca dùng một khách thử và chạy tuần tự với 1 VU. Các lệnh ghi chỉ dùng dữ liệu QA. Lượt đầu trả `400` vì script gửi `Idempotency-Key` sai định dạng. Đã sửa script để tạo UUID và dùng lại cùng khóa cho lượt gửi lại. Script cũng đánh dấu check thất bại nếu chờ quá hạn.

| Kịch bản | Preview | Pay trả 202 | Từ Pay đến khi k6 thấy link | Từ xác nhận đến khi k6 thấy kết quả |
| --- | ---: | ---: | ---: | ---: |
| Mua ngay, thành công | 127 ms | 577 ms | 2,96 s | 2,12 s |
| Giỏ hàng, bị từ chối | 120 ms | 156 ms | 2,26 s | 2,11 s |
| Giỏ hàng, thành công | 75 ms | 190 ms | 2,31 s | 2,12 s |
| Mua ngay, bị từ chối | 61 ms | 108 ms | 2,18 s | 2,07 s |

- Cả 96 check đạt. Gửi lại Pay giữ nguyên phiên, xác nhận lại giữ nguyên giao dịch. Thanh toán thành công chuyển phiên sang `PAID` và ghi nhận đúng số hàng đã mua. Thanh toán bị từ chối chuyển phiên sang `CLOSED/PAYMENT_FAILED` và trả lại tồn khả dụng. Giỏ mất dòng đã mua sau ca thành công và giữ dòng sau ca bị từ chối.
- Link thanh toán là đoạn khách chờ lâu nhất. Từ lúc Order ghi checkout đến lúc worker ghi nhận lệnh tạo link đã giao mất 506–1.633 ms. Endpoint nội bộ tạo link mất 44–449 ms, trong đó ca Mua ngay đầu tiên mất 449 ms. Bốn ca đều thấy link ở lượt hỏi thứ hai. k6 chờ 2 giây giữa hai lượt hỏi.
- Từ mốc xác nhận ghi tại Simulator đến lúc Order áp dụng sự kiện mất khoảng 476–1.071 ms. Webhook trả `204` trong 12–60 ms. Sự kiện Payment chờ publish 25–1.018 ms, sau đó Order mất 16–392 ms từ lúc nhận đến lúc áp dụng. Bốn ca đều thấy trạng thái ở lượt hỏi thứ hai. Đây là bằng chứng về độ trễ của các bước bất đồng bộ và lịch hỏi trạng thái ở tải thấp. Cần chạy nhiều checkout đồng thời để kiểm tra hàng đợi, contention và p95/p99.
- Báo cáo HTML từng ca và log tổng ở `order-service/target/k6-payment-*.html` và `order-service/target/k6-payment-qa-run.log`. Mốc DB ở `order-service/target/k6-payment-qa-timeline.txt`. Bài này chưa đo cổng thanh toán thật, hoàn tiền hoặc đối soát Finance.

### Bàn giao bài so sánh tải local

- `deploy/performance.js` hỗ trợ chạy số VU cố định qua `PERF_VUS`, giữ cách chạy smoke và arrival rate cũ. `deploy/performance-local.ps1` chạy lần lượt 1, 2, 10, 20, 50, 100 và 200 VUs, mặc định 60 giây mỗi mức, nghỉ 1 giây giữa các thao tác và 65 giây giữa các mức. Xem [hướng dẫn chạy và đọc kết quả](../../../deploy/performance-k6.md#so-sánh-các-mức-người-dùng-đồng-thời-trên-local).
- Đã kiểm chứng runner với k6 v1.4.2 trên HTTP fixture local ở 1, 10 và 51 VUs, mỗi mức 5 giây. Cả ba mức trả exit 0. Ca cố ý trả 429 ghi nhận 12 lỗi trên 98 request đo nghiệp vụ và trả exit 99. Đã kiểm tra xuất HTML, JSON, log, `comparison.csv`, `comparison-by-api.csv` và tỷ lệ lỗi theo API. Đây là kiểm chứng công cụ tạo tải. Chưa có kết quả các mức tải mới trên backend thật vì Gateway local chưa sẵn sàng trong lần kiểm chứng.
- Cấu hình Compose dev đã resolve: 8 service dùng DB có Hikari maximum pool size 1, minimum idle 0, idle timeout 10 giây; Simulator có pool 2. Runtime DB dùng Supabase Session Pooler. Cấu hình production mặc định pool 5/service, cần xác minh khả năng cấp kết nối của DB trước khi tăng. Cấu hình 20 của Product trong properties bị Compose ghi đè.
- Gateway giới hạn 300 request/phút/IP cho API thường, 10 request/phút/IP cho nhóm auth nhạy cảm. Identity có rate limit riêng cho login, đăng ký và quên mật khẩu. Assistant giới hạn 10 lượt chat/phút/user và 16 lượt LLM đồng thời. Các biến rate limit của Gateway hiện chưa được truyền từ `.env` vào môi trường container qua Compose. Dùng cấu hình riêng cho QA nếu cần đo backend trên mức rate limit, ghi lại cấu hình của mỗi lượt. Giữ số liệu 429 tách khỏi 5xx, latency và throughput của phản hồi hợp lệ.
- Tiếp tục chạy Catalog trên stack local có dữ liệu test, kiểm tra báo cáo theo mức VU, thu metrics Hikari pending/active/acquire, JVM, CPU, HTTP, queue theo cùng khoảng đo. Sau đó chạy các luồng xác thực và mixed. Cần fixture nhiều tài khoản, giỏ và tồn kho riêng để mở rộng `performance-payment.js` sang nhiều checkout đồng thời, kiểm chứng tranh chấp tồn kho, idempotency và Hội tụ Order/Payment. Sau khi xác nhận công cụ và tải local, chuẩn bị workload, metrics và cấu hình AWS theo NFR.

### Điều chỉnh pool và đo tải local ngày 22/12/2026

- Dựa theo NFR-PERF-09, cấu hình production và `compose.load.yaml` phân bổ pool tối đa ban đầu: Product 12, Order 10, Identity 8, Cart và Payment 6, Finance/Notification/Assistant 5, Simulator 2. Tổng 59 kết nối runtime cho một instance mỗi service. Kiểm tra PostgreSQL QA có `max_connections=100`. Compose dev tiếp tục mặc định 1/service khi dùng Supabase chung, từng service có biến ghi đè pool riêng. Giá trị production cần đối chiếu ngân sách DB thực tế và số replica trước triển khai.
- Đo Catalog trên project `ecommerce-backend-qa` với PostgreSQL local, cùng product fixture, nhịp nghỉ 1 giây, 20 giây mỗi mức 1/2/10/20/50/100/200 VUs, nghỉ 5 giây giữa các mức. Gateway QA dùng 60.000 token/phút/IP trong cả hai lần đo. Baseline pool 1, cấu hình sau chỉnh Product 12/Order 10/Identity 8; service và dữ liệu Catalog trên cùng stack. Giới hạn JVM 256 MB và 2 CPU active cho service nghiệp vụ, Gateway 192 MB.
- Đã kiểm chứng Compose resolve 59 kết nối mặc định production, `DB_POOL_SIZE=1` ghi đè tất cả pool Spring, override riêng Product hoạt động độc lập. `compose.load.yaml` resolve tất cả datasource/Flyway/Simulator trỏ DB local, Gateway chỉ bind loopback. `docker inspect` xác nhận pool 12/10/8 đã được truyền vào các container QA tương ứng.

| VUs | P95 baseline (ms) | P95 sau chỉnh (ms) | P99 baseline / sau chỉnh (ms) | Phản hồi hợp lệ/giây baseline / sau chỉnh |
| ---: | ---: | ---: | ---: | ---: |
| 1 | 40,5 | 29,5 | 43,6 / 34,0 | 1,0 / 1,0 |
| 2 | 37,8 | 26,8 | 44,9 / 32,5 | 2,0 / 2,0 |
| 10 | 39,2 | 34,5 | 44,1 / 46,2 | 9,8 / 9,8 |
| 20 | 75,4 | 29,1 | 143,8 / 42,5 | 19,1 / 19,6 |
| 50 | 102,9 | 56,1 | 186,3 / 87,6 | 47,6 / 48,8 |
| 100 | 526,7 | 71,8 | 838,5 / 123,6 | 89,1 / 96,7 |
| 200 | 194,5 | 132,5 | 521,1 / 335,4 | 185,2 / 189,9 |

- Baseline 7.442 và tuned 7.653 phản hồi nghiệp vụ hợp lệ, không có 429, 5xx, lỗi truyền tải hay payload sai. Baseline exit 99 ở 100 VUs vì p95 `categories` 361 ms vượt ngưỡng 350 ms. Tuned đạt tất cả bảy mức với `PERF_STRICT_LATENCY=1`. Thời lượng ngắn và thứ tự warm-up có thể giải thích baseline 100 VU chậm hơn 200 VU. Kết quả là phép đo chẩn đoán local; cần lặp lại lâu hơn trước khi chọn pool cuối cùng.
- PostgreSQL có tối đa 4 client backend ở baseline và 18 sau chỉnh (bao gồm kết nối sampler), 34 mẫu mỗi lượt, không ghi nhận lock wait trong các mẫu. Product QA image cũ thiếu `micrometer-registry-prometheus`, endpoint metrics trả 404 nên chưa có số liệu wait/acquire Hikari để quy toàn bộ cải thiện về pool. Tại đoạn stress sau chỉnh, mẫu CPU Docker lớn nhất ghi nhận Gateway 96,4%, Product 67,5%, OpenSearch 57,9%, DB 10,5% (tỷ lệ Docker theo CPU logic, không phải phần trăm toàn máy).
- Báo cáo Catalog local trong `order-service/target/pool-load-baseline/`, `pool-load-tuned/`, và `pool-load-comparison.csv`.

#### Checkout Preview sau điều chỉnh pool

Thêm Cart Service pool 6. Tạo một Customer QA mới có địa chỉ và giỏ hàng, dùng chung token và sản phẩm có sẵn trong bài Catalog. k6 luân phiên Mua ngay và Giỏ hàng, đồng thời gọi sổ địa chỉ, mỗi mức 20 giây với nhịp nghỉ 1 giây. Bài này chưa đo `Pay` đồng thời.

| VUs | P95 chung (ms) | P99 chung (ms) | Phản hồi hợp lệ/giây | Tỷ lệ lỗi | Kết quả |
| ---: | ---: | ---: | ---: | ---: | --- |
| 1 | 85,6 | 288,5 | 1,9 | 0% | Đạt |
| 10 | 147,3 | 236,8 | 18,3 | 0% | Đạt |
| 50 | 443,2 | 607,1 | 82,0 | 0% | Đạt |
| 100 | 939,4 | 1.226,5 | 133,6 | 0% | Vượt p95 Preview 1 giây |
| 200 | 2.115,3 | 2.564,3 | 153,5 | 5,12% | Vượt p95 và tỷ lệ lỗi |

- Ở 100 VUs, p95 API Mua ngay 1.076 ms và Giỏ hàng 1.079 ms. Ở 200 VUs, p95 Mua ngay 2.325 ms, Giỏ hàng 2.313 ms và sổ địa chỉ 1.304 ms. Thời gian trang checkout chờ cả preview và địa chỉ p95 khoảng 2.327 ms.
- Lượt 200 VUs có 172 lỗi TCP `connection refused` cùng giây đầu tiên và 3 phản hồi 503 từ Order (2.188–3.087 ms ở log Order). Gateway không restart, không OOM và health 200 sau bài test. Không có 429. Chưa xác định nguyên nhân chính xác của đợt từ chối TCP đầu lượt; cần thử lại ramp-up và đo tầng network/accept của môi trường local.
- Log service ở mức 200 VUs: p95 `POST /internal/v1/products/batch` 1.483 ms, `POST /internal/v1/identity/auth/authorization-context` 1.035 ms, `GET /internal/v1/identity/customers/{id}/checkout-preview-context` 710 ms, `GET /internal/v1/identity/sellers/status` 331 ms (3.323 lượt trên 1.662 request preview tới Order), Cart checkout-items 4 ms. Product batch có lượt 2.263 ms; HTTP client của Order đặt read timeout 2 giây cho Product và Identity. Đây là tín hiệu về đường gọi liên service, chưa đủ trace để quy từng 503 cho một upstream cụ thể.
- Mẫu CPU Docker lớn nhất của Identity 226,8%, Gateway 124,1%, Order 101,0%, Product 73,4%, PostgreSQL 57,0% (100% tương đương một CPU logic). Mẫu PostgreSQL tối đa 34 client backend kể cả sampler và không ghi nhận lock wait; thiếu Hikari acquire/pending nên chưa kết luận pool bão hòa. Ưu tiên đo thêm Identity authentication/authorization-context, Product batch/Seller lookup và áp lực CPU, giữ kiểm tra quyền và sellability hiện hành. Trước khi tăng pool tiếp, cần có metrics chờ kết nối và so sánh lặp với tải lâu hơn.
- Báo cáo trong `order-service/target/pool-load-checkout/`; CPU/DB mẫu ở `pool-load-checkout-monitor.log`, log liên service stress ở `pool-load-checkout-stress-services.log`. Chỉ tạo Customer và giỏ trên PostgreSQL QA; không thay đổi dữ liệu Supabase.

### Bộ k6 Local và ECS/Fargate (đã duyệt ngày 22/12/2026)

Mục tiêu kế tiếp là bộ k6 dùng chung qua Gateway, bốn kịch bản Baseline, Mixed, Stress, Concurrency. NFR-PERF, NFR-REL-03/04 và hợp đồng `POST /orders/checkout/pay` hiện hành làm căn cứ kiểm tra. Tránh gọi route checkout cũ trong hồ sơ nghiệp vụ. Toàn bộ testcase ghi chỉ thực hiện trên QA có PostgreSQL riêng và Simulator, không dùng provider thật. AWS cần origin được xác nhận và fixture staging riêng; không chạy tải cao khi chưa được cho phép.

- Mã ở `performance-tests/test.js`, `flows.js`, `prepare.py`, `fixtures.example.json`, `README.md`. Dùng Python stdlib để tạo manifest qua API và giữ credential trong tiến trình; k6 dùng manifest và token riêng theo VU. Manifest chứa định danh thử nghiệm, không chứa mật khẩu hoặc token; kết quả mặc định dưới thư mục git ignore. Hai script cũ trong `deploy/` vẫn phục vụ lượt đo trước.
- Baseline 1 VU/3 phút, Mixed 10/20/50 VUs giữ 3 phút mỗi mức, Stress 50/100/150/200 VUs giữ 2 phút mỗi mức, Concurrency mặc định 10 người tranh 5 chiếc + một người kiểm tra Pay trùng. Cấu hình có thể thu ngắn để kiểm chứng công cụ; ghi lại thông số mỗi lượt. Đo HTTP, tỷ lệ hoàn thành hành trình, thời gian link/kết quả thanh toán và bất biến tồn kho. Tỷ trọng hành trình Mixed/Stress ban đầu theo NFR, cần hiệu chỉnh theo tỷ trọng request thực.
- Chuẩn bị fixture bằng API của QA. Đã tạo 200 Customer và địa chỉ, 3 sản phẩm bình thường có tồn 5.000 mỗi sản phẩm, một sản phẩm race tồn 5, một sản phẩm replay tồn 1. Override giới hạn sensitive/login/register chỉ trên QA để tạo tài khoản. Lượt đầu qua `localhost` bị fallback IPv6 khoảng 2 giây/request; dừng tiến trình sở hữu và tạo bộ fixture mới bằng `127.0.0.1` (đo 12 ms). Các tài khoản đã tạo ở lượt đầu vẫn là dữ liệu thử QA.
- Baseline 60 giây, 1 VU, exit 0: 16/16 hành trình, 131 HTTP request đo nghiệp vụ, 5 thanh toán thành công và 2 thanh toán từ chối đúng nghiệp vụ. P95 chờ link 3.252 ms, cập nhật kết quả 2.095 ms. Kiểm tra tồn Seller trước/sau, dòng Cart và Payment/Order đều đạt.
- Concurrency exit 0: 11/11 ca, 62 HTTP request đo nghiệp vụ. 5 khách giữ hàng/thanh toán thành công, 5 khách nhận 409 thiếu tồn hợp lệ. Hai lần Pay đồng thời cùng khóa trả cùng checkout, cùng khóa khác payload bị từ chối, xác nhận lại giữ nguyên payment; đối chiếu tồn 2 sản phẩm race/replay đều 0, không còn hàng giữ.
- Mixed giữ 10/20/50 VUs 30 giây mỗi mức, ramp 10 giây, exit 0: 2.281/2.281 hành trình và 13.425 HTTP request đo nghiệp vụ không lỗi. 109 lần mua thành công và 5 lần từ chối mô phỏng hoàn tất đúng. P95 giữ mức 10/20/50 là 58/52/102 ms, tốc độ request theo cohort xấp xỉ 43/86/201 req/s. P95 Pay tại 50 VUs 290 ms, P95 link/cập nhật kết quả toàn bài 2.353/4.214 ms. Tỷ trọng request quan sát từ browse/account/cart/purchase khoảng 71,4/10,2/8,5/9,9%, khác tỷ trọng mục tiêu theo request của NFR. Cần hiệu chỉnh khi kiểm thử chính thức có tập luồng lớn hơn.
- Stress giữ 50/100/150/200 VUs 20 giây mỗi mức, ramp 10 giây, kết thúc lúc 01:52:36 giờ Việt Nam. Hoàn thành 6.015/6.015 hành trình, 37.781 request đo nghiệp vụ, không có lỗi HTTP/transport ngoài kỳ vọng. 286 lượt mua thành công và 15 lượt từ chối mô phỏng đều được kiểm tra Payment/Order. Exit 99 vì p95 Pay vượt ngưỡng chẩn đoán 1.000 ms tại 150 và 200 VUs. HTML, JSON và log của cả bốn kịch bản đã được xuất.

| VUs | Request/giây xấp xỉ theo cohort | P95 HTTP (ms) | P95 Pay (ms) | P95 Preview (ms) | P95 chi tiết sản phẩm (ms) | Tỷ lệ lỗi HTTP / hoàn thành |
| ---: | ---: | ---: | ---: | ---: | ---: | --- |
| 50 | 202,2 | 77,9 | 176,1 | 122,5 | 56,5 | 0% / 100% |
| 100 | 292,0 | 289,7 | 793,2 | 426,8 | 245,5 | 0% / 100% |
| 150 | 316,6 | 490,5 | 1.142,8 | 713,7 | 467,7 | 0% / 100% |
| 200 | 392,4 | 431,2 | 1.014,7 | 524,7 | 452,4 | 0% / 100% |

- Stress p95 link 4.995 ms, p95 kết quả sau Confirm 36.419 ms, max 38.470 ms trên 301 giao dịch; polling và kết quả cuối đều đạt. P95 API riêng Pay và thời gian hội tụ trạng thái phản ánh hai vấn đề khác nhau. Mẫu CPU Docker lớn nhất Gateway 264,2%, Product 243,6%, Identity 220,4%, Order 154,2%, Kafka 143,0%, OpenSearch 117,4%, Cart 113,9%, DB 88,9% (100% = một CPU logic). 20 mẫu PostgreSQL ghi nhận tối đa 47 client backend kể cả sampler, tối đa 2 active quan sát được và không có lock wait. Cần đo Hikari acquire/pending, lag Kafka, tuổi/độ sâu outbox-inbox và mốc webhook/worker để xác định nguyên nhân trạng thái hội tụ chậm; chưa thể quy về riêng DB hoặc CPU. Thời lượng giữ mức ngắn, request được gắn stage theo lúc bắt đầu hành trình và có thể kết thúc sau khi chuyển mức.
- Báo cáo local: `order-service/target/performance-suite-results/{baseline,concurrency,mixed,stress}.{html,json,log}`, `stress-monitor.log`. Dữ liệu fixture được tạo và sử dụng qua API QA. Đã xác minh điều kiện từ chối target sai trước khi ghi và từ chối AWS high-load khi chưa có cờ phê duyệt (cả hai k6 exit 107). Sau bổ sung nhãn thống kê thời gian link/outcome theo hold stage, `k6 inspect` đạt cả bốn scenario và Python `py_compile` đạt. Các nhãn bổ sung này dành cho lượt đo tiếp theo. Bộ test đã sẵn sàng đổi URL sang staging, cần domain Gateway, origin Simulator và thông tin fixture/Admin test của staging; chưa ghi hay tạo tải trên AWS. Docker Engine hiện không khả dụng, vì vậy chưa kiểm chứng lại thao tác dừng riêng container QA sau khi kết thúc lượt Stress.

### Chuẩn bị domain AWS

- Gateway CloudFront được cung cấp: `https://d3ovydgp2s4zbn.cloudfront.net`, mặc định cho `TEST_ENV=aws-test` trong `performance-tests`. Kiểm tra GET `/api/v1/categories` và `/api/v1/products?size=1` trả 200 JSON, `/api/v1/cart` trả 401 thiếu token; hai API công khai trả `X-Cache: Miss from cloudfront`, `Cache-Control: no-store`. `GET /__sim/health` trên cùng domain trả 404; kiểm tra tiếp `GET /pay/<token-ngẫu-nhiên>` trả 404 với HTML “Không tìm thấy phiên thanh toán giả lập” đúng với `PaymentPageRenderer.renderNotFound`. Xác nhận domain chung cho Gateway và Simulator thông qua route công khai. Đã chỉnh default `SIMULATOR_URL` dùng chung `BASE_URL` trên AWS và preflight kiểm tra chữ ký HTML này trước khi tạo fixture; local giữ hai cổng QA riêng và health PostgreSQL. Cần dữ liệu/tài khoản staging phù hợp trước các test ghi. Chưa thực hiện bài tải hay tạo giao dịch trên AWS.

### Index đường đọc sau bài Mixed AWS ngày 24/12/2026

- Bài Mixed AWS (`performance-tests/results/aws-mixed-20261224-211630`): p50 mọi API khoảng 335–345 ms, kể cả `categories`; p95 theo stage 508/498/1.097 ms ở 10/20/50 VU. Local Mixed p95 58 ms ở 10 VU, `pg_stat_statements` cho thấy truy vấn đường người dùng dưới 1 ms. Sàn khoảng 335 ms đến từ hạ tầng/mạng mỗi request, không phải DB.
- Theo NFR-PERF-02/03: Order `V11__read_path_indexes.sql` (đơn theo khách/Seller, `order_item` theo đơn/sản phẩm, tồn kho Seller, lịch sử biến động kho); Product `V11__catalog_read_indexes.sql` (`category_id`, `(status, seller_id)`, `(seller_id, created_at)`). Đã kiểm chứng migration áp dụng được trên PostgreSQL 16 sạch và chạy lại không lỗi. Cache danh mục/địa giới do kế hoạch `redis-reference-data.md` đảm nhận.
- Chưa làm vì cần quyết định chính sách: cache trạng thái được bán/tên Seller (G-06) cho Catalog, cache chi tiết sản phẩm, cache edge CloudFront cho GET công khai. Không cache authorization context.

### Các việc còn mở

- [x] Đo smoke công khai và xếp thứ tự từ log hiện có.
- [x] Đối chiếu các đường đi ưu tiên ở Catalog, Admin Order, Identity, Cart, Payment, Notification và frontend Checkout. Finance và Assistant có tín hiệu cần phép đo riêng.
- [x] Chạy test hồi quy và đo lại cùng kịch bản công khai qua Gateway. Tổng cộng 153 ca khác nhau đạt trong các bộ test đã chạy của Identity, Product, Cart và Order.
- [x] Nạp thay đổi vào bốn service trên Docker dev. Order health trả 200 và Gateway từ chối checkout chưa đăng nhập với 401 sau lần cập nhật cuối.
- [x] Viết và kiểm chứng runner so sánh số VU cố định trên HTTP fixture local.
- [x] Chạy chuỗi các mức VU trên backend local thật với cấu hình tải đã ghi nhận, lưu CSV và đối chiếu số liệu DB/CPU. Đã đo Catalog baseline/tuned và thêm Checkout Preview tuned.
- [ ] Lặp bài tải thời lượng dài và với ramp-up, thu Hikari metrics từ image đã cập nhật dependency Prometheus, trace upstream Checkout cho 503 và phân tích CPU Identity.
- [x] Mở rộng bài checkout/Pay sang nhiều tài khoản đồng thời trên QA có dữ liệu riêng. Concurrency, Mixed và Stress của bộ mới đã chạy, ghi nhận điểm vượt ngưỡng hiệu năng ở Stress.
- [x] Hoàn thiện bộ `performance-tests` có cấu hình target local/AWS staging, fixture qua API, HTML và tài liệu thu CloudWatch metrics. Kiểm chứng local bốn kịch bản đã hoàn tất.
- [ ] Đo các luồng xác thực trên fixture staging, gồm khách có nhiều phiên và giỏ nhiều Seller.
- [ ] Kiểm tra Seller, Admin Finance và worker khi có nhiều dữ liệu, lỗi upstream hoặc chờ xử lý.
- [ ] Chạy tải có metrics, đối chiếu p95/p99 và tỷ lệ lỗi theo nhóm NFR trước khi đóng kế hoạch.

Khôi phục từng thay đổi theo module nếu kiểm chứng thất bại. Identity cung cấp lookup trước khi Order chuyển sang sử dụng. Dữ liệu nghiệp vụ trên DB dùng chung được giữ nguyên trong đợt đo đọc này.
