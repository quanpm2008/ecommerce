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

### Các việc còn mở

- [x] Đo smoke công khai và xếp thứ tự từ log hiện có.
- [x] Đối chiếu các đường đi ưu tiên ở Catalog, Admin Order, Identity, Cart, Payment, Notification và frontend Checkout. Finance và Assistant có tín hiệu cần phép đo riêng.
- [x] Chạy test hồi quy và đo lại cùng kịch bản công khai qua Gateway. Tổng cộng 153 ca khác nhau đạt trong các bộ test đã chạy của Identity, Product, Cart và Order.
- [x] Nạp thay đổi vào bốn service trên Docker dev. Order health trả 200 và Gateway từ chối checkout chưa đăng nhập với 401 sau lần cập nhật cuối.
- [x] Viết và kiểm chứng runner so sánh số VU cố định trên HTTP fixture local.
- [ ] Chạy chuỗi các mức VU trên backend local thật với cấu hình tải đã ghi nhận, lưu CSV và đối chiếu metrics.
- [ ] Mở rộng bài checkout/Pay sang nhiều tài khoản đồng thời trên QA có dữ liệu riêng.
- [ ] Đo các luồng xác thực trên fixture staging, gồm khách có nhiều phiên và giỏ nhiều Seller.
- [ ] Kiểm tra Seller, Admin Finance và worker khi có nhiều dữ liệu, lỗi upstream hoặc chờ xử lý.
- [ ] Chạy tải có metrics, đối chiếu p95/p99 và tỷ lệ lỗi theo nhóm NFR trước khi đóng kế hoạch.

Khôi phục từng thay đổi theo module nếu kiểm chứng thất bại. Identity cung cấp lookup trước khi Order chuyển sang sử dụng. Dữ liệu nghiệp vụ trên DB dùng chung được giữ nguyên trong đợt đo đọc này.
