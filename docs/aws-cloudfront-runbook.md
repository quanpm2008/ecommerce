# CloudFront backend demo

## Trạng thái và phạm vi

Kế hoạch được duyệt: thay API Gateway bằng CloudFront, chạy thử tối đa bốn giờ,
kiểm thử xong dừng compute và giữ edge. **Lần triển khai 11/12/2026 bị AWS chặn403**
ở `CreateDistributionWithTags`: tài khoản cần được AWS Support xác minh.
Không có distribution hoặc URL CloudFront được tạo; backend chưa được khởi động.
Phần dưới là quy trình cho lần thử sau khi account verification được giải quyết,
không phải xác nhận CloudFront đang phục vụ. Xem kết quả rollback ở cuối tài liệu.

Nguồn: [kế hoạch AWS đang thực hiện](plans/active/aws-ec2-terraform.md),
[CloudFront](../infra/environments/cloud-course/cloudfront.tf),
[ALB](../infra/environments/cloud-course/edge.tf),
[operator](../scripts/aws/lifecycle.py).

- Account `682872380618`, profile `ecommerce`, region `ap-southeast-1`.
- URL mặc định `https://<distribution>.cloudfront.net`; không mua domain,
  không tạo Route 53/ACM cho chế độ này. API base là `/api/v1`.
- CloudFront → VPC Origin → ALB **internal** trong private subnets → Gateway8081
  hoặc simulator8089. Chặng viewer→CloudFront là HTTPS; CloudFront→ALB là
  **HTTP80**, không phải mã hóa toàn tuyến.
- API, auth, payment và lỗi không cache; chuyển tiếp cookie, token và query.
  Chỉ `/api/v1/*`, GET `/pay/{token}`, POST `/pay/{token}/confirm` được route.
- Dùng **pay-as-you-go**, không phải gói Free $0: gói $0 không hỗ trợ private VPC
  origins theo [bảng giá AWS](https://aws.amazon.com/cloudfront/pricing/).
- Không có frontend; provider là simulator, không nhận tiền thật. Demo API/payment
  page không phải nghiệm thu checkout/webhook/refund toàn hệ thống.
- Chuyển chế độ xóa API Gateway/VPC Link cũ; URL execute-api cũ không còn là API base.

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
9 services desired/running/pending0 và không có active task; giữ RDS/EBS/secret
identities. Kiểm tra quota Fargate có rolling headroom, quota CloudFront/VPC origin,
giá và chi phí gross không trừ credit/refund. Dự báo all-in đến ngày kết thúc dự án
phải <=150USD; đây không phải spending cap do AWS thực thi.

Lỗi `Your account must be verified before you can add new CloudFront resources`
đòi account owner liên hệ AWS Support. Đăng nhập SSO/Admin không tự giải quyết;
không né bằng account khác hay public origin. Terraform apply có thể đã tạo một
phần tài nguyên trước lỗi: review rollback và giữ maintenance/compute off.

## Release và edge

`WORK` là đường dẫn tuyệt đối tới thư mục operator mới mode0700; plans, inputs,
outputs và receipt chứa thông tin nhạy cảm, không đưa vào Git. `RELEASE_SHA` là
clean checked-out commit SHA mới; giữ immutable manifest/proof cũ.

1. Sao chép input hiện hành, giữ pinned AMI/PG/CA/ARN/data-retention flags.
   Đổi `access_mode=cloudfront`, `domain_name=null`, `frontend_origin=null`,
   release SHA và forecast đã kiểm chứng. Giữ digests cũ cho phase edge/desired0.
2. Chốt UTC `T0`, `DEADLINE=min(T0+4h, project_end_at)`,
   `STOP_AT=DEADLINE-15min`. Retry không gia hạn. Giữ deadline riêng vì lease
   operator là relative và **không tự dừng AWS**.
3. Plan/review/apply, không chấp nhận replacement/delete RDS/EBS/EC2 D/S3/ECR,
   ALB/listener/target groups hoặc ECS service identities:

```bash
ENV_DIR=infra/environments/cloud-course
terraform -chdir="$ENV_DIR" plan -var-file="$WORK/edge.tfvars.json" -out="$WORK/edge.plan"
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
image digests và bootstrap digest vào `images.tfvars.json`, review/apply saved
images plan như trên rồi export outputs mới. Không overwrite deployment.json cũ,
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
python3 scripts/aws/ssm-access.py --outputs "$WORK/outputs.json" --profile ecommerce \
  --directory "$WORK/private-access" --hours "$HOURS"
```

Deploy phải có proof migration/revoked Payment CREATE,9 stable services,
10 healthy containers,2 healthy target groups và immutable deployment.json khớp
release/digests/task definitions/CloudFront edge. Không bypass marker/lock/proof.

SSM CloudFront mode chỉ mở simulator tại `https://localhost:8444`; dùng
`--cacert "$WORK/private-access/localhost.pem"`, không `-k`. Lấy credential từ ARN
`runtime_secret_arns["payment-simulator"].SIMULATOR_CREDENTIAL` qua SSM WithDecryption;
không log secret hoặc đưa vào argv. Giữ trong memory hoặc header file0600.

Tạo synthetic payment1000VND bằng authenticated POST `/v1/payments` với fresh
paymentId/checkoutSessionId UUID và expiresAt now+15min; giữ transactionID và token
trước completion. GET `/v1/payments/{paymentId}` phải khớp ID/amount/currency/expiry;
POST `/pay/{token}/confirm` JSON `{"status":"FAILED"}`; query lại terminalFAILED và
local GET payment page200 có transactionID. Token không còn trong terminal query.

Từ kết quả thật, tạo private `acceptance.json` gồm `provider_test_status="passed"`,
`payment_id`, `provider_transaction_id`, `payment_token`,
`api_path="/api/v1/products"` rồi mở gate qua operator:

```bash
python3 scripts/aws/lifecycle.py start --outputs "$WORK/outputs.json" \
  --profile ecommerce --hours "$HOURS" --timeout 600 \
  --approve-open-maintenance --acceptance-proof "$WORK/acceptance.json"
```

Operator kiểm tra target groups, API và provider-backed public page, phục hồi
maintenance khi lỗi. Không xóa gate thủ công để né proof. Sau mở: products/categories
200, anonymous cart401, hostile Origin403 không ACAO, private/wrong-method paths404,
HTTP301→HTTPS; forged forwarding headers không đổi viewer IP trong correlated
Gateway log. Xem trang payment thật trong browser; không publish token/URL/credential.
Chỉ same-origin được cấu hình, không tuyên bố external-SPA preflight đã đạt.

## Dừng và sử dụng lại

Đóng simulator SSM session sau terminal probe, xác nhận không có in-flight checkout,
stop ngay sau acceptance hoặc khi lỗi; không đợi hết4giờ:

```bash
python3 scripts/aws/lifecycle.py stop --outputs "$WORK/outputs.json" \
  --profile ecommerce --timeout 600 --confirm-no-inflight
python3 scripts/aws/lifecycle.py status --outputs "$WORK/outputs.json" --profile ecommerce
```

`status` chỉ in ECS counts. Completion cần describe/list thực:9 services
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
  cập nhật bằng outputs API Gateway thật sau rollback. Input hiện hành cho plan
  tiếp theo là `operator-cloudfront.UNI5Sj/before.tfvars.json`, không phải
  `edge.tfvars.json` của lần apply lỗi.
- Receipt redacted trong artifacts bucket tại
  `operations/cloudfront-trial/20261211T034652Z/`:
  `account-verification-block.json`, `rollback-proof.json`,
  `restart-guard-proof.json`, `trial-final.json`. Không có provider probe/token.

Kiểm chứng local trước apply: Terraform validate đạt (cảnh báo Service Discovery
`failure_threshold` đã deprecated),16 native Terraform cases,47 operator tests và
1 edge-ordering test đạt. Đây không thay thế live acceptance CloudFront vốn bị
chặn. ALB/storage/IP/images/log vẫn có thể tính phí trong trạng thái compute off.

Chỉ thử lại sau khi AWS gỡ restriction, refresh SSO/state/inventory/pricing và
chốt window mới; dùng release mới, fresh deploy proof và actual provider/public
acceptance theo quy trình trên. Không dùng lệnh lifecycle start để bỏ qua deploy.
