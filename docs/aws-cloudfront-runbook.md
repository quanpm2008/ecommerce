# CloudFront storefront và backend

## Trạng thái và phạm vi

**22/12/2026: backend đã mở sau nghiệm thu API và simulator.**
API base `https://d3ovydgp2s4zbn.cloudfront.net/api/v1` thay API Gateway.
Khi kích hoạt Assistant, hạn dừng mới **01:19 ngày 27/12/2026 giờ Việt Nam**.
Không tự tắt; bắt đầu dừng thủ công trước 01:00 cùng ngày. Input VNPay
là `.terraform/operator-vnpay/vnpay.tfvars.json` kèm profile CloudFront.
Trước VNPay, cấu hình cũ dùng
`WORK="$PWD/infra/environments/cloud-course/.terraform/operator-limits.dELu9H"`
từ thư mục gốc repo. Input là `checkout.tfvars.json` kèm profile CloudFront.
Ở chế độ có bảo vệ, Gateway giới hạn 600 yêu cầu nhạy cảm/phút và 60.000 yêu cầu
thường/phút theo IP mỗi instance. Để kiểm thử tải Cloud Course, chạy `deploy.yml`
với `services=gateway-load-test` và SHA đã build hỗ trợ profile này. Toàn bộ IP
đều không bị Gateway giới hạn ở cả hai nhóm cho tới khi chạy `gateway-protected`
với SHA Gateway hiện hành. Chạy dry run trước cả hai thao tác. Deploy image thông
thường giữ nguyên profile. JWT, giới hạn body, Identity (300 đăng ký/giờ và 600
đăng nhập/phút) và Assistant vẫn áp dụng. Không dùng để nghiệm thu NFR-SCAL-03.
Sau khi đổi task definition Order, `lifecycle stop` vẫn dùng được nhưng **phải
deploy release mới trước lần start tiếp theo**. Không sửa proof bất biến của
`74bc8122` để bỏ qua kiểm tra task definition.
Không apply Terraform trong lúc phục vụ vì sẽ tạo lại rule maintenance.
Khi chuẩn bị input release, dùng `runtime_secret_arns` từ `scripts/aws/bootstrap-secrets.py`.
`order.internal.tokens.identity` và `finance.internal.tokens.identity` phải trỏ
tới ARN `identity.obligations.service-token`, không phải token chiều ngược lại.
Với input cũ, cập nhật cả hai ánh xạ và quyền đọc SSM của execution role tương ứng
trước khi rollout. Không ghi đè giá trị token dùng cho Order/Finance gọi Identity.
Distribution media S3 `d2ut79vw54adcw.cloudfront.net` độc lập với API.

Nguồn: [kế hoạch AWS đang thực hiện](plans/active/aws-ec2-terraform.md),
[CloudFront](../infra/environments/cloud-course/cloudfront.tf),
[ALB](../infra/environments/cloud-course/edge.tf),
[operator](../scripts/aws/lifecycle.py).

- Account `682872380618`, profile `ecommerce`, region `ap-southeast-1`.
- URL mặc định `https://<distribution>.cloudfront.net`; không mua domain,
  không tạo Route 53/ACM cho chế độ này. API base là `/api/v1`.
- CloudFront → VPC Origin → ALB **internal** trong private subnets → Gateway8081.
  Chặng viewer→CloudFront là HTTPS; CloudFront→ALB là
  **HTTP80**, không phải mã hóa toàn tuyến.
- API, auth, payment và lỗi không cache; chuyển tiếp cookie, token và query.
  `/api/*` đi đến ALB. ALB chuyển tiếp `/api/v1/*` đến Gateway.
- Dùng **pay-as-you-go**, không phải gói Free $0: gói $0 không hỗ trợ private VPC
  origins theo [bảng giá AWS](https://aws.amazon.com/cloudfront/pricing/).
- Frontend dùng chung domain; thanh toán qua VNPay Sandbox, không nhận tiền thật.
- Chuyển chế độ xóa API Gateway/VPC Link cũ; URL execute-api cũ không còn là API base.

## Frontend

Trang chủ: https://d3ovydgp2s4zbn.cloudfront.net/. CloudFront đọc S3 private
`ecommerce-frontend-682872380618-ap-southeast-1` qua OAC, không dùng S3 website.
Chỉ `/assets/*` được cache dài. Điều hướng SPA dùng CloudFront Function trên
behavior mặc định; không chuyển lỗi API hoặc payment thành `index.html`.

Bản đầu `e095363` được phát hành thủ công. Từ
[PR frontend #4](https://github.com/quanpm2008/ecommerce-frontend/pull/4),
push vào `main` chạy lint, build rồi phát hành bằng OIDC. Không cần AWS key
trong GitHub. Trust policy dùng `sub` bất biến chứa cả ID chủ sở hữu và ID
repository, giới hạn `refs/heads/main`. Nếu bị `AccessDenied`, đối chiếu
`gh api repos/quanpm2008/ecommerce-frontend/actions/oidc/customization/sub`
với CloudTrail `AssumeRoleWithWebIdentity` trước khi sửa trust policy.
Prefix Vite là `/api` vì client tự thêm `/v1`. Media dùng
`https://d2ut79vw54adcw.cloudfront.net`.

Để phát hành lại từ checkout sạch của repo frontend có script trong PR, dùng
profile `ecommerce` sau khi xác nhận account. Không chạy Terraform cho mỗi lần
cập nhật giao diện.

```bash
cd ecommerce-frontend
npm ci && npm run lint && VITE_API_BASE_URL=/api \
  VITE_MEDIA_PUBLIC_BASE_URL=https://d2ut79vw54adcw.cloudfront.net npm run build &&
  ../scripts/publish-frontend.sh dist ecommerce-frontend-682872380618-ap-southeast-1 E3EZUGBYFRSXAZ
```

Rollback bằng cách phát hành lại artifact đã kiểm chứng, giữ assets băm cũ.
Khi cấp môi trường mới, plan với `-var=serve_frontend=false` trước để tạo
bucket và quyền, upload rồi mới bật routing. Cờ này cũng cho phép trở về
routing chỉ API/payment mà không xóa bucket. Dừng compute không tắt SPA;
khi đó API trả 503. Không áp dụng plan tạo lại maintenance khi đang phục vụ.

## Điều kiện trước triển khai

Cần AWS CLIv2, Terraform >=1.10,<2, Docker, Python3, jq, curl và Session Manager
plugin chính thức. Không dùng root, không đổi sang account khác khi gặp lỗi quyền.

```bash
export AWS_PROFILE=ecommerce AWS_REGION=ap-southeast-1 AWS_PAGER=''
aws sts get-caller-identity
# Chỉ khi SSO hết hạn:
aws sso login --profile ecommerce
```

Nếu Snap CLI không chạy được trong môi trường operator nhưng CLI đã cài có binary
hoạt động, có thể dùng `/snap/aws-cli/current/aws/dist/aws`; đặt symlink `aws` vào
thư mục bin riêng của operator để scripts gọi cùng executable. Không sửa quyền Snap.

Trước apply: snapshot state/outputs/input trong thư mục private dưới
`infra/environments/cloud-course/.terraform/`, inventory account/tags/resource IDs,
tất cả service hiện hữu có desired/running/pending 0 và không có active task; giữ RDS/EBS/secret
identities. Kiểm tra quota Fargate có rolling headroom, quota CloudFront/VPC origin,
giá và chi phí gross không trừ credit/refund. Dự báo all-in đến ngày kết thúc dự án
phải <=180 USD theo ngân sách ngày 25/12; đây không phải spending cap do AWS thực thi.

Lỗi `Your account must be verified before you can add new CloudFront resources`
đòi account owner liên hệ AWS Support. Đăng nhập SSO/Admin không tự giải quyết;
không né bằng account khác hay public origin. Terraform apply có thể đã tạo một
phần tài nguyên trước lỗi: review rollback và giữ maintenance/compute off.

## Release và edge

`WORK` là đường dẫn tuyệt đối tới thư mục operator mới mode0700; plans, inputs,
outputs và receipt chứa thông tin nhạy cảm, không đưa vào Git. `RELEASE_SHA` là
clean checked-out commit SHA mới; giữ immutable manifest/proof cũ.

1. Sao chép input **đang áp dụng** sang `$WORK/edge.tfvars.json`, cập nhật
   release SHA và forecast đã kiểm chứng. Giữ AMI/PG/CA/ARN, retention flags,
   cấu hình observability và digests hiện hành cho phase edge/desired0.
   Không dùng lại snapshot 11/12 nếu đã có thay đổi sau rollback.
   Nạp [profile CloudFront](../infra/environments/cloud-course/cloudfront.tfvars.json)
   **sau** input riêng cho cả hai plan edge và images. Profile chỉ đặt
   `access_mode=cloudfront`, `domain_name=null`, `frontend_origin=null`;
   không thêm thông tin riêng vào file này. Terraform không tự nạp profile.
2. Chốt UTC `T0`, `DEADLINE=min(T0+4h, project_end_at)`,
   `STOP_AT=DEADLINE-15min`. Retry không gia hạn. Giữ deadline riêng vì lease
   operator là relative và **không tự dừng AWS**.
3. Plan/review/apply, không chấp nhận replacement/delete RDS/EBS/EC2 D/S3/ECR,
   ALB/listener/target groups hoặc ECS service identities:

```bash
ENV_DIR=infra/environments/cloud-course
terraform -chdir="$ENV_DIR" plan -var-file="$WORK/edge.tfvars.json" \
  -var-file=cloudfront.tfvars.json -out="$WORK/edge.plan"
terraform -chdir="$ENV_DIR" show "$WORK/edge.plan"
# Chỉ sau khi duyệt plan, bao gồm việc xóa API Gateway và VPC Link cũ:
terraform -chdir="$ENV_DIR" apply "$WORK/edge.plan"
terraform -chdir="$ENV_DIR" output -json > "$WORK/outputs.json"
```

4. Đợi CloudFront distribution Deployed và VPC origin ready. Kiểm chứng default
   certificate, cache policies, ALB internal và HTTP→HTTPS; HTTPS API phải503
   maintenance khi compute chưa chạy.
5. Publish từ clean release checkout; nếu user có thay đổi khác, dùng detached
   worktree của release commit, không stash/reset hoặc commit thay user:

```bash
bash scripts/aws/release.sh --outputs "$WORK/outputs.json" \
  --release "$RELEASE_SHA" --profile ecommerce
```

Tải immutable `releases/<sha>/manifest.json` từ artifacts bucket; đưa đúng10 app
image digests và bootstrap digest vào bản sao `images.tfvars.json` của input edge.
Khi `enable_observability=true`, cập nhật cả `observability_image_digests` trước
khi plan: lấy `sanitizer` từ `observability_images.sanitizer.digest` và `cwagent`
từ `observability_images.cwagent.digest` trong **cùng manifest**. `deploy.py` sẽ
từ chối nếu repository hoặc digest của collector không khớp Terraform outputs.
Plan như trên với `-var-file="$WORK/images.tfvars.json" -var-file=cloudfront.tfvars.json`
và `-out="$WORK/images.plan"`, review/apply plan mới rồi export outputs mới.
Không overwrite deployment.json cũ,
không rotate secrets hoặc initialize lại Kafka.

## Deploy và acceptance dưới maintenance

Arm watchdog operator-session chạy stop tại STOP_AT trước khi start compute;
operator vẫn phải cleanup trong finally. Watchdog không phải durable AWS scheduler.
Chỉ start RDS nếu stopped rồi đợi available; start Kafka EC2 D nếu stopped rồi đợi
instance-status-ok/SSM Online. IDs lấy từ fresh outputs. `deploy.py` không tự resume
hai dependency này và `lifecycle start` không thay thế first deploy.

Mỗi lần gọi deploy/start/access, tính `HOURS=floor((STOP_AT-now)/3600)`, capped4.
Nếu HOURS<1, stop và báo chưa hoàn tất; không gia hạn hoặc bỏ guard.

```bash
python3 scripts/aws/deploy.py --outputs "$WORK/outputs.json" --profile ecommerce \
  --evidence-dir "$WORK/evidence" --hours "$HOURS" --timeout 600
```

Deploy phải có proof migration/revoked Payment CREATE, 10 service ổn định sau khi thêm Assistant,
các container ứng dụng và target group healthy, immutable deployment.json khớp
release/digests/task definitions/CloudFront edge. Không bypass marker/lock/proof.

Trước khi đóng hệ thống, đối soát giao dịch VNPay Sandbox đã hoàn tất và
lưu `acceptance.json` riêng tư với `provider="VNPAY"`, `environment="SANDBOX"`,
`provider_test_status="passed"`, `payment_id`, `provider_transaction_id`
thật khác `0`, `api_path="/api/v1/products"`. Chỉ tiếp tục nếu có bằng chứng
và không có phiên giao dịch đang xử lý. Không dùng receipt simulator.

```bash
python3 scripts/aws/lifecycle.py start --outputs "$WORK/outputs.json" \
  --profile ecommerce --hours "$HOURS" --timeout 600 \
  --approve-open-maintenance --acceptance-proof "$WORK/acceptance.json"
```

Operator kiểm tra Gateway healthy, API và IPN từ chối checksum sai (`RspCode=97`), phục hồi
maintenance khi lỗi. Không xóa gate thủ công để né proof. Sau mở: products/categories
200, anonymous cart401, hostile Origin403 không ACAO, private/wrong-method paths404,
HTTP301→HTTPS; forged forwarding headers không đổi viewer IP trong correlated
Gateway log. Xem trang payment thật trong browser; không publish token/URL/credential.
Chỉ same-origin được cấu hình, không tuyên bố external-SPA preflight đã đạt.

## Bổ sung Assistant vào cụm đang chạy

Không merge riêng danh sách CD trước khi chuẩn bị hạ tầng: cả deploy lẫn rollback
kiểm tra toàn bộ cụm. Trong cửa sổ chuyển đổi, giữ bản operator cũ cùng outputs
cũ để bật maintenance, dừng 9 service và tạm ngừng `/promote`. Duyệt lại
forecast ≤180 USD và quota trước khi thay đổi AWS.

1. Với profile đã xác minh, `umask 077` và thư mục `$WORK` riêng, chạy
   `python3 scripts/aws/bootstrap-secrets.py --profile ecommerce --region ap-southeast-1 --prompt > "$WORK/arns.json"`.
   Nhập Gemini API key thật ở prompt ẩn nếu chưa có trong SSM. Không ghi key
   vào GitHub, Discord hoặc tfvars. Dùng `db_password_parameter_arns` cho
   `bootstrap_runtime_secret_arns` và `runtime_secret_arns` cho runtime.
   Kiểm tra `identity.internal.clients.assistant-service` và
   `assistant.internal.service-token` trỏ cùng ARN. Không khởi tạo lại Kafka.
2. Cần ECR `assistant-service` trước khi publish. Nếu input cũ chưa đủ digest,
   lập plan giới hạn `-target='aws_ecr_repository.service["assistant-service"]'`
   với input hạ tầng không bật ứng dụng và không kèm map digest/secret cũ;
   chỉ duyệt nếu tạo đúng repository, không huỷ hay thay thế tài nguyên.
   Export lại outputs, dùng `--secret-arns "$WORK/arns.json"` với `release.sh`.
   Không apply toàn cụm với `enable_applications=false` để nâng cấp cụm cũ.
3. Dùng commit đã build thành công trên `main`. Theo mục Release và edge, duyệt
   **full plan** với image digests, bootstrap mới, cấu hình Identity và Assistant;
   chạy `deploy.py` dưới maintenance để tạo schema và chạy Flyway. Không cấp
   quyền `CREATE` trên database cho `assistant_app`. Nếu lỗi, giữ maintenance và phục hồi
   revision đã kiểm chứng; không xoá schema hay sửa lịch sử Flyway.
4. Cập nhật [Discord Worker](../deploy/discord-bot/README.md) bằng `npx wrangler deploy`
   trong `deploy/discord-bot`. Từ release tiếp theo: `/promote services:assistant-service`,
   xem SHA và migration rồi `/confirm plan:<số>`. Nếu SHA đã chạy, plan trống là đúng.
   Smoke công khai chỉ xác minh `GET /api/v1/assistant/sessions` thiếu JWT trả 401.
   Dùng tài khoản CUSTOMER kiểm tra chat, lịch sử và một câu cần Gemini không fallback
   trước khi kết luận tính năng hoạt động.

## Khi backend được deploy bằng CD

`.github/workflows/deploy.yml` rolling update các service đang chạy: tạo revision mới của task definition, chỉ đổi image
và số phiên bản. Terraform vẫn quản lý hạ tầng và cấu hình service, nhưng không đổi revision mà service đang chạy.

- `terraform apply` không đưa service về bản cũ (`ignore_changes`) và không huỷ revision cũ (`skip_destroy`). Terraform
  chỉ áp dụng `skip_destroy` sau khi đã ghi vào state, nên lần apply đầu tiên có thuộc tính này không nên đổi thêm gì khác
  của task definition.
- `lifecycle.py start` bật lại revision deploy gần nhất và in ra service nào khác bản của Terraform.
- Biến môi trường, secret, CPU/RAM hoặc script khởi động mới **không tự tới service** sau `terraform apply`. Chạy đủ quy
  trình release và `deploy.py` ở trên, với `RELEASE_SHA` là commit CD deploy gần nhất hoặc mới hơn; dùng SHA cũ sẽ đưa code
  về bản cũ.
- CD đẩy image lên ECR với tag `cd-<sha>`; tag `<sha>` vẫn dành cho `release.sh`.
- CD và các script ở đây dùng chung khoá `operations/environment.lock`, nên không chạy cùng lúc.

### Product capacity

`services=product-capacity` trong `deploy.yml` chuyển riêng Product từ 0,5 vCPU /
3 GiB lên 2 vCPU / 4 GiB. Dùng SHA đã build hỗ trợ warm-up, dry run trước,
không bật migration. Cần đủ quota cho cả task cũ và mới. Kiểm tra CloudWatch
xác nhận ít nhất 150 kết nối PostgreSQL không dành riêng, warm-up thành công
rồi mới nâng minimum lên 2. Giữ maximum 3. Target CPU Product 50%, cooldown
out/in 60/900 giây; Gateway chỉ đổi cooldown in lên 900 giây. Các policy nằm
ngoài CD image; đồng bộ dưới khóa môi trường, không apply toàn bộ khi đang phục vụ.

ECS kiểm tra liveness riêng sau warm-up, không thay task chỉ vì DB đang bận.
Khi scale-in, Product báo Eureka ngừng nhận tải rồi phục vụ nốt client còn
giữ địa chỉ cũ trong 65 giây. Chờ hết thời gian drain và graceful shutdown
trước khi dừng dịch vụ phụ thuộc. `stopTimeout` là 120 giây. Task migration
chạy riêng khi các service khác đang tắt nên không đăng ký phục vụ tải.

### Gateway và Catalog

`services=catalog-warmup` trong `deploy.yml` cập nhật cả image và cấu hình
Product rồi Gateway. Dùng SHA đã build có hỗ trợ warm-up và Redis cho tên shop.
Chạy dry run trước; kiểm tra migration từ bản thực sự đang chạy. Chế độ này yêu
cầu Product đã bật Redis và Gateway có 2 GiB. Giữ nguyên profile giới hạn IP,
tăng Gateway lên 1 vCPU/task. `/actuator/health` nội bộ bao gồm trạng thái
warm-up để ALB dùng được cả khi rollback; không công khai actuator.
Target mới nhận tải tăng dần trong 60 giây. Không đổi số task tối thiểu.

Trước rollout kiểm tra quyền `MGET`, `GET`, `SET` của Product cho
`ecommerce:product:seller-display:v1:*`, không mở rộng ACL Identity. Theo
[kế hoạch](plans/active/catalog-warmup.md), chỉ lưu tên hiển thị tối đa 60 giây.
Tồn kho trên thẻ dùng bộ nhớ Product 5 giây, không dùng Redis. Khi rollback
cần khôi phục task cũ trước khi thu hồi quyền Redis.

## Redis cho dữ liệu tham chiếu (tùy chọn)

Chỉ bật sau khi tính cả chi phí ElastiCache đến lúc xóa vào dự toán ≤180 USD.
Terraform ≥1.11, `redis_credential_version=0` mặc định không tạo Redis.
Dùng hai SecureString độc lập (64 ký tự hex ngẫu nhiên) ở
`/ecommerce/cloud-course/services/{identity-service,product-service}/spring.data.redis.password`.
Không ghi mật khẩu vào tfvars, terminal hoặc git. Trong shell riêng đã chọn đúng
profile và region, tắt tracing rồi nạp lại ở cả plan và apply:

```bash
set +x
TF_VAR_redis_passwords=$(aws ssm get-parameters --with-decryption --names \
  /ecommerce/cloud-course/services/{identity-service,product-service}/spring.data.redis.password \
  --output json | jq -ce '.Parameters | map({key:(.Name|split("/")|.[4]),value:.Value}) | from_entries | select(length==2)') || exit 1
export TF_VAR_redis_passwords
```

Đặt `redis_credential_version=1` trong input riêng, tăng khi đổi mật khẩu;
Terraform chỉ truyền giá trị tạm vào trường write-only. `unset TF_VAR_redis_passwords`
ngay sau apply. Khi hai service đang chạy cùng commit đã hỗ trợ Redis, đặt biến
GitHub Environment `production` tên `REDIS_PRIMARY_ENDPOINT` bằng DNS primary
của nhóm `ecommerce-cloud-course-redis` (không kèm port). Chạy `deploy.yml` với
`services=redis-config`, `commit` đúng SHA đang chạy, `dry_run=true` rồi `false`
sau khi duyệt. Chế độ này chỉ cập nhật cấu hình Redis và entrypoint từ commit
đó, giữ image, các biến khác và cơ chế rollback; không chạy migration mới.
Kiểm tra cả hai task nhận host, TLS, đúng user và ARN của service mình.
Gọi lại danh mục và địa giới, kiểm tra `CacheHits` trên CloudWatch; khi Redis
không dùng được, hai API phải đọc PostgreSQL. Khi tắt, triển khai lại task
không dùng cache trước khi xóa tài nguyên Redis và hai SecureString. Dừng ECS
không dừng tính phí ElastiCache.

## Dừng và sử dụng lại

**22/12: chưa xác nhận hết giao dịch đang xử lý.** Checkout thử sau khi sửa
Finance trả 202, giữ 1 sản phẩm và chưa có link thanh toán. SQS chưa bật nên
không được giả định phiên tự hết hạn và trả hàng. Đối soát phiên trong
`$WORK/../operator-checkout.r9ZIzc/smoke-state.json` cùng các phiên khác trước khi dùng `--confirm-no-inflight`.
Không công bố file này vì có thông tin tài khoản thử.

Xác nhận không có in-flight checkout,
stop ngay sau acceptance hoặc khi lỗi; không đợi hết4giờ:

```bash
python3 scripts/aws/lifecycle.py stop --outputs "$WORK/outputs.json" \
  --profile ecommerce --timeout 600 --confirm-no-inflight
python3 scripts/aws/lifecycle.py status --outputs "$WORK/outputs.json" --profile ecommerce
```

`status` chỉ in ECS counts. Completion cần describe/list thực: tất cả service
0/0/0, cluster không có RUNNING/PENDING tasks, Kafka EC2 stopped, RDS stopped,
RDS/EBS identity giữ nguyên, CloudFront Deployed và HTTPS API503 maintenance.
Chỉ hủy watchdog sau proof. Stop không xóa edge/dữ liệu.

Stop có thể tạo maintenance rule ARN mới: discover đúng listener/priority1/path/*/
fixed503, import rule thật nếu state giữ ARN đã xóa, review/apply refresh-only plan
với final inputs và export outputs mới. Không apply để tạo duplicate gate. Archive
rồi cập nhật canonical `operator-ssm.uVTSFO/applications-outputs.json` atomically;
không dùng metadata API Gateway cũ cho lệnh sau.

Restart tương lai chỉ được phép khi window/forecast còn hợp lệ và deployment proof
khớp outputs; dùng lifecycle start với lease đã duyệt, sau đó acceptance trước mở
gate. Không tự chạy năm ngày hoặc cài recurring schedule.

**Chi phí vẫn còn:** ALB theo giờ/LCU, retained storage/IP/images/log và lưu lượng
CloudFront. RDS có thể tự bật lại sau bảy ngày stopped. Giữ URL không có nghĩa toàn
hệ thống miễn phí; không tự xóa dữ liệu để tránh phí.

## Kết quả

### 23/12/2026: chuẩn hóa RAM collector

Cả 9 task healthy, mỗi `cwagent` và `otel-sanitizer` chạy với giới hạn
512 MiB. Finance dùng task 3072 MiB, Discovery 2048 MiB. Tại thời điểm
nghiệm thu cả 9 service có `Latency` mới. Outputs:
`.terraform/operator-uniform.OT23tO/outputs.json`. State đã ghi nhận
Discovery `:16` với image `f2dddc79` đang chạy, khác release `74bc8122`
của các ứng dụng còn lại. Không dùng proof cũ để start lại. Khi triển khai
release tiếp theo, giữ sizing này và kiểm tra thay đổi image cùng rule
maintenance. Lease và thời điểm dừng thủ công không đổi.

### 23/12/2026: Product, Notification và Order

Đã triển khai Product `:14`, Notification `:13`, Order `:15` và đồng bộ
Terraform cho cả sáu service đã sửa collector. Outputs riêng:
`.terraform/operator-collectors.YtHOPP/outputs.json`. Không dùng để start
release cũ: Discovery đang chạy `:14` khác image của `:12` trong state.
Giữ quy trình maintenance và phát hành mới trước lần start tiếp theo.
Product đã có quyền ghi `dataset/default`, chưa thấy lại lỗi 403 nhưng
chưa xác minh được series OTLP qua PromQL. Notification đã gửi log mới.
Finance vẫn phục vụ nhưng `cwagent` dừng do OOM.

### 23/12/2026: khôi phục telemetry Gateway, Payment và Identity

Cả 9 sanitizer đã chạy bản sửa quyền đọc cấu hình. Gateway `:14`, Payment
`:13` và Identity `:14` dùng `cwagent` 512 MiB, có metric Latency và trace
X-Ray mới. Cả 9 agent chạy nhưng Product còn lỗi 403 khi gửi metric OTLP. Xem
[kế hoạch AWS](plans/active/aws-ec2-terraform.md) để đối chiếu revision ECS
với Terraform trước lần phát hành tiếp theo; không apply plan cũ khi đang phục vụ.

### 22/12/2026: backend hoạt động trong cửa sổ sáu ngày

Đã deploy `74bc8122c4`, hoàn thành migration, thu hồi CREATE của Payment,
kiểm chứng giao dịch giả lập 1.000 VND kết thúc FAILED và trang thanh toán
đúng giao dịch. 9 service ổn định, 10 container ứng dụng healthy, products và
categories 200, cart chưa đăng nhập 401, Origin không hợp lệ 403. Cả 9
`otel-sanitizer` đều dừng; log Identity báo không đọc được config.yaml.
Không xem trace/Application Signals là bằng chứng sức khỏe trong cửa sổ này.

### 21/12/2026: CloudFront API đã triển khai dưới maintenance

- Distribution `E3EZUGBYFRSXAZ`, VPC origin `vo_GRmUem3zTGbEZ5rge3G1hs` đều
  `Deployed`. Đã kiểm tra HTTP 301 sang HTTPS, chứng chỉ mặc định, cache tắt,
  HTTPS 503 qua ALB internal. API Gateway `pvygfvypy9` đã xóa.
- Đã dừng task migration Product còn chạy từ 14/12. Marker migration `role=null`
  được giữ đến khi deploy hoàn tất. Cả 9 service 0/0/0, không task hoạt động,
  Kafka EC2 và RDS stopped. Chưa nghiệm thu API nghiệp vụ hoặc payment.
- Input hiện hành: `.terraform/operator-cloudfront.Ug0LRv/edge.tfvars.json`
  **kèm** `-var-file=cloudfront.tfvars.json` trong `infra/environments/cloud-course`.
  Outputs mới trong cùng thư mục private và bản canonical. Plan sau apply không
  còn thay đổi. SSM expectation đã chuyển sang URL mới ở trạng thái maintenance.

### Lần thử 11/12/2026: blocked, đã rollback

- Trial window cố định: `2026-12-11T03:46:52Z`–`2026-12-11T07:46:52Z`;
  shutdown guard dự kiến `07:31:52Z`. Backend chưa từng được khởi động;
  không có watchdog compute cần disarm và không có public CloudFront acceptance.
- AWS tạo VPC origin nhưng từ chối `CreateDistributionWithTags` bằng403:
  `Your account must be verified before you can add new CloudFront resources.`
  Request ID `598c0fe2-9c34-42ff-9b5d-ae6548fb0757`. Account owner cần mở case
  tại [AWS Support](https://console.aws.amazon.com/support/home#/), kèm lỗi và
  Request ID; không gửi password, token hoặc credential.
- Rollback đã xóa VPC origin/CloudFront ingress vừa tạo, khôi phục API Gateway
  qua ALB internal. **Không có distribution/URL CloudFront.**
- API Gateway được tạo lại nên URL cũ `ybgsjo6u0k` không còn dùng. Endpoint hiện tại:
  `https://pvygfvypy9.execute-api.ap-southeast-1.amazonaws.com`; GET
  `/api/v1/products` trả503 maintenance, không phải API đang phục vụ nghiệp vụ.
- Quan sát `2026-12-11T04:05:30Z`: cả9 ECS services desired/running/pending0,
  không có RUNNING/PENDING tasks, Kafka EC2 stopped, RDS stopped. RDS resource ID,
  Kafka EBS/attachment, ALB/listener/target groups/SG giữ nguyên; không còn VPC origin.
- Rollback thay task definitions và edge identity. Read-only restart guard đã
  từ chối đúng: `successful deployment proof does not match this release; run
  deploy before start`. **Không restart-ready**; không sửa deployment.json cũ để né.
- Commit chuẩn bị runbook: `81c042803ece356c0d8cae26da0b0a8dab5d49d4`;
  không publish image/release manifest hoặc deploy ứng dụng từ commit này.
- Input/outputs/proof private ở
  `infra/environments/cloud-course/.terraform/operator-cloudfront.UNI5Sj/`.
  Canonical `operator-ssm.uVTSFO/applications-outputs.json` đã được archive rồi
  cập nhật bằng outputs API Gateway thật sau rollback. Input tại thời điểm
  rollback là `operator-cloudfront.UNI5Sj/before.tfvars.json`, không phải
  `edge.tfvars.json` của lần apply lỗi.
- Receipt redacted trong artifacts bucket tại
  `operations/cloudfront-trial/20261211T034652Z/`:
  `account-verification-block.json`, `rollback-proof.json`,
  `restart-guard-proof.json`, `trial-final.json`. Không có provider probe/token.

Kiểm chứng local trước apply: Terraform validate đạt (cảnh báo Service Discovery
`failure_threshold` đã deprecated),16 native Terraform cases,47 operator tests và
1 edge-ordering test đạt. Đây không thay thế live acceptance CloudFront vốn bị
chặn. ALB/storage/IP/images/log vẫn có thể tính phí trong trạng thái compute off.

Lần triển khai 21/12 đã thay thế trạng thái rollback này.
