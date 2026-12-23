# AWS Terraform — ECS Fargate, Kafka EC2 và RDS

## Kế hoạch chuyển đổi ECS được duyệt

Authority: kế hoạch ECS + Fargate được operator duyệt trong phiên implementation.
Các mục bốn EC2 A/B/C/D, simulator JSON/EBS, runtime Compose A/B/C và tổng
pool 35 bên dưới là lịch sử đã bị thay thế; không dùng để triển khai mới.
Giữ tên file này để bảo toàn liên kết và một kế hoạch durable duy nhất.

### Đích và giới hạn

- Chín ECS Services, mười application containers Linux/X86_64 Fargate:
  Discovery, Gateway, Identity, Product, Cart, Order, Payment, Finance,
  Notification. Payment và simulator essential chung một task/loopback;
  deployment riêng Payment 0/100, các service khác 100/200.
- Tổng allocations 3.75 vCPU/13.5 GiB, một replica; không hứa capacity/HA.
  Kafka vẫn EC2 D t3.medium, IP 10.42.1.40, EBS 30 GiB. Không đổi rendered
  D user-data/cloudwatch config; không thêm EFS/MSK/NAT/Spot.
- Cloud Map ecommerce.internal + Eureka; public task IP chỉ cho egress,
  SG riêng từng task; ALB chỉ Gateway8081/simulator8089, target_type ip.
- Một RDS PostgreSQL16 private, tám role/schema riêng (thêm
  simulator_app/payment_simulator), pool max5/min1, verify-full CA bắt buộc.
  Simulator DB reuse dữ liệu, không JSON importer hoặc reset tables.
- Secret values ngoài Terraform; execution roles chỉ đọc đúng SSM ARN,
  bootstrap role riêng đọc master secret. Identity/Product giữ media prefixes.
- Maintenance503 giữ đóng đến khi live acceptance đạt. Budget toàn đợt
  200 USD, all-in forecast >0 và <=150, dự phòng50. Không live AWS/apply,
  login, mua domain hoặc xóa tài nguyên nếu chưa được duyệt riêng.
- Giữ Compose development/up.sh/Dockerfile.dev và business/event contracts.
  Checkout delivery=false, Notification/email chưa là bằng chứng E2E.

| ECS service | vCPU | Task MiB | Container hard limit MiB | Port |
|---|---:|---:|---:|---|
| discovery-service | 0.25 | 512 | 512 | 8761 |
| gateway-service | 0.5 | 1024 | 1024 | 8081 |
| identity-service | 0.5 | 2048 | 2048 | 8083 |
| product-service | 0.5 | 2048 | 2048 | 8087 |
| cart-service | 0.25 | 1024 | 1024 | 8080 |
| order-service | 0.5 | 2048 | 2048 | 8085 |
| payment-service + payment-simulator | 0.5 | 2048 | 1536 + 512 | 8086, 8089 |
| finance-service | 0.5 | 2048 | 1536 | 8082 |
| notification-service | 0.25 | 1024 | 1024 | 8084 |

Database identities: `identity_app→identity`, `product_app→public`,
`cart_app→cart`, `order_app→orders`, `payment_app→payment_service`,
`finance_app→finance`, `notification_app→notification`,
`simulator_app→payment_simulator`. Simulator có credentials DB riêng;
chỉ provider credential và webhook secret dùng chung với Payment.
Tám pools max5 = 40 connections steady-state, có rolling/operator headroom.

Inputs live bắt buộc: verified account/profile, dates UTC, contact email,
purchased/delegated domain, frontend HTTPS thật, pinned Ubuntu24 amd64 AMI,
PostgreSQL16 minor available, final snapshot identifier, commit SHA40,
mười SHA256 app digests + bootstrap digest, public RDS CA, canonical SSM
SecureString ARN map (không values), optional customer KMS ARNs.
Phase `enable_applications=false` chỉ dựng hạ tầng; phase true tạo services
desired0. Không phase nào tự là deployment acceptance.
Quota Fargate cần ít nhất4vCPU cộng rolling headroom; all-in pricing gồm
CPU/RAM/task IPv4, ALB toàn lifetime/LCU/IPv4, EC2D/EIP/EBS, RDS/backup,
CloudMap/private zone, ECR/S3/log/egress, domain và thuế. Forecast vượt150
chỉ giảm giờ giữ/chạy và tính lại; không tự giảm RAM hoặc backup.

### Thứ tự và recovery

1. Inventory/authority và cổng account, quota, pricing, domain, frontend,
   pinned AMI/PostgreSQL minor, dates, release digests, SSM ARN, CA.
2. ECS inventory/discovery/compute và retain legacy hosts/volume flags.
3. SG/IAM/ALB ip targets; preserve resource identity/data protections.
4. Runtime wrapper/configtree/metadata/CA, runtime env và curl+jq images.
5. Secret/DB bootstrap riêng; Product base SQL bằng product_app;
   simulator restricted schema, idempotence/persistence proof.
6. Release manifest, Kafka/topic bootstrap, lock-gated deploy/start/stop,
   maintenance, lease operator và ECS alarms.
7. Cutover safeguards, topology assets và focused acceptance proof.
8. Ngoại lệ CREATE tạm thời được người dùng duyệt khi proof PostgreSQL16
   phát hiện V1 Payment cần quyền dù schema đã có: grant có giới hạn,
   revoke có proof và khóa recovery trước khi start services.

Stages live: infrastructure enable_applications=false → secrets → push digests
→ enable_applications=true (desired0) → one-off DB bootstrap → Kafka/topics
→ sequential migration/start proof → nine services → acceptance gate.
Không scale service trước bootstrap proof, không chạy hai bộ writers.
Existing A/B/C và c volume cần inventory/snapshot/operator retirement approval;
retain c protected/unattached, không state rm hoặc deprotect d.
Rollback chỉ schema-compatible task revisions/DB-backed simulator; không undo
SQL tự động. Schema/ownership mismatch hoặc JSON cũ: giữ gate, backup, dừng.

### Tiến độ và bằng chứng chuyển đổi

- Đã đọc workflow, engineering, inventory và compute replacement risks.
- Chưa gọi AWS, chưa xác minh live state/quota/pricing, chưa apply.
- Code và kiểm chứng cục bộ đã hoàn tất; giữ plan active vì các gate
  live AWS, chi phí, cutover dữ liệu và nghiệm thu thật chưa được phép chạy.
- Các input live và frontend thật chưa được cung cấp/kiểm chứng trong phiên.
- Local proof trong phiên chuyển đổi: `terraform -chdir=infra/bootstrap
  init -backend=false`, `validate`, `test`: đạt, 2 tests/0 failed.
- Maven/JDK21 qua `maven:3.9-eclipse-temurin-21`, scoped regressions:
  Payment `ProviderHttpContractTests` 6; Gateway `AlbProxyFilterTests,
  AlbProxyTests,HeadersTests,RateLimitTests,RoutingTests` 127; Identity
  `SigningKeyConfigTests,MediaConfigTests` 9; Product `MediaS3ConfigTests` 4.
  Tất cả đạt, không failures/errors/skips; không phải live ALB/S3 proof.
- Runtime Fargate đã có wrapper fail-closed, env template cho10containers,
  curl+jq trong10production images; secret mapping canonical và simulator DB
  credentials riêng. Đã build10production images; payment/simulator JRE
  containers xác nhận UID10001, curl+jq+keytool và file0600 đọc được.
- `bash -n` guards/release và `python3 -m unittest discover
  -s infra/aws/tests -v`:17tests đạt. Fixture bắt đầu từ filesystem riêng
  rỗng; proof bao gồm mkdir/configtree0700, PEM0600, metadata/IP replacement,
  merge/reject Spring JSON, secret/CA failures và exec status23.
- Payment–simulator real loopback fixture với PostgreSQL16/TLS:
  `PAYMENT_IMAGE=ecommerce/payment-service:fargate-runtime-proof
  SIMULATOR_IMAGE=ecommerce/payment-simulator:fargate-runtime-proof
  POSTGRES_IMAGE=postgres:16 python3 scripts/aws/tests/test_payment_pair_integration.py`:
  3tests đạt. Đã create/query/pay/confirm, nhận HMAC thật tại Payment,
  restart pair giữ ID/token/status/refund/tombstone, sai DB password/CA
  bị chặn. DB outage vẫn có thể health200 nhưng provider probe fail.
  Chỉ Order/metadata là HTTP fixtures; Eureka/Kafka tắt trong proof này,
  không phải checkout/Notification/email/AWS E2E.
- Đã loại AWS Compose A/B/C sau khi chuyển đủ env/config contracts sang
  template Fargate. Compose D config fixture đạt; thiếu KRaft cluster ID
  bị từ chối. Development Compose/up.sh/Dockerfile.dev giữ nguyên.
- Terraform ECS/network/IAM/ALB/bootstrap task/alarms và retention safeguards
  đã triển khai. Infrastructure owner chạy init/validate,8Terraform tests và
  21native infra tests đạt; gồm golden rendered D user-data không đổi và
  transition tắt retain-c bị planner từ chối vì prevent_destroy.
  Parent chạy lại `validate`,8Terraform tests và21native tests: đều đạt.
- Bootstrap image non-root `ecommerce-deployment-bootstrap:bootstrap-proof`
  đã build từ repo-root context: Python3.12, AWS CLIv2 và psql có sẵn.
  PG16 integration đã chạy Product V1–V6 rồi Boot/Hibernate validate,
  categories10, bootstrap lần2 giữ row, partial/wrong shape abort và8role
  isolation/TLS. Simulator hai test classes final đạt4tests; từng quan sát
  idempotent confirm POST409 chập chờn, không sửa behavior ngoài phạm vi.
- Final `python3 -m unittest scripts.aws.tests.test_bootstrap_db
  scripts.aws.tests.test_bootstrap_secrets -v`:8tests đạt. Product image
  chạy Flyway thật baseline0/V1–V6 rồi Hibernate validate; không tắt Flyway
  hoặc áp SQL thủ công để thay proof. Tám role giữ isolation; grant/revoke
  CREATE được kiểm chứng trên PG16; simulator không được grant.
- Các modules `test_operations,test_release,test_deploy,test_lifecycle,
  test_deploy_lease,test_kafka_runtime,test_migration_permissions`:38tests
  đạt. Gồm lease1/168 và reject0/169/end/forecast trước AWS; failure cleanup,
  marker/orphan recovery, current/previous publication, Kafka CLI/SSM/
  cluster-ID failures và repeat topic reuse giữ records.
- Kafka ID bootstrap chỉ generate bằng image pin trong Compose D khi
  operator đặt `--initialize-kafka` cho storage đã inventory là fresh.
  Existing ID reuse; missing khi chưa cho phép init hoặc malformed ID
  đều abort, không rotate/reformat. Đã chạy UUID generator bằng image thật
  với AWS boundary cô lập; chỉ ARN được in trong output bootstrap.
- Hai sơ đồ Draw.io và exports SVG/PNG/HTML đã đồng bộ, giữ layout
  Cloud/Region/VPC/AZ/Subnet. Slide9 cập nhật9ECS/10containers/8schemas.
  Native diagrams.net exports, XML graph/accessibility/asset validation
  và browser desktop/mobile390px đạt. `self_check.py --offline` và
  `verify_geometry.py` trên hai HTML đều0findings. Diagram lớn có local
  horizontal scroll; deck giữ canvas16:9 nên chữ nhỏ trên điện thoại.
- Validation hiện là local commands. Không tìm thấy workflow CI/hook
  entrypoint trong các config thông dụng đã kiểm tra; không cài hook hoặc
  sửa CI. Branch protection chưa kiểm chứng.

### Ngoại lệ migration và recovery đã được duyệt

PostgreSQL16 từ chối `CREATE SCHEMA IF NOT EXISTS payment_service` trong
Payment V1 dù schema đã tồn tại. Không sửa checksum/migration đã áp dụng.
Người dùng đã chọn cấp CREATE trên database tạm thời cho đúng Spring role,
chỉ khi writer tương ứng đã dừng; không cấp cho simulator hoặc giữ lâu dài.
Hiện chỉ Payment V1 cần ngoại lệ này; các migration service khác không có
CREATE SCHEMA nên coordinator không cấp quyền dư.

`bootstrap-db.py` hỗ trợ `BOOTSTRAP_ACTION=grant|revoke` và
`MIGRATION_ROLE=payment_app` bằng task bootstrap/master role riêng.
Grant kiểm tra schema owner, effective CREATE hiện chưa có và không còn
session của role. Coordinator xác minh services/tasks đều đã dừng, chạy
one-off, chờ STOPPED rồi revoke và xác minh effective CREATE=false.
Kể cả grant/start/health/stop lỗi vẫn thử revoke; không emit ready giả.

Object `operations/migration-permission.json` giữ recovery gate đến khi
toàn bộ deployment và manifest thành công. `lifecycle start` từ chối
marker còn tồn tại, one-off orphan hoặc thiếu deployment proof đúng
release/digest/task definitions. Không tự xóa marker/lock theo tuổi.
Nếu process chết hoặc revoke lỗi: giữ maintenance; operator kiểm kê và
dừng writer, chạy bootstrap task action=revoke với đúng role, xác minh
quyền đã mất rồi rerun deploy để tạo đủ proof. Không xóa marker để bỏ gate.
Trong cửa sổ grant, role có khả năng tạo schema khác; đây là rủi ro tạm
thời đã được duyệt, không phải runtime privilege.

### Handoff operator sau phê duyệt AWS/chi phí riêng

Không chạy Terraform đồng thời coordinator. Backend/state, tài nguyên
legacy, snapshot/volume inventory và maintenance phải được reconcile
trước live apply. Không có domain/frontend/account/CA/AMI/minor/digests
thật thì không thay bằng fixtures của tests.

Sau infra phasefalse, lưu `terraform output -json` ngoài Git. Chạy
`bootstrap-secrets.py --region ap-southeast-1 --profile ecommerce`;
chỉ thêm `--initialize-kafka` khi inventory chứng minh Kafka storage fresh.
Output gồm ARN maps và Kafka parameter ARN, không values.
`bash scripts/aws/release.sh --outputs "$TF_OUTPUTS_INFRA"
--release "$RELEASE_SHA" --profile ecommerce --secret-arns "$SECRET_ARNS"`
nhận output JSON đó mà không đòi apply lại để lấy secret ARNs. Checkout phải
clean và SHA đúng HEAD; chưa có commit/release thật được publish trong phiên.

Đưa `runtime_secret_arns`, `bootstrap_runtime_secret_arns` (lấy từ
`db_password_parameter_arns`), CA và app/bootstrap image digests vào inputs
phase true; services vẫn desired0. Sau apply đã được review, export outputs
mới và chạy `python3 scripts/aws/deploy.py --outputs "$TF_OUTPUTS_APPS"
--profile ecommerce --evidence-dir "$EVIDENCE_DIR" --hours "$HOURS"`.
HOURS phải1..168 và không vượt project_end_at/forecast. Deploy giữ maintenance
và yêu cầu writers cũ đều dừng trước bootstrap/migrate.

Build manifest immutable là `releases/<sha>/manifest.json`; deployment
manifest đầy đủ task definitions là `releases/<sha>/deployment.json`.
`releases/current.json` và `releases/previous.json` giữ bản đã deploy để
operator chọn rollback tương thích schema; không tự undo SQL hoặc dùng
binary simulator JSON cũ. Publication/restart đều kiểm tra target/digests.

`lifecycle.py start --outputs "$TF_OUTPUTS_APPS" --hours "$HOURS"` chỉ restart
bản đã có successful deployment proof; `stop` bắt buộc
`--confirm-no-inflight`. Không có automatic stop/watchdog. Operator phải
chạy stop trước lease end và kiểm tra RDS tự bật sau7ngày stopped.
Chỉ gỡ maintenance với explicit approval + actual API/provider/TG acceptance;
restore snapshot/RDS riêng, task-IP replacement/Eureka, direct-public-IP deny,
AWS IAM/S3 và HTTPS thật vẫn chưa được kiểm chứng trong phiên.

### Private SSM trial — approved 2026-12-07

Operator approved a four-hour private deployment trial without a domain, then
stopping application tasks, Kafka EC2 and RDS; a later continuous run is intended
for December 22–27. Public opening is not part of this trial.

- Add explicit `access_mode=ssm`; keep public mode as the unchanged default.
  Do not create ALB, public Route 53, ACM or public inbound rules in SSM mode.
  Only Kafka host D may reach Gateway8081 and simulator8089 for SSM forwarding.
- Local API/pay origins are `https://localhost:8443` and
  `https://localhost:8444`, served by a loopback-only TLS proxy over SSM tunnels.
  `https://localhost:8445` reserves a local frontend origin; no frontend is
  deployed or claimed working. Keep secure cookies and RDS verify-full.
- Authority for the private-access guard is the operator's explicit SSM-only
  trial request. Positive/negative Terraform and operator tests must prove that
  private mode rejects public exposure while retaining public-mode safeguards.
- Preflight verified AWS SSO for account 682872380618, Terraform 1.16.2 and
  Docker; Canonical AMI `ami-0e4f0eb7047bced24` and PostgreSQL16.16 are available
  in Singapore. Alert contact was supplied privately as a Terraform input.
- Operator confirmed that all current changes belong to the desired release and
  explicitly requested committing them. Exclude generated bytecode and local
  credentials/state from that commit. Never bypass clean-checkout or immutable
  release guards, or deploy an older HEAD as if it contained working-tree changes.
- Local proof passed: environment `terraform validate`; 11 Terraform runs
  covering public/SSM modes, null/domain/origin rejection and private CORS;
  21 infrastructure Python regressions; 44 scoped operator/release/lease/
  migration/local-TLS tests; 17 runtime guard tests; `bash -n release.sh`.
  Local HTTPS proof checks real TLS trust, secure/multiple cookies, streamed
  request bodies, malformed framing and upstream failure, not live AWS traffic.
- A read-only live plan against Singapore data sources passed in an isolated
  local-state preview: 224 creates, no updates/deletes, no public edge, CIDR
  ingress, NAT or interface endpoints; only Kafka EC2 D. Preview inputs use a
  provisional HEAD and must not be applied or published as a release.
- Live bootstrap created the private/versioned/protected Terraform state bucket.
  The actual S3-backed infrastructure apply created Kafka D, RDS and supporting
  resources but stopped on duplicate remote-host egress rules. Preserve their
  existing IDs using moved blocks into the single generic task-egress owner;
  review the recovery plan before applying it. No application task has started.
- Runtime SSM secrets are provisioned for eight credential-bearing containers.
  Discovery/Gateway have no secret map. Coordinator/release gates must match
  that producer/Terraform contract. Kafka downloads only the three known
  objects with GetObject; SSM runs explicitly quoted bash, not Ubuntu sh.
- The actual project cutoff is December28 00:00Z so a 120-hour start anywhere on
  December22 UTC fits. Forecast120 includes up to21days of retention and RDS
  automatic-restart overhead, not only five active days.
- Recovery planning exposed EC2 EIP readback drift and empty Cloud Map health
  config drift. Keep subnet auto-IP assignment disabled, let the separately
  managed EIP determine the instance's computed address, and explicitly request
  custom health config. PostgreSQL force-SSL uses pending-reboot apply semantics.
- The corrected recovery plan preserves EC2/RDS/EBS and both existing remote
  egress-rule IDs. It replaces nine newly created Cloud Map service records;
  live inventory confirmed zero registered instances and zero ECS tasks.
  Obtain operator approval for those replacements before applying recovery.
- Bootstrap receipt lookup derives `ecs/bootstrap/<task-id>` from the actual
  task ARN and boundedly waits for CloudWatch stream/event visibility; ECS's
  container response has no logStreamName. Latest scoped checks passed:
  37 operator/receipt/release tests, 11 Terraform runs and21 infra regressions.
- Operator cancelled the recovery approval. Do not replace Cloud Map services
  or resume the trial without renewed approval. Image publication and live
  SSM/API/provider acceptance remain pending; the deployment is not complete.
- Shutdown was observed after cancellation: Kafka EC2 `i-0269216770eeb7956`
  and RDS `ecommerce-cloud-course` both reached `stopped`. Pre-stop inventory
  confirmed zero ECS tasks. Keep databases, volumes, state and secrets intact.
- Keep this plan active for resumption. RDS automatically restarts after seven
  stopped days; retained storage/IP resources continue billing. No automatic
  infrastructure stop is installed.

### Resumed trial outcome — original four-hour window exhausted

- Operator renewed approval to resume the private trial. Nine empty Cloud Map
  services were replaced with custom health configured; EC2/RDS/EBS identities
  were preserved. Nine ECS services and immutable application/bootstrap task
  definitions now exist. API access remains private; no ALB/domain/ACM was added.
- Kafka host bootstrap was repaired in place: official HTTPS Ubuntu mirror,
  raw lsblk device identity and verified ext4 mount. Operator separately
  authorized initializing the newly created, unrecognized Kafka data volume
  `vol-0e810196e38a0179d`; root disk and RDS were excluded. An empty ext4
  lost+found is removed only by rmdir; recovered files still block startup.
- Published release `efc19d016c5a07589f94f70ba1818d2c4566b294` contains the
  repaired RDS-master ownership bootstrap, container SQL path and Product UTC
  JDBC startup options. Checkout signing key was re-encoded as standard Base64
  with identical key bytes; generator now emits the consumer's required format.
- Actual proof exists for database bootstrap, Kafka/topic startup and
  Identity/Product/Cart/Order/Payment migration startup. Payment CREATE grant
  was revoked and its exact receipt retained. Finance/Notification startup,
  steady-state nine-service deployment and SSM API/provider acceptance remain
  incomplete. Do not claim live application acceptance or publish a successful
  deployment receipt.
- The original compute window began around December7 13:18Z and exceeded four
  hours during recovery. Do not interpret retried lease writes as fresh budget
  authorization. Rollout was cancelled before raising desired counts; one
  owned one-off task was stopped. All nine services were observed at
  desired/running/pending0, the ECS cluster had no active tasks, and Kafka EC2
  was observed stopped. RDS was subsequently observed stopped as well.
  Keep the migration recovery marker and preserved data intact.
- Local proof after repairs: 11 Terraform runs and21 infra regressions;
  PostgreSQL16 non-superuser bootstrap/reuse and Product Flyway/Hibernate
  startup; 13 secret/release tests; 24 shutdown/Kafka/recovery tests. The RDS
  shutdown helper now polls actual status boundedly instead of invoking the
  nonexistent `rds wait db-instance-stopped` command.
- Resume only with a new explicitly bounded trial window; retain this plan
  active. RDS automatically restarts after seven stopped days, while storage,
  allocated EIP, image/log storage and discovery resources can continue billing.

### Private trial completed — renewed approval, fixed deadline

- Operator explicitly requested completion after the previous shutdown.
  Revalidated immutable release, five existing migration receipts, revoked
  Payment CREATE, stopped services and private isolation before starting.
- New fixed window: December7 18:17:28Z–22:17:28Z. Retries must preserve that
  deadline. A temporary operator-session watchdog starts native shutdown at
  22:02:28Z if necessary; this is not a durable AWS scheduler.
- RDS/Kafka resumed with retained data. Finance and Notification each produced
  healthy migration receipts. All nine ECS services stabilized and immutable
  deployment.json was published for the existing release; the recovery marker
  was cleared only after successful rollout.
- Actual HTTPS over SSM returned200 for public categories/products and401 for
  unauthenticated cart access. Simulator provider create/query/payment page
  worked. Replacing its Fargate task completed, but the existing SSM tunnel
  could no longer reach the destination; close/reopen SSM after task changes.
  The second controlled probe retained its identifier before replacement.
  After both replacement containers became healthy and SSM was reopened,
  provider transaction ID, PENDING status, amount/currency, expiry and payment
  URL hash matched the pre-replacement values. The payment page returned200;
  the provider query without its credential returned401.
- Final live snapshot: nine services, nine Fargate tasks and ten HEALTHY
  containers, with no pending tasks or extra deployments. Categories/products
  returned200, protected cart401, and simulator health200 through real trusted
  local HTTPS and SSM. Private receipts were saved under
  `releases/efc19d016c5a07589f94f70ba1818d2c4566b294/private-trial/` in the
  artifacts bucket: `private-api-proof.json` and
  `provider-persistence-proof.json`. Neither contains provider credentials or
  the payment URL/token; the latter retains a hash and synthetic pending ID.
- This proves private backend deployment and provider persistence, not frontend,
  complete checkout/webhook/refund behavior or public-ingress acceptance.
  Full-stack business acceptance and later five-day operation remain separate;
  do not reuse private smoke proof as permission to open public ingress.
- Private access was closed and native shutdown completed after acceptance.
  Independent AWS observation at December7 19:08:40Z confirmed all nine ECS
  services desired/running/pending0, zero active tasks, Kafka EC2 stopped and
  RDS stopped, within the fixed window. Private isolation was reverified;
  databases, volumes, secrets, images and Terraform state were retained.
- Saved `private-shutdown-proof.json` beside the two private trial receipts.
  The temporary local deadline watchdog was removed only after stopped states
  were verified. All trial access sessions are closed; no automatic future
  start/stop schedule is installed. Keep this plan active for later five-day
  operation and remaining acceptance, not because the private trial is pending.
- RDS restarts automatically after seven stopped days. Storage, allocated EIP,
  image/log and discovery retention still incur charges while compute is off.

### CloudFront default-domain public demo — requested 2026-12-08

- Operator requested CloudFront deployment without purchasing a domain. This
  authorizes a third access mode, cloudfront, alongside unchanged public-domain
  and private-SSM modes. Public demo scope is backend API plus simulator payment
  pages; no frontend source exists and no frontend or real-money payment
  readiness is claimed.
- Use one default CloudFront HTTPS hostname for API/pay and, unless a real SPA
  origin is supplied, the exact allowed browser origin. Do not invent or deploy
  placeholder frontend pages. Viewer HTTP redirects to HTTPS. API/auth/payment
  caching and error caching are disabled; credentials, cookies and query
  parameters must reach the origin without logging capability URLs.
- Origin is an internal ALB in private subnets through a CloudFront VPC origin,
  not an Internet-facing HTTP endpoint. Existing API/pay method/path allowlists,
  maintenance503 and actual provider-backed acceptance remain mandatory.
  Public provider-control, health, internal and actuator endpoints remain denied.
- Preserve per-client Gateway rate limiting: trust only ALB subnet peers; in
  CloudFront mode the viewer hop is immediately before ALB's final XFF hop.
  Ignore forged earlier hops and reject missing/malformed trusted hops.
  Direct-ALB and local modes retain their prior trust rules.
- Preserve existing compute/data identities, immutable images and secret values.
  Recalculate the all-in forecast including ALB retention and CloudFront usage
  before live apply; the accepted150USD forecast ceiling still applies. Keep
  public maintenance until new HTTPS API/provider proof passes.
- Local implementation is complete: Terraform validate and13 native plan runs
  passed, plus21 infrastructure regressions,59 operator/release/Kafka tests and
  134 focused Gateway proxy/header/routing/rate-limit tests on Java21.
  Negative cases cover spoofed/missing viewer hops, narrowed maintenance gates,
  invalid CloudFront origins, public ALB substitution and mismatched edge proof.
- Gateway proof first needed the uncached Maven JUnit provider; fetching it
  resolved the environment-only failure, and all selected tests then passed.
  Existing Service Discovery failure_threshold deprecation remains a warning.
- ECS desired counts remain operator-owned; Terraform ignores desired_count.
  ALB egress retains only standalone SG-reference rule ownership; there is no
  competing inline egress list. VPC-origin creation explicitly waits for IGW,
  CloudFront ingress and the maintained ALB listener/rules.
- Enforcement evidence is local only. No hook/CI/branch-protection changes were
  made, and no new CloudFront CI execution or required branch check is claimed.
- AWS SSO remains expired at the final pre-apply identity check. No CloudFront
  resource, new release image or live Terraform change has been applied.
  Operator must log in with profile ecommerce before live quota/pricing/plan
  checks. The runtime-choice form was cancelled: do not assume authorization
  for a new continuously running120-hour public window. Live acceptance,
  updated all-in forecast, fixed runtime and shutdown plan remain pending.
- Resume live work only after interactive SSO login and a public runtime choice.
  Preserve the validated SSM outputs; write CloudFront outputs separately after
  reviewing the real plan for protected-resource replacement and cost. Publish
  a new immutable Gateway image before starting CloudFront tasks: the previous
  image does not implement the additional trusted viewer hop.
- Deferred live checklist: verify account/quota/pricing, apply the reviewed
  private-origin edge, publish/apply immutable release digests, establish a new
  fixed trial deadline, start retained compute, obtain fresh provider-backed
  acceptance through CloudFront, then save public receipts/URLs/operator
  commands and the agreed shutdown state. Existing private receipts do not
  authorize opening the new public maintenance gate.
- Final API compatibility correction: custom error caching uses supported501,
  not unsupported505; the native plan checks the exact supported cacheable
  status set rather than only its length. Explicit zero error TTLs remain:
  [AWS documents default10-second error caching independently of cache policy](https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/custom-error-pages-expiration.html).
  [The supported custom-error list excludes505](https://docs.aws.amazon.com/AmazonCloudFront/latest/DeveloperGuide/creating-custom-error-pages.html);
  416 is not cached and needs no override.

### CloudFront trial retry — authentication account mismatch, 2026-12-08

- Operator asked to run a trial after logging in; use the existing conservative
  maximum4-hour trial scope, not a new120-hour public run. No billable trial
  deadline has started because live infrastructure work is still blocked.
- At04:15Z the ecommerce profile still failed with expired SSO. Its configured
  account is682872380618 and role AdministratorAccess. A fresh profile-specific
  device authorization was offered but timed out awaiting interactive approval.
  That confirmation link/code must not be reused.
- Read-only identity inspection found the active default profile belongs to
  account153483431434, not the deployed environment account. Do not switch to it
  or apply into that account. Operator must complete SSO for ecommerce; verify
  target account682872380618 before all live operations. No new AWS resources
  were created and no deployment/image publishing was attempted.
- Public Singapore ELB price-list snapshot20261125185832 quotes
  0.0252USD/ALB-hour plus0.008USD/used LCU-hour. Retaining an internal ALB for
  504hours would add12.7008USD before LCU usage/tax even with compute stopped.
  [Source](https://pricing.us-east-1.amazonaws.com/offers/v1.0/aws/AWSELB/current/ap-southeast-1/index.json).
  This is only an incremental price check, not a completed all-in forecast;
  CloudFront usage and actual retained-account costs still need reconciliation.
- Live implementation, public acceptance receipts/URLs and agreed shutdown
  remain deferred behind authentication. Preserve the existing SSM outputs and
  the deferred live checklist above; do not mark CloudFront deployment complete.

### Authenticated CloudFront trial — 2026-12-08

- Correct ecommerce SSO identity verified at04:39Z: target account682872380618,
  assumed AdministratorAccess role, not the unrelated default account.
  Live inventory confirmed nine desired0 services, zero active tasks, Kafka EC2
  stopped and RDS stopped before cutover.
- Cost Explorer usage excluding Credit/Refund reports0.9938488417USD through the
  current estimated billing interval. Retain the accepted120USD baseline,
  conservatively add that spend again,21-day ALB retention12.7008USD,
  124LCU-hours0.992USD,2USD CloudFront traffic allowance and10% incremental
  contingency: calculated138.2559288417USD, rounded forecast140USD, below the
  accepted150USD ceiling. Traffic allowance is a low-volume demo assumption,
  not an AWS hard spending limit; billing data can lag.
- Live CloudFront price quote: US HTTPS requests0.010USD/10,000 and outbound
  data0.085USD/GB for the first10TB. No free-tier credits are assumed.
- Initial real plan preserved EC2/RDS/EBS/ECS service identities but would
  replace the unused ALB SG only because its description changed. Restore its
  existing immutable description before apply; use standalone rule changes to
  enforce the new private-origin boundary without needless SG replacement.
- Fixed trial window:04:48:23Z–08:48:23Z, watchdog shutdown at08:33:23Z.
  No retry extends this window. Gateway image packaging succeeded locally;
  no new image release was pushed and no application compute was started.

### CloudFront account-verification block and verified cleanup

- VPC origin creation succeeded, but CreateDistributionWithTags returned403:
  `Your account must be verified before you can add new CloudFront resources.`
  AWS Request ID012c73f2-b570-48dc-a75c-a3ae0f29f466. The target account owner
  must contact AWS Support; do not switch accounts or bypass this service gate.
  No distribution/default-domain public URL was created.
- Reviewed rollback deleted only this trial's private ALB, listener/rules,
  target groups, CloudFront ingress rules and VPC origin. Deletion protection
  was disabled only on the newly created, tag-verified internal ALB to permit
  cleanup. Existing EC2, RDS, EBS, S3, ALB SG and nine ECS services were retained.
- Independent observation at05:12:49Z verified SSM mode/private isolation,
  all nine services desired/running/pending0, zero tasks, Kafka EC2 stopped,
  RDS stopped and trial ALB/VPC origin absent. Kafka volume identity and
  attachment were also verified unchanged. The temporary watchdog was stopped
  only after these checks.
- This restores private topology, NOT restart readiness. Rollback created nine
  new task-definition revisions. The read-only require_deployment_ready gate
  rejects refreshed outputs with `successful deployment proof does not match
  this release; run deploy before start`. Do not bypass this guard or overwrite
  the old immutable deployment.json to pretend acceptance.
- Current canonical operator-ssm.uVTSFO/applications-outputs.json now contains
  refreshed real SSM outputs, so old start commands fail closed before compute
  starts. The prior validated snapshot is archived in
  operator-cloudfront.nTIvYI/validated-ssm-outputs-before-cutover.json.
  Both directories remain private under the environment's ignored .terraform.
- Private failure and rollback evidence is saved in the artifacts bucket under
  operations/cloudfront-trial/20261208T044823Z/ as
  account-verification-block.json and rollback-proof.json. Immutable release
  receipts/current pointers were not modified. No public acceptance is claimed.
- Remaining live tasks are blocked by AWS account verification. After it is
  resolved, review current pricing/plan and remaining or newly approved runtime,
  publish an actual new immutable release and obtain matching fresh deployment
  proof before restart. Finish/re-query a fresh synthetic provider payment
  privately before public-page acceptance: its transaction ID is rendered only
  after PENDING ends. Then verify real CloudFront API/page/security behavior and
  record the agreed shutdown. No private fallback rollout was performed.
- The removed ALB no longer accrues retention hours; prior partial-hour usage
  and retained storage/IP/image/log costs can still appear on the bill.

### API Gateway HTTP API deployment — explicitly requested 2026-12-08

- Operator selected API Gateway as a different public HTTPS architecture, not
  a workaround to create restricted CloudFront resources. Correct ecommerce
  account682872380618 remains mandatory; CloudFront stays unused/blocked.
- AWS accepted creation of a route-free HTTP API ybgsjo6u0k at
  https://ybgsjo6u0k.execute-api.ap-southeast-1.amazonaws.com. This verifies
  service creation permission only: no stage/routes/backend or public acceptance
  exists yet. Import this exact owned API into aws_apigatewayv2_api.edge[0]
  before the main Terraform apply; do not create duplicate unmanaged APIs.
- New api_gateway mode uses HTTP_PROXY payload1.0 via VPC Link to an internal
  ALB HTTP80 in existing private subnets. Keep task public-IP egress and all
  compute/data identities; ALB ingress is VPC-link-SG only, then exact Gateway
  and simulator task ports. No domain, certificate purchase, CloudFront or
  frontend is required/created.
- Public routes are ANY /api/v1/{proxy+}, GET /pay/{token} and
  POST /pay/{token}/confirm only. Private ALB maintenance503 and method/path
  allowlists remain. Gateway owns auth/CORS; no edge cache, CORS duplication,
  response-cookie rewriting or logging of payment capability URLs.
- Integration overwrites path with $request.path and X-Ecommerce-Client-Ip with
  $context.identity.sourceIp. Gateway trusts this single literal only from
  private ALB subnet peers, never client XFF, and strips the transport header
  before forwarding. API Gateway and CloudFront trust modes are exclusive.
  This preserves existing per-client limits without inventing new quotas.
- Default API/pay/allowed-browser origins use the same real execute-api HTTPS
  endpoint. No frontend pages or full checkout acceptance are implied.
  Preserve the prior three access modes and immutable acceptance/deployment
  guards; a fresh terminal synthetic provider record and query are required
  before the public API/payment-page gate can open.
- The existing trial end08:48:23Z remains fixed, with shutdown budget reserved
  from08:33:23Z. Do not renew it on retries or silently begin a five-day run.
  Recheck remaining time, pricing and real plan before billable private-origin
  provisioning; route-free API creation has no hourly API resource fee.
- API Gateway pricing quote for Singapore is1.25USD/million HTTP API requests
  for the first300million. Keep the conservative140USD total forecast and
  low-volume traffic allowance; do not interpret it as a hard spend cap.
- Local proof completed: Terraform validate,16 native security plans,
  21 infrastructure regressions,63 operator/release/Kafka tests and138 focused
  Gateway proxy/header/routing/rate-limit tests passed. The Gateway image with
  the overwritten source-IP mode was packaged successfully.
- API mode deliberately requires null frontend_origin and derives its allowed
  browser origin from the execute-api endpoint; no external SPA is configured.
- Before live gate opening, operator rollback coverage was tightened so both
  delete-rule and its immediate verification are inside the existing restoration
  try. A read failure or lost delete response must recreate verified503
  maintenance, not leave the edge open. Regression exercised both failures in
  public and API Gateway modes;34 affected operator tests passed.
  This is an operator-only fix; published application images remain release
  71cbfb3efda67b7358ac150d2fb3b8f2fb884d31.
- Live acceptance then observed the ALB data plane still serving its exact
  maintenance503 after delete-rule and the control-plane read had succeeded
  (Server awselb/2.0, body maintenance). The operator now waits at most60 seconds
  only for that rule's exact fixed-response body/server pair. Other backend
  errors still fail immediately and restore maintenance.35 affected operator
  tests passed, including propagation success, backend mismatch and timeout
  in both public and API Gateway modes. The original shutdown deadline is
  unchanged.
- Live API Gateway acceptance passed through
  https://ybgsjo6u0k.execute-api.ap-southeast-1.amazonaws.com:
  products/categories200, unauthenticated cart401, hostile Origin403 without
  CORS permission, provider-backed terminal payment page200, seven private or
  wrong-method paths404. A uniquely correlated Gateway log confirmed that
  forged X-Ecommerce-Client-Ip/X-Forwarded-For were not trusted and the observed
  client address was global; the address itself was not copied into the receipt.
- All nine tasks/ten containers were observed healthy at the deployment-ready
  checkpoint. The fresh private simulator probe created and queried a synthetic
  1000VND payment, completed it FAILED, then matched its transaction ID on the
  public page. No real checkout/webhook/refund acceptance or real money is
  claimed. Redacted public evidence is stored at
  operations/api-gateway-trial/20261208T044823Z/public-acceptance-summary.json
  in the project artifacts bucket; credential and capability token remain private.
- CORS probe scope: the only configured browser origin is the execute-api
  origin itself (no external SPA). Same-origin GET200 and OPTIONS401 were
  observed. CorsFilter explicitly bypasses same-origin requests before its
  preflight branch, so that manual OPTIONS is ordinary authenticated traffic,
  not a browser cross-origin preflight. Unknown origins are denied403.
  An external frontend's allowed credentialed preflight is not claimed.
- After acceptance, simulator-only SSM access was closed. Stopped state was
  verified at2026-12-08T08:15:24Z and again at08:20:20Z: all9 services
  desired/running/pending0, cluster0 active tasks, RDS stopped, Kafka EC2 stopped.
  The exact RDS resource identity and both Kafka EBS volume IDs were retained.
  Public HTTPS returned the actual ALB503 maintenance response. The original
  08:48:23Z trial end was not extended; compute stopped before the08:33:23Z
  shutdown guard, which was then disarmed. A five-day run was not started.
- Native gate recreation produces a new ALB rule ARN. The verified existing
  rule was adopted into aws_lb_listener_rule.cloudfront_maintenance[0], then a
  reviewed refresh-only plan updated state/outputs with no managed AWS writes.
  The immutable application deployment proof remains valid. Actual API Gateway
  outputs are in infra/environments/cloud-course/.terraform/operator-apigateway.U369gS/outputs.json;
  the old operator-ssm.uVTSFO/applications-outputs.json canonical file was backed
  up and refreshed to API Gateway mode so earlier commands do not use stale
  SSM-only metadata.
- Final redacted proof and stopped-state receipt are saved under
  operations/api-gateway-trial/20261208T044823Z/{trial-final,stopped-state}.json
  in the project artifacts bucket. Application release remains
  71cbfb3efda67b7358ac150d2fb3b8f2fb884d31; operator safety fixes are commits
  88a966dc5b and70d0d6e112, with35 affected operator tests passing after the
  final code edit. Forecast140USD is not an actual bill or a hard spending cap.
  ALB/public IPv4/storage/retained images and logs remain billable while compute
  is stopped; RDS automatically starts after seven stopped days.

### Uniform collector memory — 2026-12-23

- Set both collectors to 512 MiB. Preserve app and simulator limits, CPU,
  live image digests and lease. Finance needs 3072 MiB and Discovery 2048 MiB.
  Product already matches. Roll Payment last after checking for transactions;
  retain all prior task revisions for rollback under the operator lock.
- Gross USD 55.27 plus 111 hours of the prior USD 71/144 h compute estimate,
  USD 1.23 for two extra GiB at USD 0.00553/GiB-hour, USD 19 allowance and
  USD 1 rolling overlap, with 10% incremental contingency and USD 3 frontend:
  under USD 143 at low traffic. Keep conservative USD 149 forecast.
  Private receipts: `.terraform/operator-uniform.OT23tO/`.
- Completed: Finance `:12`, Cart `:14`, Discovery `:16`, Notification `:14`,
  Order `:16`, Identity `:15`, Gateway `:15`, Payment `:14`. Product `:14`
  unchanged. No application image, environment, secret references or command
  changes. All nine tasks healthy, 18 collectors running at 512 MiB each,
  nine fresh Latency series and sampled Finance/Payment traces.
- Reconciled eight task/service bindings and outputs using isolated imports,
  refresh and an output-only plan. Read back remote state and released lock.
  The private import workspace used Discovery's live `f2dddc79` metadata and
  image, not the common `74bc8122` release. This is not a new release proof.
  Review the next release plan for Discovery and maintenance before applying.

### Product, Notification and Order collectors — 2026-12-23

- Scope: grant Product OTLP writes only on the regional default dataset,
  raise its OOM-killed sanitizer and the three CloudWatch agents to 512 MiB,
  retain task sizes, verify Notification log delivery and reconcile six ECS
  revisions without touching routing or the separate Discovery image drift.
- Use `.terraform/operator-collectors.YtHOPP/` for private receipts. Keep the
  operator lock, snapshot state and policy, preserve old task revisions for
  rollback. Do not force state writes or apply a maintenance rule.
- Completed ECS updates: Product `:14`, Notification `:13`, Order `:15`.
  Verified new Application Signals Latency and X-Ray traces for all three,
  fresh Notification EMF log delivery and no repeated 403 or cancellation
  errors in the new agent streams. Product's dedicated OTLP dataset write
  was allowed by custom policy simulation; direct PromQL returned no series,
  so OTLP dataset ingestion is not independently proven. Principal simulation
  returned an Organizations denial even for working X-Ray writes.
- Reconciled the six service/task bindings and Product inline policy using
  isolated Terraform imports, refresh and output-only changes. Checked the
  remote snapshot before publishing without force, read back the six live
  revision matches and verified no configuration diff with `-refresh=false`.
  This is not a full drift check: Discovery and maintenance are unchanged.
  Released the lock. Finance agent separately exited 137; app remained healthy.

### Identity CloudWatch Agent and fleet review — 2026-12-23

- Identity `:13` agent exited 137 (OOM). Roll only Identity under the same
  lock protocol, keeping the 3072 MiB task and raising `cwagent` to 512 MiB.
  Retain `:13` for rollback. Reuse `.terraform/operator-cwagent.NwpTbj/`.
- Review per-container memory samples, export errors and live telemetry.
  No other service changes authorized in this step.
- Completed via ECS `identity-service:14`, lock released. Identity API 200,
  21 X-Ray trace summaries and fresh Latency datapoints. All nine tasks
  healthy with both collectors running. Reconcile this revision alongside
  Gateway and Payment in the next maintenance release.
- Ten-hour Container Insights review (running task samples only): agent
  peaks Notification 235, Product 229 and Order 204 MiB of 256. Minute
  samples can miss OOM spikes. Product OTLP metric exports returned 403
  for `cloudwatch:PutMetricData` on `dataset/default` despite fresh Latency
  data. Notification had canceled PutLogEvents calls. No IAM changes.

### Gateway and Payment CloudWatch Agent memory — 2026-12-23

- Both `cwagent` containers exited 137 (ECS OutOfMemoryError); all nine
  sanitizers ran the corrected image. Raise only these agents to 512 MiB,
  keeping task sizes, application images, lease and public routing unchanged.
- Roll Gateway first, then Payment (single replica, brief downtime) after
  checking payment activity. Verify both agents, targets, API and telemetry.
  On regression restore the previous task contents under the operator lock.
  Private inputs and receipts: `.terraform/operator-cwagent.NwpTbj/`.
- Completed under the operator lock via ECS register/update, not Terraform
  apply: the targeted plan would recreate the maintenance rule. Only
  `cwagent.memory` changed. Gateway `:14` and Payment `:13` completed, targets
  healthy, both services emitted Application Signals Latency and X-Ray traces,
  products/categories HTTP 200. Lock released. Terraform validation and 20
  security tests passed. See `live.json` for current revisions; reconcile
  Terraform at the next maintenance release. Never apply the saved plan.
- At final check all nine services were healthy, but Identity's 256 MiB
  `cwagent` had separately exited 137 (OOM). Identity was not redeployed.

### OTEL sanitizer & CWAgent fix — 2026-12-22

- Diagnosed `ConnectException: Failed to connect to /127.0.0.1:4318` across all
  9 ECS services: `otel-sanitizer` exited immediately with code 1 due to
  `permission denied` reading `/etc/otelcol-contrib/config.yaml` as non-root.
  Also found `cwagent` `AccessDeniedException` on `/aws/service-events/{svc}`.
- Fixed `COPY --chmod=0444` in `infra/aws/observability/{sanitizer,cwagent}/Dockerfile`,
  rebuilt and validated non-root config readability locally, and pushed
  `observability-sanitizer:chmod-fix-20261222` (`sha256:e6cb9d96afdb267294e9fb7a52ef1c4204b3dfa0e2adc3fd9b9844a3ae014cd9`).
- Added 7-day `/aws/service-events/{service}` log groups + task IAM write
  permissions and `startPeriod = 180` for `discovery`, `product`, and `cart`
  in `ecs.tf`. Terraform tests 20/20.
- Applied via `.terraform/operator-otel-fix.j83fn3/` under operator lock,
  released lock, and verified `otel-sanitizer` `RUNNING` with zero
  `127.0.0.1:4318` connection errors and zero `AccessDeniedException` errors.

### ECS Fargate Auto Scaling — 2026-12-22

- Owner approved Target Tracking Auto Scaling for the five stateless hot-path
  services (`gateway-service` 1–3, `product-service` 1–3, `order-service` 1–2,
  `identity-service` 1–2, `cart-service` 1–2) in `ecs-autoscaling.tf`,
  excluding single-replica `discovery-service` and `payment-service`
  (co-located `payment-simulator`). Peak DB pool stays <= 65 connections on
  `db.t4g.small`.
- Updated `scripts/aws/lifecycle.py` to suspend scaling before `desiredCount=0`
  on `stop` and resume after `running=1` on `start`. Terraform tests 20/20,
  `test_lifecycle.py` 15/15.
- Completed 15:48Z via `.terraform/operator-autoscaling.etbNjs/autoscaling.plan`
  (`14 added, 0 changed, 0 destroyed`) under operator lock, then released lock
  and saved `outputs.json`. Verified 5 live scalable targets and 9 Target
  Tracking policies on AWS without restarting any running task.

### SQS checkout delivery — 2026-12-22

- Owner requested provisioning SQS and enabling `order-service` checkout
  delivery so checkouts create live `payment-simulator` links.
- Added encrypted Standard SQS queue `ecommerce-cloud-course-checkout-expiry`
  (`sqs_managed_sse_enabled = true`), scoped least-privilege SQS permissions
  exclusively to `order-service` task role, and merged
  `ORDER_CHECKOUT_DELIVERY_{ENABLED,REGION,QUEUE_URL}` onto `order-service`
  in `ecs.tf` (leaving the other 8 services untouched). Terraform tests 20/20.
- Completed 15:01Z via `.terraform/operator-sqs-checkout.NPRRUJ/sqs-checkout.plan`
  (`2 added, 2 changed, 1 destroyed`) under operator lock, then released lock
  and saved `outputs.json`. `order-service:13` reached `PRIMARY`/`COMPLETED`
  (1/1 running); live logs confirmed `POST /internal/v1/payments/checkouts/{id}/provider-session`
  returned `200` and SQS recorded the delayed expiry message.

### Demo rate limits — 2026-12-22

- Owner requested Gateway sensitive/general 600/60000 and Identity register/login
  300/600 with existing windows. Scope: Gateway and Identity on Fargate, not
  CloudFront or API Gateway. Identity cold starts took up to 147s; use a 180s
  container start period without changing health probes.
- Use `.terraform/operator-limits.dELu9H/` with the checkout inputs. Preserve
  Order revision, lease, original release proof and pending checkout warning.
  Roll back via previous rate limits and a reviewed two-service plan.
- Completed 14:46Z. Applied saved `limits.plan` (2 added, 2 changed, 2
  destroyed) under operator lock, then released lock and saved `outputs.json`.
  `gateway-service:12` and `identity-service:12` reached `PRIMARY`/`COMPLETED`
  (1/1 running) with all 9 ECS services stable and the 4 `*_RATE_LIMIT_*` env
  vars verified on the active task definitions; live CloudFront smoke checks
  `GET /api/v1/categories` and `GET /api/v1/products` returned 200.

### Checkout credential repair — 2026-12-22

- Trace `6b2a78cf5fcea3d3b20d0fd4d2082de1`: Finance commission returned 401
  before Order commit. The historic Order outbound parameter is already used
  by Finance → Order. A temporary SSM change made both directions equal;
  restored Finance inbound v1 as v3 and redeployed Finance.
- Owner approved an Order-only task revision and scoped execution-role read.
  Use `.terraform/operator-checkout.r9ZIzc/checkout.tfvars.json` plus CloudFront
  profile; keep original release proof, lease and shutdown deadline. Start
  requires a fresh release after this revision. Roll back with the previous
  frontend inputs and a reviewed Order-only plan, never by merging tokens.
- Order revision 11 rolled back: ECS stopped cold starts after ~88s while
  observed JVM startup took 131–139s. Revision 12 with 180s start period
  completed; nine services stable. Bootstrap tests 7/7, Terraform tests 20/20.
  Live request `d6d27463-03a6-4bb0-a4fd-4398ea88a99a` returned 202, Finance 200.
- Owner explicitly deferred SQS. Delivery remains disabled; test checkout
  AWAITING_PAYMENT/NONE, no link, one unit reserved (20 → 19). Private
  `smoke-state.json` in the checkout work directory identifies the session.
  Resolve pending work before confirming no in-flight checkouts.

### Storefront cutover — 2026-12-22

- Owner approved release of frontend `e095363` from `quanpm2008/ecommerce-frontend`
  on the existing API distribution and a main-only OIDC publisher via unmerged
  PR. Independent private S3 bucket, signed reads, assets cached, uncached
  index and unchanged private ALB for API/payment. No compute restart.
- Working directory `.terraform/operator-frontend.6ex7AU/`. Existing lease and
  manual shutdown remain binding. Gross USD 46.70 plus the full original
  six-day USD 90 allowance with 10% contingency and USD 3 for frontend gives
  USD 148.70 rounded to 149 for low traffic. Recheck spend before extensions.
- Check live distribution ETag against state, hold operator lock, review
  saved plans without refreshing the intentionally absent maintenance rule.
  Provision with `serve_frontend=false`, upload build before enabling. Reject
  changes outside frontend resources, forecast and in-place distribution.
  Roll back routing with `serve_frontend=false`, preserving bucket versions.
- Completed 12:46Z. Provisioned ten new resources then updated only distribution
  `E3EZUGBYFRSXAZ` in place. Direct bucket read 403. Browser rendered categories,
  login and the existing simulator receipt. Products 200 with empty data, cart
  401, hostile Origin 403, private paths 404. Nine ECS services stable. Lock
  released and canonical outputs updated. [Frontend PR #4](https://github.com/quanpm2008/ecommerce-frontend/pull/4)
  merged as `4e46f0b`. The initial upload used its publisher locally. After
  matching the IAM trust policy to GitHub's immutable main-branch subject,
  [attempt 2](https://github.com/quanpm2008/ecommerce-frontend/actions/runs/51062120432/attempts/2)
  passed OIDC authentication, S3 publication and CloudFront invalidation.

### Six-day backend startup — 2026-12-22 local

- User approved six days from 2026-12-21 18:21:44Z with manual shutdown by
  2026-12-27 18:21:44Z. Use the earlier effective lifecycle lease for stopping.
  No AWS scheduler; renew SSO before draining. Stop on failed acceptance.
- Private operator directory `.terraform/operator-backend.ECamf2/` under
  `infra/environments/cloud-course`, `backend.tfvars.json` plus CloudFront
  profile. Forecast-only Terraform apply, no resource changes. Spend USD 45.20;
  144h at 3.75 vCPU, 21 GiB, t3.medium, db.t4g.small, ALB, one LCU and
  ten IPv4 addresses costs about USD 71. Allow USD 19 for billing lag,
  monitoring, traffic, storage and startup plus 10% incremental contingency:
  USD 145 rounded, low traffic only. Check spend during the window.
- Reuse release `74bc8122c4` after verifying manifest, maintenance and idle ECS;
  fresh deploy required before lifecycle start. No manual marker deletion.
- Deploy and acceptance passed. Seven migration receipts, Payment CREATE
  revoked, immutable deployment published. Nine services 1/1/0; ten application
  containers healthy. Verified provider receipt in browser, API 200, anonymous
  cart 401, hostile Origin 403, private paths 404. Effective lease ends
  2026-12-27T18:19:32Z. Manual stop still required. Nine nonessential sanitizer
  containers stopped; Identity logged permission denied on the collector config.
  No telemetry bypass. See runbook for shutdown and current inputs.

### CloudFront API cutover — 2026-12-21

- Operator approved recovery of the expired 14 December deployment, then an
  API-only cutover under maintenance. Preserve the separate S3 media distribution
  `EOV1ZC7UPQ6M3` and its existing GetObject grant; do not grant the API
  distribution or artifacts bucket access. No new application window.
- Recovery started 14:14:26Z; stop guard 17:59:26Z, deadline 18:14:26Z.
  Lease and lock owner matched; the Product migration marker had no grant role.
  Keep the marker until a complete deploy. Private work directory:
  `.terraform/operator-cloudfront.Ug0LRv/`. Roll back using the saved API
  Gateway inputs if cutover fails; never delete the media distribution.
- Revised maintenance forecast through 28 December 00:00Z: gross USD 43.50,
  two days billing lag allowance USD 10, seven days at USD 5/day (recent daily
  spend with compute running, includes ALB), USD 2 CloudFront traffic and USD
  6.50 monitoring reserve, plus 10% on incremental spend: USD 102.35 rounded
  up to USD 103. No five-day compute run included; reforecast before starting.
- Completed edge-only cutover at 14:37Z. Product task stopped; nine services
  0/0/0, no active tasks, EC2 and RDS stopped. Both locks released in sequence.
  Distribution `E3EZUGBYFRSXAZ` and private origin deployed; HTTP 301 → HTTPS
  503 from ALB, both S3 policies unchanged. Canonical outputs and monitoring
  expectation updated. Terraform post-apply plan clean. See the [runbook](../../aws-cloudfront-runbook.md)
  for active inputs. Application migration and provider acceptance remain open.

### CloudFront cutover retry — approved 2026-12-11

- Operator approved replacing the API Gateway endpoint with CloudFront's default
  HTTPS hostname, including deletion of the old API/VPC Link resources. Keep
  the internal ALB and all retained compute/data identities. No domain purchase,
  frontend deployment or full checkout acceptance is included.
- Trial is at most four hours from the first live mutation; record fixed UTC
  start/end and begin shutdown at least fifteen minutes before the deadline.
  Stop compute immediately after acceptance; retain CloudFront/ALB. Retry must
  not renew the deadline. Relative operator leases do not install automatic stop.
- Fresh preflight confirmed account 682872380618 through ecommerce SSO,
  nine services at desired/running/pending0, no running/pending tasks, Kafka EC2
  stopped, RDS stopped and retained Kafka volume attached. Fargate quota is8vCPU.
- Gross spend excluding credits/refunds is4.2345902816USD. Conservative accepted
  baseline120USD plus that spend again, remaining ALB retention,124LCU-hours,
  2USD traffic allowance and10% incremental contingency calculates139.16USD,
  rounded forecast140USD, below150USD. This is not a hard spending cap or bill.
- CloudFront uses pay-as-you-go: the Free $0 plan does not support private VPC
  origins. Viewer HTTPS does not encrypt the configured HTTP80 VPC-origin hop.
  The previous account-verification403 may still block creation; SSO success
  alone does not resolve that service gate.
- Runbook: [CloudFront backend demo](../../aws-cloudfront-runbook.md).
  No CloudFront deployment/acceptance is claimed at this preparation checkpoint.
- Actual fixed trial window:03:46:52Z–07:46:52Z, with shutdown budget from07:31:52Z.
  Backend compute was never started; no public provider probe or CloudFront
  acceptance occurred. No image/release manifest was published for preparation
  commit81c042803ece356c0d8cae26da0b0a8dab5d49d4.
- VPC origin creation completed, but CreateDistributionWithTags again returned
  account-verification403, Request ID598c0fe2-9c34-42ff-9b5d-ae6548fb0757.
  No distribution/default-domain URL exists. Account owner must contact AWS
  Support; successful SSO/Admin access does not bypass this restriction.
- Reviewed rollback restored API Gateway mode and removed the new VPC origin
  and CloudFront ingress. The old API was deleted during cutover, so the restored
  endpoint is https://pvygfvypy9.execute-api.ap-southeast-1.amazonaws.com,
  not the previous ybgsjo6u0k hostname. Actual GET products returns503 maintenance.
- Independent observation at04:05:30Z confirmed nine services at0/0/0, zero
  RUNNING/PENDING tasks, Kafka EC2 stopped and RDS stopped. RDS resource ID,
  Kafka EBS identity/attachment, ALB/listener/target groups/SG were retained;
  zero CloudFront VPC origins remain.
- Fresh task definitions/edge identities do not match the old immutable
  deployment.json. Read-only require_deployment_ready was executed and correctly
  rejected restart with `successful deployment proof does not match this release;
  run deploy before start`. Keep this guard and old receipts intact.
- Current private outputs and rollback input are in
  `.terraform/operator-cloudfront.UNI5Sj/{outputs.json,before.tfvars.json}`.
  Canonical operator-ssm.uVTSFO/applications-outputs.json was archived then
  atomically refreshed to the actual restored API Gateway outputs.
- Redacted account-verification-block.json, rollback-proof.json,
  restart-guard-proof.json and trial-final.json are stored in the artifacts bucket
  under operations/cloudfront-trial/20261211T034652Z/. No credential/capability
  token or provider URL is published. No automatic restart schedule was installed.
- Local proof: Terraform validate and16native security cases passed,
  47operator tests and1edge-ordering test passed. Existing Service Discovery
  failure_threshold deprecation remains a warning. Live CloudFront remains
  blocked by account verification; retained ALB/storage/IP/image/log costs remain.

## Lịch sử baseline EC2 (đã bị thay thế bởi kế hoạch ECS phía trên)

## Tiến độ triển khai — 2026-11-30

- Đã chuẩn bị Dockerfile production cho chín service và payment-simulator:
  Maven 3.9/Temurin 21 build JAR, Temurin 21 JRE runtime, curl,
  UID/GID 10001:10001 và Java chạy trực tiếp làm PID 1.
- Đã giữ nguyên Dockerfile dev cũ tại Dockerfile.dev của chín service;
  compose.yaml và up.sh chọn các file dev này. Simulator dùng image JAR mới.
  Không thay token, seed hay datasource development.
- Kiểm chứng: docker build --network=host thành công cả 10 module;
  chạy container riêng cho từng image xác nhận UID/GID, JRE 21, curl,
  đọc được JAR và không có Maven/source trong runtime.
- Smoke discovery /actuator/health và simulator /__sim/health thành công
  trong container network none, không publish cổng và đã xóa container thử.
  Discovery dùng nguyên cấu hình module; không tắt eureka.client.enabled
  vì Eureka Server cần bean client nội bộ để khởi động.
- bash -n up.sh và docker compose config --quiet với datasource fixture
  không chứa secret đều đạt. Chạy up.sh với Docker giả lập xác nhận chọn
  đúng chín Dockerfile.dev, simulator production và project ecommerce.
- Đã tạo bốn AWS Compose manifest trong infra/aws/ theo tiến độ ngày 2026-12-01 bên dưới.
  Chưa triển khai ALB/ACM, IAM media, Terraform, secret renderer, database bootstrap
  hoặc release/deploy; chưa chứng minh kết nối RDS/network AWS hay E2E.
- 2026-12-01: Theo yêu cầu người dùng, cập nhật thiết kế sang một ALB + ACM
  thay reverse proxy trên EC2. Đây chỉ là cập nhật kế hoạch; chưa triển khai
  ALB/ACM, chưa kiểm chứng proxy trust mới và chưa xác minh dự toán mới.
- 2026-12-01: Người dùng chốt đặt runtime manifest/SQL dưới infra/aws/ thay deploy/aws/.
  Đã tạo compose.a.yaml (Discovery/Identity/Gateway), compose.b.yaml
  (Product/Cart/Order), compose.c.yaml (Payment/Finance/Notification/simulator)
  và compose.d.yaml (Kafka), kèm start-service.sh; không thay Compose development.
- Manifest dùng image repository@sha256:digest bắt buộc, host networking,
  private-IP Eureka, Hikari max5/min1, JDBC verify-full + CA bundle chỉ đọc,
  configtree chỉ đọc, RAM/swap/log limits và graceful stop theo thiết kế.
  Không nhúng credential hoặc mount source/Maven; không có ports/build/depends_on.
- Input không chứa secret cần có trước config: HOST_A_PRIVATE_IP đến HOST_D_PRIVATE_IP,
  RDS_HOST, RDS_CA_BUNDLE, MEDIA_BUCKET, FRONTEND_ORIGIN, PAY_PUBLIC_ORIGIN,
  API_PUBLIC_ORIGIN, ALB_TRUSTED_CIDRS, KAFKA_CLUSTER_ID và từng
  *_IMAGE_REPOSITORY/*_IMAGE_DIGEST.
  RUNTIME_ROOT mặc định /run/ecommerce; simulator đọc payment-simulator.env
  bằng env_file.format: raw, cần Docker Compose hỗ trợ tùy chọn này.
  Tên configtree bắt buộc được liệt kê tại REQUIRED_CONFIG_KEYS của từng service;
  renderer phải tạo đúng các dotted property, không thay bằng uppercase env keys.
- start-service.sh chặn config key thiếu/rỗng/không đọc được, env credential rỗng,
  URL không HTTPS hoặc wildcard. Với Kafka/simulator, guard đọc host
  /proc/1/mountinfo bind read-only và chỉ chạy writer nếu đúng host data path
  là filesystem ext4/xfs riêng; create_host_path:false không tạo thư mục thay
  volume thiếu. Host bootstrap vẫn chịu trách nhiệm mount EBS theo UUID,
  đúng ownership/quyền; Compose không tự format hoặc cấp quyền volume.
- Kiểm chứng local: bash -n guard; python3 -m unittest discover -s infra/aws/tests -v
  đạt 8 test với các edge case secret/env/HTTPS/mount và exit status.
  docker compose --env-file /dev/null -f infra/aws/compose.<host>.yaml config --quiet
  đạt cả bốn với fixture không chứa secret thật; kiểm tra cấu hình JSON đạt
  và thiếu image digest/cluster ID trả lỗi. Test container xác nhận UID10001
  đọc root:10001 mode0440, từ chối0400; hai image writer từ chối data mount
  thiếu qua host mount table thật, không chạy writer hoặc in giá trị secret.
- Đã pull apache/kafka:4.4.0, pin digest trong compose.d.yaml.
  Smoke Compose local network none: simulator nhận đúng env chứa ký tự dollar,
  health2xx và giữ payment qua restart, state mode0600; Kafka giữ message và
  meta.properties qua restart với micro-fixture một partition/direct assignment.
  Test có consumer group đã timeout ở local; không coi consumer-group integration
  là đạt. Positive persistence smoke dùng thư mục tạm và mountinfo fixture,
  không thay proof EBS/RDS/SG hoặc deployment bốn máy; container thử đã xóa.
- Còn gate trước deploy: live ALB/ACM/SG và instance-role S3 chưa kiểm chứng;
  giữ maintenance cho đến khi đạt các gate thực tế. Topic inventory/bootstrap,
  secret renderer, Terraform, IAM role/policy và bucket AWS chưa được cấp phát/
  kiểm chứng. Broker healthy không chứng minh event contract Notification đúng.
  Product phải chạy base SQL trước Flyway trên DB mới. Các bước code/Compose
  chưa gọi AWS/tạo tài nguyên, chạy SQL hoặc seed.
- 2026-12-02: Đã triển khai awsMode ở Identity và Product, mặc định false qua
  ${IDENTITY_MEDIA_AWS_MODE:false} / ${PRODUCT_MEDIA_AWS_MODE:false}.
  AWS S3Client/S3Presigner dùng DefaultCredentialsProvider, bỏ local endpoint,
  path-style và static credential từ MediaProperties. Local vẫn dùng SeaweedFS.
  HeadBucket AWS lỗi403/404/NoSuchBucket/SDK -> storage503, không CreateBucket
  hoặc cache readiness sai; signing/credential failure cũng trả503.
  Log lỗi chỉ ghi loại exception, không ghi SDK message có thể chứa URL/token.
- Đã chạy Maven bằng maven:3.9-eclipse-temurin-21 trong Docker (host thiếu Maven,
  Java mặc định17). Product: MediaS3ConfigTests,S3MediaStorageTests,MediaServiceTests,
  ProductServiceImplTests đạt16/16. Identity: MediaConfigTests,MediaStorageTests,
  MediaUnavailableEndpointsTests,AvatarEndpointsTests,AvatarsTests,SigningKeyConfigTests,
  PublicSellerEndpointsTests,AccountEndpointsTests,SellerAccountEndpointsTests
  đạt58/58; không lỗi hoặc skip. AvatarEndpointsTests upload/attach/download
  PNG qua SeaweedFS thật và PostgreSQL Testcontainers, không dùng Supabase.
- Test AWS mode dùng session credential fixture được restore sau mỗi test,
  kiểm chứng PUT/GET URL HTTPS virtual-host S3 Singapore có session token,
  bỏ qua local URI không hợp lệ và giữ local path-style/static-key behavior.
  Test env-source kiểm chứng đúng hai tên biến Compose *_MEDIA_AWS_MODE.
  Test SDK/bucket/signing failure và API/caller xác nhận503, local auto-create
  còn hoạt động và HEAD thất bại được retry trước khi cache success.
- Đã thử lsp references trước đổi record; Java LSP không có jdtls trên PATH,
  nên dùng reference inventory bằng text và compiler/test của cả hai module.
  Chưa tạo/gắn IAM role hoặc bucket; chưa chứng minh PUT/finalize/read bằng
  EC2 instance role, unsigned403 hoặc C/D role denied. Các live AWS checks
  của bước3 vẫn là gate sau khi Terraform/IAM/network được triển khai.
- 2026-12-02: Đã triển khai Gateway ALB mode bằng AlbProxyProperties/AlbProxyFilter,
  mặc định disabled qua GATEWAY_ALB_ENABLED=false. Khi bật, bắt buộc
  GATEWAY_ALB_TRUSTED_CIDRS, GATEWAY_ALB_PUBLIC_ORIGIN là HTTPS origin443
  không userinfo/query/fragment hoặc path ngoài /; SERVER_FORWARD_HEADERS_STRATEGY=none;
  cấu hình thiếu/sai fail startup. Không thêm library hoặc đổi cấu hình local.
- Normalization kiểm tra socket peer thuộc CIDR tin cậy, lấy IP literal cuối
  trong XFF do ALB append, hỗ trợ IPv4/IPv6 mà không DNS lookup. Bỏ raw
  Forwarded/X-Forwarded-*, đặt URI HTTPS/host/443 và remote address trước
  CORS/rate-limit/security. Missing/invalid XFF ->400 VALIDATION_ERROR;
  peer không tin cậy ->403 FORBIDDEN. Chỉ GET/HEAD /actuator/health từ ALB
  tin cậy, loopback hoặc self-connect có socket peer IP bằng socket local IP
  được thiếu XFF. Self-connect này hỗ trợ Compose bind/curl IP private A;
  không dựa vào Host/XFF, không tin cả subnet A, không áp dụng cho API.
  Request ID giữ nguyên trên lỗi; access log dùng IP đã chuẩn hóa khi hợp lệ,
  dùng socket peer khi từ chối, không log giá trị raw forwarding headers.
- infra/aws/compose.a.yaml bật GATEWAY_ALB_ENABLED=true, lấy
  GATEWAY_ALB_TRUSTED_CIDRS từ input ALB_TRUSTED_CIDRS và public-origin từ
  API_PUBLIC_ORIGIN; không mặc định domain/subnet. Kiểm tra config --quiet
  với fixture đạt; thiếu một trong hai input mới báo lỗi. Public listener
  vẫn phải maintenance cho đến khi ALB/SG/ACM thật được kiểm chứng.
- Đã chạy Maven/JDK21 trong Docker, goal package, với
  -Dtest=AlbProxyFilterTests,AlbProxyTests,HeadersTests,RateLimitTests,RoutingTests,EdgeTests,HygieneTests:
  151 tests đạt, không failures/errors/skips. Bao phủ CIDR/peer IPv4/IPv6,
  raw Host/Forwarded/XFF giả, nhiều header, malformed/missing XFF, các IP
  IPv6 viết khác nhau cùng quota, quota general/sensitive tách client thật,
  normalize trước auth/CORS, health không XFF, HTTPS/CORS credentials/
  cookie Secure/body/query và log/request ID. Direct/local regressions đạt.
  Checklist owner được cập nhật tại gateway-service/gateway-service-checklist.md.
- Đã smoke bằng base infra/aws/compose.a.yaml với project tạm riêng:
  giữ nguyên network_mode=host, SERVER_ADDRESS=IP interface private thật
  của máy chạy, port8081 và healthcheck curl IP đó. IP host nằm ngoài hai
  ALB_TRUSTED_CIDRS fixture. Docker healthcheck báo healthy/UP; GET/HEAD
  health ->200; API không XFF và có XFF giả ->403; POST health và GET
  /actuator/health/liveness ->403. Unit test cũng chặn peer IP sát bên
  cùng subnet, nên ngoại lệ không mở trust cho subnet host hoặc API.
  Smoke chỉ thay image bằng Maven/JDK21 + JAR vừa package, entrypoint
  trực tiếp Java (không qua runtime guard), tắt Eureka vì không chạy
  discovery trong fixture. Không phải proof release image/guard hoặc AWS.
  Project/container/config tạm đã được xóa sau smoke.
  Enforcement đã chạy ở local Maven/Compose; hooks, CI và branch protection
  chưa kiểm chứng trong bước này, không thay đổi các cơ chế đó.
- Đây là local Gateway + HTTP StubService proof, không phải live ALB/TLS proof.
  Chưa xác nhận DNS/ACM certificate, ALB append/client-port/Host attributes,
  SG chỉ ALB vào A8081, public path rules, client IP từ Internet hoặc cookie
  trên frontend thật. Không được bỏ maintenance chỉ từ kết quả unit/local test.
- Terraform bước4 đã có tại infra/bootstrap/ và
  infra/environments/cloud-course/: state S3 riêng, VPC/hai public subnet/
  hai DB subnet, SG theo ma trận, S3 gateway endpoint, bốn EC2/EIP,
  hai data EBS, RDS16 private/managed master secret, ECR immutable,
  S3 media/artifacts private/versioned/encrypted, instance role theo host,
  ALB/ACM/Route53 và CloudWatch/SNS/Budgets. Không tạo secret value,
  không có NAT, SSH, instance Internet ingress hoặc tự mở public.
- Terraform >=1.10,<2; init -backend=false đã chọn AWS provider6.74.0
  (signed), lưu .terraform.lock.hcl ở cả hai root. .gitignore loại state,
  tfvars/plan và provider cache khỏi Git; lockfile không bị ignore.
  Backend môi trường dùng S3 native lockfile; bootstrap độc lập không bị
  destroy cùng môi trường. Operator state policy được xuất riêng, runtime
  role explicit-deny state bucket. Không có password/signing key trong inputs.
- Người dùng đã xác nhận qua form: A/B được ListBucket toàn media bucket
  để giữ HeadBucket. Đây là quyền liệt kê tên object/metadata, không phải
  mở quyền đọc/ghi object: A chỉ avatars/*, B chỉ tmp/product_media/* và
  tmp/review_media/*; C/D không có media policy; không role nào CreateBucket.
- ALB luôn khởi tạo maintenance503 priority1 trên hai host; serving forward
  rule priority100/110/120 vẫn giữ để hai TG tiếp tục health-check.
  Cả ba serving rule explicit depends_on aws_lb_listener_rule.maintenance:
  Terraform phải tạo gate trước forward, không chỉ dựa vào priority sau khi
  rule đã tồn tại. Native Terraform graph được kiểm tra bằng fixture local
  giữ nguyên resource declarations, không khởi tạo backend S3/live AWS.
  Default80/443 là404; chỉ đúng hostname80 redirect443. HTTPS kết thúc ở
  ACM, hop vào target là HTTP private; pay dùng method + exact segment regex.
  Tắt access logs vì URI chứa token. Không tuyên bố backend HA hoặc audit log.
- User data cài công cụ/agents qua HTTPS, chờ EIP association có giới hạn;
  không kéo/chạy app, không nhúng credentials. Mount data xác minh volume ID,
  filesystem UUID và fstab; chỉ format volume trắng hoàn toàn ở lần đầu.
  Đĩa có filesystem được giữ nguyên; mount/device sai hoặc thiếu chặn Docker.
  C dùng UID/GID10001; Kafka image đã kiểm tra dùng1000. Systemd mount guard
  bảo vệ Docker restart; runtime /run/ecommerce volatile, không sinh config giả.
- Budget200USD là CUSTOM cho project_start_at..project_end_at, không reset
  mỗi tháng; actual50/75/90/100 và forecast100 qua SNS. Theo dõi chi phí AWS
  toàn account trước credit/refund; phí registrar ngoài AWS vẫn phải cộng
  vào forecast thủ công. Budget không hard cap; email cần xác nhận, forecast
  account mới có thể chưa có dữ liệu. forecast_total_usd bắt buộc <=150.
  Alarm vận hành mặc định: credits<24, DB connections>40, free memory<256MiB,
  free storage<4GiB, target latency>2s, 5xx>5/60s; không phải SLA sản phẩm.
  Agent chỉ thu metrics, không ship Docker/application log chưa redact token;
  log groups retention7 ngày đã khai báo nhưng chưa chứng minh log delivery.
- Kiểm chứng local bằng Terraform1.16.2: validate cả hai root đạt;
  terraform test: bootstrap2 + môi trường5 đều đạt, dùng mock provider,
  không gọi AWS. Có positive topology và negative input: sai account,
  forecast151, PostgreSQL17, frontend localhost HTTP, kỳ budget đảo ngược.
  Python unittest discover -s infra/environments/cloud-course/tests -p 'test_*.py'
  đạt20 tests:14 mount/data,3 network/syntax,2 native storage-protection
  và1 native dependency-graph kiểm tra thứ tự maintenance/ba serving rules.
  Hai test protection chạy terraform plan -destroy -refresh=false với state
  fixture/local backend, fake credentials, provider mirror đã cài và proxy
  chặn network; Terraform thật từ chối vì lifecycle.prevent_destroy cho
  state/media/artifacts/RDS và cả hai data volumes. Không chạy destroy/apply AWS.
- Các kiểm chứng trên không chứng minh AMI/cloud-init boot thật, SSM/SNS
  delivery, IAM/S3 instance role, RDS/network, ACM/ALB/DNS hay chi phí thực tế.
  Local đã chạy; không đổi hooks/CI/branch protection và chưa xác minh chúng.
- AWS CLI read-only sts get-caller-identity --profile ecommerce thất bại do
  SSO token hết hạn. Không refresh token/đăng nhập thay người dùng. AMI ID,
  PostgreSQL16 minor, account/quota và dự toán mới vì vậy chưa được xác minh;
  không đặt default AMI/minor/domain/frontend giả trong production.
- Handoff trước live plan: aws sso login --profile ecommerce; xác minh account/
  role/quota, resolve Canonical Ubuntu24 amd64 AMI từ public SSM parameter
  rồi pin ubuntu_ami_id; chọn PostgreSQL16 minor đang available rồi pin
  postgres_engine_version. Cung cấp project_start_at/project_end_at UTC,
  domain đã mua, frontend_origin HTTPS, contact_email, release SHA,
  final_snapshot_identifier duy nhất và all-in forecast đã duyệt.
  Backend file lấy từ bootstrap output backend_config, profile/backend auth
  đặt ở operator, không Git. Chưa apply bootstrap hoặc môi trường.
- Sau phê duyệt chi phí/apply riêng: tạo/import hosted zone được sở hữu,
  operator trỏ NS tại registrar trước apply phần ACM validation/listener;
  không mua domain hoặc tự chiếm zone đã tồn tại. Giữ maintenance trong mọi
  Terraform plan/apply và reconcile/import rule nếu lifecycle đã tái tạo.
  Bootstrap DB/secrets, renderer và release/lifecycle/watchdog thuộc bước5–7
  vẫn chưa triển khai; không tạo Lambda/Scheduler trỏ tới handler giả.
  Chưa được deploy app/mở public từ kết quả Terraform local này.


## Context
Bối cảnh khi lập kế hoạch: chưa sửa repository, chạy build/test, kết nối AWS hay tạo tài nguyên. Tiến độ implementation hiện tại được ghi ở đầu file. Mua domain, apply AWS, seed và mở public vẫn là các thao tác có cổng kiểm soát riêng.

Người dùng chốt Terraform, EC2, RDS PostgreSQL, Region ap-southeast-1 và 200 USD tổng cả đợt, không phải chạy đủ tháng. Có các buổi test vài giờ, sau đó mở liên tục vài ngày; không chuyển Supabase. Người dùng tự seed sau. Đầu vào đã xác nhận qua form: 2–3 nghìn tổng tài khoản, mục tiêu ban đầu 50 người hoạt động đồng thời; chưa có domain, cần bước mua domain. Người dùng chọn phạm vi hạ tầng/deploy/kiểm thử; email thật là tính năng riêng và là điều kiện chặn mở đại trà.

Quyết định cập nhật ngày 2026-12-01: dùng một internet-facing ALB IPv4 + ACM thay Caddy hoàn toàn. Giữ bốn EC2, RDS Single-AZ và không NAT Gateway. ALB dùng hai AZ nhưng Gateway/simulator vẫn mỗi loại một replica tại AZ đầu; không tuyên bố backend HA. Quyết định này thay các chỉ dẫn reverse proxy cũ; không cho phép tự apply hoặc vượt cổng chi phí.

Kết quả cần đạt: hạ tầng có thể dựng lại, backend phân tán trên nhiều EC2, dữ liệu tồn tại sau stop/start, có HTTPS, bảo mật mạng, giám sát chi phí, phát hành/rollback và bật/tắt có kiểm soát. Không diễn giải bốn máy này thành HA hoặc khả năng phục vụ 2–3 nghìn người đồng thời.

## Cấu hình chốt

| Tài nguyên | Cấu hình và trách nhiệm |
|---|---|
| A | t3.large, 2 vCPU/8 GiB: gateway-service:8081, discovery-service:8761, identity-service:8083 |
| B | t3.large, 2 vCPU/8 GiB: product-service:8087, cart-service:8080, order-service:8085 |
| C | t3.large, 2 vCPU/8 GiB: payment-service:8086, finance-service:8082, notification-service:8084, payment-simulator:8089 |
| D | t3.medium, 2 vCPU/4 GiB: một Kafka broker/controller KRaft, listener client 9092 |
| EC2 chung | Ubuntu Server 24.04 LTS x86_64, On-Demand, IMDSv2 required, CPU credit mode standard; không Spot/Reserved/ASG |
| Đĩa | A/B/C root gp3 20 GiB/máy, D root 12 GiB; D data gp3 30 GiB; C simulator data gp3 5 GiB; mã hóa tất cả |
| DB | RDS PostgreSQL 16, db.t4g.small, Single-AZ, gp3 20 GiB, encrypted, private, backup 7 ngày; không autoscale storage trong đợt đầu |
| Media | S3 private, SSE-S3, Block Public Access; versioning; chỉ CORS đúng frontend origin |
| Edge | Một internet-facing ALB IPv4 trên hai public subnet khác AZ; ACM public certificate cho api.<domain> và pay.<domain>; Route 53 Alias A tới ALB |
| Khác | ECR, SSM SecureString runtime config, RDS-managed master secret, CloudWatch Logs/alarms, SNS email, AWS Budgets; Terraform remote state S3 |

Ba large và một medium có 8 vCPU burst/28 GiB RAM; CPU baseline gộp khoảng 2,2 vCPU-equivalent (không chia sẻ giữa máy). Standard credit mode tránh phí surplus nhưng có throttling khi hết credit; kiểm thử ngắn không chứng minh sức tải duy trì. Không NAT Gateway, MSK, Redis, Kubernetes hay Multi-AZ DB trong đợt này. Eureka cùng A với Gateway để B/C/D tắt không chặn discovery khi A cold-start; A vẫn là điểm lỗi chung. ALB nhận HTTPS nhưng không thêm replica ứng dụng hoặc database.

## Approach

### 1. Thiết lập cổng chi phí và đầu vào trước hạ tầng
- Khi bắt đầu implementation, dùng một docs/plans/active/aws-ec2-terraform.md để lưu cấu hình, tiến độ, proof và recovery theo docs/WORKFLOW.md. Bản kế hoạch local này là đặc tả đầu vào, không tạo task database khác.
- Khảo sát read-only tài khoản AWS đích qua AWS CLI identity, quyền, quota và dịch vụ được phép; gồm EC2 đủ 8 vCPU On-Demand Standard còn trống, EIP, RDS, ALB/target group/listener, ACM, Route 53, SSM và ECR. Tài khoản cá nhân dùng profile SSO không phải root đã cấu hình; không ghi credential vào repo. Nếu dùng tài khoản AWS Academy/Learner Lab, xác minh instance profile được phép; nếu role bị khóa, tái sử dụng role được cấp qua biến Terraform, không cố tạo/đổi IAM trái quyền. Nếu không có quyền tương đương, dừng trước apply và báo đúng quyền thiếu.
- Input bắt buộc lúc triển khai: aws_account_id, operator AWS profile/role, project_end_at UTC, contact_email, domain_name đã mua, frontend_origin HTTPS, image_release. Đây là dữ liệu cấp phát, không phải lựa chọn kiến trúc. Không đoán domain hoặc dùng URL localhost làm production fallback. Repo chưa có SPA: không thêm frontend giả; browser E2E chỉ chạy khi người dùng cung cấp frontend thật. Thiếu frontend thì chỉ chứng minh API và simulator, không tuyên bố trải nghiệm người dùng hoàn tất.
- Cho operator mua một domain giá đăng ký năm đầu tối đa 15 USD, không tự mua, không tính ưu đãi gia hạn là giá năm đầu. Dùng Route 53 public hosted zone; operator trỏ NS tại registrar. api.<domain> và pay.<domain> dùng Alias A tới DNS/zone ID của ALB, không trỏ EIP A hoặc IP node ALB. ACM public certificate cùng region ap-southeast-1 chứa cả hai hostname, DNS validation qua Route 53; giữ CNAME xác thực và certificate gắn listener để đủ điều kiện managed renewal. Không triển khai frontend trong kế hoạch này.
- Dự toán AWS Pricing Calculator cho Singapore, 168 giờ bật toàn cụm trong đợt đầu, cộng storage suốt thời gian giữ tài nguyên, bốn EIP kể cả lúc stop, RDS, domain, Route 53, ECR, S3/egress, secret/log, snapshot, thuế. Thêm ALB-hour theo toàn thời gian tồn tại đến teardown, LCU và public IPv4 do ALB sử dụng ở ít nhất hai AZ, kể cả khi EC2/RDS stopped hoặc listener maintenance; tính khả năng scale số IP và mọi phí ACM theo loại certificate thực tế. Tạm tính riêng EC2 theo đơn giá tham khảo 0,1056 USD/h large và 0,0528 USD/h medium: 0,3696 USD/h, 62,09 USD/168h; xác minh lại trước apply. Không coi con số này là tổng hóa đơn; dự toán sau đổi ALB hiện chưa được xác minh.
- Chỉ apply nếu tổng dự báo đã gồm mọi khoản <=150 USD, giữ 50 USD dự phòng. Nếu vượt, rút ngắn tổng giờ chạy và/hoặc thời gian giữ ALB/tài nguyên trong lịch đã chốt rồi tính lại; chỉ giảm giờ EC2 không loại được phí ALB trong khoảng nghỉ. Không âm thầm giảm RAM, thay Spot, tắt backup hoặc bỏ cổng kiểm chứng. Nếu vẫn vượt thì không apply, xuất dự toán để người dùng điều chỉnh thời lượng/ngân sách.
- Tạo budget 200 USD với actual thresholds 50/75/90/100% và forecast 100%; SNS contact_email phải được xác nhận. Budgets không phải hard cap. Ghi hạn cuối project_end_at để kiểm tra cuối đợt và teardown có backup.

### 2. Đóng gói image production, giữ development nguyên trạng
- Repository hiện có compose.yaml/up.sh cho dev; không dùng chúng nguyên trạng trên AWS. Chuyển Dockerfile của cart/discovery/finance/gateway/identity/notification/order/payment/product và payment-simulator sang multi-stage: Maven 3.9 + Temurin 21 build executable JAR, Temurin 21 JRE runtime, chạy non-root. Không Maven/source bind mount lúc runtime; cài curl cho local health check. Build bằng Docker từ từng module; simulator là plain Java executable jar, dùng đúng manifest từ POM sau khi đọc.
- Preserve dev source-reload bằng tạo Dockerfile.dev cho chín *-service với nội dung Dockerfile dev hiện có và đổi build.dockerfile trong compose.yaml tương ứng; simulator dev dùng image executable mới. up.sh phải gọi đúng Dockerfile.dev khi build dev *-service để không lệch image với Compose. Không đổi token/seed/database mặc định của local development.
- Tạo infra/aws/compose.a.yaml, compose.b.yaml, compose.c.yaml và compose.d.yaml; không tạo container reverse proxy hoặc Caddyfile. ALB/listener/certificate/DNS do Terraform quản lý, không nằm trong Compose. Mỗi compose là manifest độc lập, network_mode: host, không ports:, không depends_on xuyên máy. Dùng cùng port service như bảng cấu hình; không thể chạy replica trùng port trên cùng máy trong bản này.
- Runtime config render extra_hosts cho tên service hiện có tới private IP A/B/C; kafka tới D. Dùng tên và env caller hiện có trong compose.yaml, không để localhost/SeaweedFS/Supabase lọt vào datasource hoặc URL liên máy. Set Eureka serviceUrl bằng SPRING_APPLICATION_JSON giữ đúng camelCase defaultZone; instance.preferIpAddress=true, instance.ip-address=<host private IP>, instance-id=<service>:<private-ip>:<port>, nonSecurePort đúng port container. Registration chỉ dùng private IP, không dùng hostname/container IP không routable.
- Memory limits: A Identity 2 GiB, Gateway 1 GiB, Eureka 512 MiB; B Product 2 GiB, Order 2 GiB, Cart 1 GiB; C Payment 1536 MiB, Finance 1536 MiB, Notification 1 GiB, simulator 512 MiB; D Kafka 2 GiB (heap 1 GiB). Java service JAVA_TOOL_OPTIONS=-XX:MaxRAMPercentage=60.0 -XX:+ExitOnOutOfMemoryError, trừ Kafka dùng KAFKA_HEAP_OPTS=-Xms1g -Xmx1g. Chừa RAM cho OS/Docker/native buffers; không dùng swap để che thiếu RAM. Restart unless-stopped, stop_grace_period 60s, log retention đã giới hạn. Startup probe dùng actuator nếu module có; module chưa có actuator dùng TCP probe bằng bash /dev/tcp, không tự thêm dependency chỉ để có probe. Gateway probe gọi private IP A đã bind, không mặc định loopback.
- Release là commit SHA + ECR immutable image digest, không dùng latest. ECR lifecycle chỉ xóa untagged image sau7 ngày; script release giữ tagged mười release gần nhất và luôn loại manifest current/previous khỏi danh sách xóa, dù chúng cũ hơn mười release.

### 3. Làm S3 dùng IAM role, không nhúng access key
- Trước thay đổi, MediaConfig/MediaProperties/MediaStorage của Identity và MediaS3Config/MediaProperties/S3MediaStorage của Product ép static provider, endpoint override và path-style. Code awsMode và IAM Terraform policy đã được triển khai/kiểm chứng local theo tiến độ ở đầu file; live instance-role proof vẫn chưa hoàn tất.
- Thêm component cuối boolean awsMode vào cả hai MediaProperties, bind identity.media.aws-mode / product.media.aws-mode (default false). Trước thay record, dùng lsp references và cập nhật toàn bộ constructor callsites/test cùng edit. Không tạo alias/constructor cũ.
- awsMode=false giữ SeaweedFS/local behavior hiện tại. awsMode=true: cả S3Client và S3Presigner dùng DefaultCredentialsProvider, region/bucket config; không endpointOverride, không path-style, không dùng static key dù local defaults còn tồn tại. AWS env: IDENTITY_MEDIA_AWS_MODE=true / PRODUCT_MEDIA_AWS_MODE=true, *_MEDIA_REGION=ap-southeast-1, *_MEDIA_BUCKET=<Terraform output>. Không inject AWS_ACCESS_KEY_ID/AWS_SECRET_ACCESS_KEY.
- Trong ensureBucket của hai storage: AWS mode chỉ HeadBucket; 403/404 hoặc SDK failure trả lỗi storage unavailable hiện có, không CreateBucket; local vẫn auto-create. Chỉ đánh dấu bucketReady sau HEAD thành công. Terraform là owner bucket AWS.
- IAM A chỉ ListBucket/GetObject/PutObject cần cho avatars/*; B chỉ tmp/product_media/* và tmp/review_media/* (MediaPurpose hiện chỉ PRODUCT_MEDIA/REVIEW_MEDIA). Không xóa tmp/* bằng lifecycle vì attached media hiện tham chiếu trực tiếp key. C/D không có quyền S3 media. Không cấp CreateBucket cho app.
- Khi viết IAM, tách bucket-level permission khỏi object-prefix permission: [HeadBucket cần s3:ListBucket](https://docs.aws.amazon.com/AmazonS3/latest/API/API_HeadBucket.html) trên bucket và request HEAD không có s3:prefix. Xác minh policy prefix không vô tình từ chối HEAD; không tự nới object GetObject/PutObject ra ngoài prefix đã chốt hoặc thêm CreateBucket để chữa403. Nếu yêu cầu giới hạn cả listing theo prefix không tương thích HEAD, cần chốt policy trước apply, không âm thầm nới quyền.
- Quyết định người dùng khi triển khai Terraform: cho A/B ListBucket toàn bucket media để phục vụ HeadBucket; chấp nhận khả năng liệt kê tên object toàn bucket. Giới hạn object GetObject/PutObject ở các prefix đã chốt vẫn giữ nguyên, C/D không có quyền media và không app nào CreateBucket.
- Thêm test consumer-visible: ký URL AWS có session credential token, hostname S3 Singapore và upload/read thực tế bằng instance role; SeaweedFS tests tiếp tục chạy được. Bucket thiếu/denied không được tự tạo và phải trả SERVICE_UNAVAILABLE. Không fake AWS bằng chỉnh state trình duyệt.

### 4. Tạo Terraform và bảo vệ dữ liệu
- Tạo infra/bootstrap và infra/environments/cloud-course. Terraform >=1.10,<2; AWS provider ~>6.0; commit lockfile sau init. Bootstrap S3 state riêng, mã hóa/versioning/block-public, S3 lockfile use_lockfile=true, quyền state tách operator/runtime. Tên gồm account_id và region tránh global bucket collision. Không lưu secret hoặc tfplan trong Git. Không để destroy môi trường xóa state backend.
- Một VPC 10.42.0.0/16; hai public subnet 10.42.1.0/24 và 10.42.2.0/24 ở hai AZ đầu tiên được phép của ap-southeast-1, mỗi subnet giữ ít nhất tám IP trống cho ALB. Private DB subnets 10.42.11.0/24 và 10.42.12.0/24 ở cùng hai AZ đó. A/B/C/D vẫn đặt public subnet đầu, cùng AZ active RDS khi cấp phát cho phép; DB subnet group hai AZ không có nghĩa Multi-AZ. IGW/default Internet route cho cả hai public subnet; DB subnet không default Internet route. S3 gateway endpoint miễn phí hourly; không thêm interface endpoints trả phí.
- Gán private IP A .10, B .20, C .30, D .40 trong 10.42.1.0/24, mỗi EC2 một EIP để stop/start giữ địa chỉ và outbound không cần NAT. Chỉ ALB nhận Internet TCP80/443; không EC2 nào mở inbound Internet, không SSH. Gateway bind SERVER_ADDRESS=10.42.1.10, port8081 để ALB truy cập được; service nội bộ bind private/host interface, simulator phải nhận được kết nối ALB qua private C8089 và Payment qua loopback.
- SG ALB inbound TCP80/443 từ 0.0.0.0/0, outbound chỉ TCP8081 tới SG A và TCP8089 tới SG C cho request/health check. SG EC2 inbound: A TCP8081 chỉ từ SG ALB, TCP8761 từ B/C, TCP8083 từ B/C; B TCP8080/8085/8087 từ A/C và self; C TCP8082/8084/8086 từ A/B và self, TCP8089 chỉ từ SG ALB; D TCP9092 từ A/B/C, controller9093 chỉ loopback; RDS TCP5432 chỉ A/B/C. Payment gọi simulator cùng C qua loopback, không cần mở8089 cho A nữa. Không mở Kafka, Eureka, actuator, simulator control hay DB public. Egress EC2 HTTPS cho AWS/updates và traffic nội bộ cần thiết; không tuyên bố network SG thay thế service credential.
- Terraform tạo một ALB internet-facing ip_address_type=ipv4 trên hai public subnet, hai target group target_type=instance, protocol HTTP: Gateway đăng ký instance A:8081, simulator đăng ký C:8089. Giữ cross-zone enabled cho cả hai target group vì target chỉ nằm ở AZ đầu. HTTPS443 dùng ACM certificate đã ISSUED và TLS policy tối thiểu TLS1.2; HTTP80 chỉ redirect hai hostname hợp lệ sang HTTPS443, hostname khác trả404. Default HTTPS action fixed-response404. Ba serving rule theo bước6 luôn giữ action forward để target group được listener tham chiếu. Một maintenance rule ưu tiên cao hơn cả ba rule, host=api.<domain> hoặc pay.<domain>, mọi path/method, action fixed-response503, được tạo ngay khi dựng hạ tầng để chặn public trước deployment.
- Health check HTTP traffic-port: Gateway /actuator/health, simulator /__sim/health, matcher200. Các URL này chỉ ALB/host/operator private truy cập, không thêm listener rule public cho health. Giữ các serving rule forward bên dưới maintenance để ALB vẫn health-check target group; không thay hết action forward bằng503 làm TG không còn liên kết listener. Target unhealthy không thay cho maintenance gate vì ALB có thể fail-open khi toàn bộ target unhealthy. Lifecycle chỉ gỡ maintenance rule sau khi prerequisites và cả hai target group healthy; không apply Terraform vào phiên đang phục vụ mà chưa vào maintenance.
- Tạo root/data EBS encrypted, data volumes C/D prevent_destroy; mount theo filesystem UUID vào /srv/ecommerce/simulator và /srv/ecommerce/kafka, không format đè nếu đã có filesystem. Thiếu volume/mount thì không khởi động writer, tránh ghi nhầm vào root disk.
- EC2 user data chỉ cài Docker Engine + Compose plugin, SSM/CloudWatch agent, mount và systemd unit; không nhúng secret và không chạy Maven. Ubuntu AMI từ Canonical AWS public parameter, resolve AMI ID và ghi release record trước apply; không tự upgrade AMI giữa đợt.
- RDS PostgreSQL major16, chọn minor đang available khi implementation bằng AWS API và pin giá trị trong config; không tự đổi engine major. DB ecommerce, managed master password Secrets Manager, deletion_protection=true, final snapshot bắt buộc, prevent_destroy. S3 media/state và volumes dữ liệu cũng prevent_destroy, force_destroy=false; teardown cần bước tháo bảo vệ riêng đã được operator duyệt và snapshot trước.
- Log group /ecommerce/cloud-course/<service>, retention7 ngày. Thu RAM/disk bằng agent; alarm EC2 status, memory>85%, disk>80%, credit balance thấp; RDS connections/free memory/storage; thêm ALB HealthyHostCount, UnHealthyHostCount, TargetResponseTime, HTTPCode_ELB_5XX_Count và HTTPCode_Target_5XX_Count. Kafka consumer lag/outbox backlog bằng đầu mối có sẵn, nếu chưa có exporter dùng kiểm tra operator chứ không dựng thêm monitoring stack. Không ghi request body/token/presigned URL hoặc URI /pay/<token> vào application/access logs. Đặt ALB access_logs.s3.enabled=false vì access logs chứa URL và không redact token theo path; đây là đánh đổi giảm điều tra từng request, không tuyên bố có access-log audit. Không bật logging khác chứa URI khi chưa có biện pháp loại secret.

### 5. Cấp credential và chuẩn bị database mới
- Không tạo SSM secret value bằng Terraform. Tạo script scripts/aws/bootstrap-secrets.py chạy operator, nhập secret ẩn hoặc sinh bằng secrets/openssl, ghi SecureString /ecommerce/cloud-course/<host>/<service> và configtree files lúc runtime; không log value, không shell set -x, không output secret qua SSM command result. JWT PKCS#8 RSA private key cố định, không thay mỗi deploy. Instance role đọc đúng path host mình; application cùng host chia sẻ trust boundary của instance role.
- RDS master credential chỉ dùng bootstrap qua SSM trên A, không cấp cho container thường xuyên. Script scripts/aws/bootstrap-db.py kết nối sslmode=verify-full với RDS CA bundle, tạo login role identity_app/product_app/cart_app/order_app/payment_app/finance_app/notification_app và owner schema tương ứng idempotently. Product giữ public schema để không tùy tiện thay migration đang có; revoke CREATE public từ PUBLIC, product_app sở hữu public, các role khác không được tạo/ghi table Product. Preinstall pgcrypto/unaccent bằng master nếu migration cần; không gán rds_superuser cho app. Chỉ cấp USAGE/function cần thiết trên public cho role dùng extension.
- Mỗi service SPRING_DATASOURCE_USERNAME/PASSWORD riêng; schema/Flyway/Hikari theo module hiện có. Pool initial maximum=5, minimumIdle=1 mỗi service (tổng tối đa35); không giữ Product default20. Notification dùng cả NOTIFICATION_DATABASE_* phù hợp. Không dùng Supabase URL/pooler.
- Fresh RDS hiện chưa thể boot Product chỉ bằng Flyway: DEVELOPMENT.md yêu cầu base catalog có sẵn; V1–V5 không tạo products/categories/reviews, V4/V5 có thể skip yên lặng. Tạo infra/aws/sql/product-base.sql và chạy bằng product_app trước khi Product boot lần đầu, chỉ trên DB mới của kế hoạch này. SQL thuần schema, không dữ liệu demo, không Hibernate update: categories(category_id uuid PK, category_name varchar(150) NOT NULL, status varchar(255) NOT NULL, created_at/updated_at timestamptz NOT NULL); products(product_id uuid PK, seller_id/category_id uuid NOT NULL, FK category_id -> categories.category_id, product_name varchar(255) NOT NULL, description text, price_vnd bigint NOT NULL, status varchar(255) NOT NULL, media jsonb NOT NULL, removal_reason varchar(1000), removed_at timestamptz, created_at/updated_at timestamptz NOT NULL); reviews(review_id uuid PK, product_id/customer_id/order_item_id uuid NOT NULL, rating integer NOT NULL, content varchar(1000), media_metadata jsonb, created_at/updated_at timestamptz NOT NULL), unique uq_reviews_order_item(order_item_id), uq_reviews_customer_product(customer_id,product_id), indexes idx_reviews_product_id/idx_reviews_customer_id. Không thêm FK sang Identity/Order, không tự phát minh enum/check nghiệp vụ. normalized_name/index do V4 tạo. Có đủ ba bảng thì verify metadata, không ghi đè; có một phần hoặc shape khác thì abort với tên bảng/cột, không IF NOT EXISTS che thiếu schema. Nguồn là ba entity Category/Product/Review đã đọc; không có script base tương đương trong migration hiện tại.
- Bootstrap phải kết thúc transaction tạo base tables trước Flyway; bật baseline-on-migrate hiện có của Product ở version0 chỉ cho catalog base chưa có history, để V1–V5 vẫn chạy. Không tắt Flyway hoặc set ddl-auto=update. Product JDBC currentSchema=public + sslmode=verify-full; Hikari schema public, Flyway schemas/default-schema public, JPA default_schema public, table product_schema_history; giữ SET TIME ZONE UTC hiện có. Các schema khác đúng DEVELOPMENT.md: identity/cart/orders/payment_service/finance/notification.
- Cho Flyway chạy trên từng service tuần tự trong lần deploy đầu, dùng owner role của service; không baseline hoặc sửa migration đã có để che lỗi. Nếu migration không chạy được dưới quyền này thì dừng deploy module và sửa grant tối thiểu dựa trên statement lỗi, không tăng thành superuser. Chưa có dữ liệu production nên không migrate Supabase.
- Không tạo user/schema theo tên module một cách máy móc: mapping cố định identity_app->identity, product_app->public, cart_app->cart, order_app->orders, payment_app->payment_service, finance_app->finance, notification_app->notification. Metadata validation bootstrap Product phải chấp nhận normalized_name/index đã được V4 thêm ở lần chạy sau, nhưng từ chối thiếu required base column/constraint hoặc sai type; không so equality toàn bộ table schema để cản migration additive.
- Giữ PRODUCT_SEED_ENABLED=false. RBAC/địa giới/categories do migration là reference data, không xóa. Bootstrap Admin bằng IDENTITY_BOOTSTRAP_ADMIN_EMAIL/PASSWORD/FULL_NAME hiện có; xác minh tài khoản ADMIN rồi xóa cả email/password bootstrap khỏi runtime. Người dùng seed nghiệp vụ sau; không tự thêm dataset demo hoặc UUID giả.

### 6. Wire runtime, HTTPS và bảo vệ simulator
- scripts/aws/render-config.py lấy Terraform JSON outputs, digest release và SSM config, tạo file configtree owner-root trên /run/ecommerce/<service>, service đọc qua mount read-only + SPRING_CONFIG_IMPORT=configtree:/run/secrets/; simulator dùng env file root-only vì không Spring. RSA PEM giữ newline thật, không serialize PEM nhiều dòng qua Compose env_file. File secret không nằm EBS/image/user-data/repo, stop xóa runtime files; start phải fetch lại.
- Runtime Java UID/GID=10001:10001 trong các image. Với configtree, host directory root:10001 mode0750, file root:10001 mode0440 (chỉ runtime service tương ứng được mount); không dùng root-only0400 rồi để non-root không đọc được. Simulator env file vẫn root0600 do Docker daemon đọc. Tên file configtree là dotted Spring property name, không uppercase env name; render từ mapping property/service explicit và kiểm tra các key bắt buộc trước khi start.
- Compose host networking cho tất cả process giúp Eureka advertised private IP đúng và instance credential IMDSv2 truy cập được; không dùng network_mode service:payment-service trong bản AWS. Payment và simulator cùng C nên PAYMENT_PROVIDER_BASE_URL=http://127.0.0.1:8089, SIMULATOR_WEBHOOK_URL=http://127.0.0.1:8086/api/v1/payments/webhooks/demo-provider. Cùng provider key/webhook HMAC secret từ config.
- SIMULATOR_PUBLIC_ORIGIN=https://pay.<domain>, SIMULATOR_FRONTEND_RETURN_URL=<frontend_origin>/checkout, SIMULATOR_STATE_FILE=/var/lib/payment-simulator/state.json bind persistent C volume. State JSON có token nhạy cảm: quyền file tối thiểu, backup private. Không tuyên bố webhook retry đã durable: dispatcher hiện retry in-memory.
- Listener HTTPS chỉ forward api.<domain> + path /api/v1/* vào target group Gateway. Gateway JWKS gọi trực tiếp Identity private8083. Với pay.<domain>, tạo hai rule riêng: GET chỉ regex ^/pay/[^/]+$ và POST chỉ regex ^/pay/[^/]+/confirm$ vào target group simulator; không dùng wildcard /pay/* để thay kiểm tra số segment. Không rewrite prefix vì form action simulator là absolute path. Host sai, method/path thanh toán khác, /internal/*, /.well-known/*, actuator, Swagger, /__sim/* và /v1/* không được mở bởi listener; default404. Không tự chuyển API trực tiếp sang từng service để bỏ Gateway.
- ACM kết thúc TLS tại ALB; ALB -> Gateway/simulator là HTTP trên private IP có SG giới hạn, không tuyên bố TLS end-to-end. Không cài ACME hoặc giữ certificate/private key trên EC2. Giữ certificate DNS validation và gắn listener cho managed renewal; kiểm chứng HTTPS thực tế trước mở public.
- Trust proxy AWS: đặt SERVER_FORWARD_HEADERS_STRATEGY=none để không tự tin toàn bộ forwarded headers. Thêm bước normalize chỉ ở chế độ AWS ALB, chạy trước rate limit/security/routing: immediate peer phải thuộc ALB subnet tin cậy và cổng Gateway chỉ nhận SG ALB; ALB routing.http.xff_header_processing.mode=append, routing.http.xff_client_port.enabled=false, preserve_host_header=true. Lấy địa chỉ IP literal cuối cùng do ALB append trong X-Forwarded-For, gồm IPv4/IPv6, bỏ mọi phần client chèn trước đó; không DNS-resolve input. Không tin Forwarded, X-Forwarded-Host/-Port client gửi; normalize scheme=https, host=api.<domain>, port443 từ listener HTTPS443/hostname allowlist đã kiểm soát. Không cho raw header thay ngữ cảnh request trước normalize. Thiếu/sai XFF hoặc peer không hợp lệ trên request API AWS phải fail closed, không dùng IP giả hoặc IP ALB làm fallback rate-limit. Health probe private không có XFF chỉ được phục vụ health, không đi API hoặc bypass auth.
- Sau normalize, rate limiter và ProxiedRequestHeaders phải dùng cùng client IP/URI đã chuẩn hóa; Identity Tomcat chỉ trust Gateway nội bộ. Local config/test trực tiếp không thay. Kiểm thử IP thật, nhiều XFF giả, header Forwarded giả, HTTPS/cookie và health không-XFF bắt buộc trước public. Không copy cấu hình trust proxy của reverse proxy cũ hoặc chỉ bật framework trust mà không sanitize.
- GATEWAY_CORS_ALLOWED_ORIGINS và IDENTITY_ALLOWED_ORIGINS đúng frontend_origin, cookie Secure=true; reset/reapplication link trỏ domain frontend thật nhưng email vẫn gate riêng. Không wildcard CORS.
- Kafka dùng image/version hiện tại trong compose.yaml sau xác nhận pull được, một KRaft node với cluster ID bền vững, data trên D volume; INTERNAL://0.0.0.0:9092 advertised INTERNAL://10.42.1.40:9092; controller chỉ local9093; bỏ EXTERNAL localhost listener. Broker private PLAINTEXT chỉ SG A/B/C trong đợt này, không coi đây là TLS/ACL isolation. Tạo topic theo producer/consumer đã đọc, partitions3, replication1/minISR1, retention7days và giới hạn tổng dung lượng topic phù hợp30GiB; alert trước đầy đĩa. Không tạo topic public/reset email để chuyển secret ra in-app.
- Set IDENTITY_KAFKA_ENABLED/CART_KAFKA_ENABLED/NOTIFICATION_KAFKA_ENABLED=true và bootstrap D cho từng prefix thực tế. ORDER_CHECKOUT_DELIVERY_ENABLED=false; không dựng ElasticMQ/SQS khi chức năng chưa bật. Không thay hợp đồng API/topic để giả vờ integration đã chạy.
- Config liên máy còn thiếu trong compose dev phải được đặt tường minh: NOTIFICATION_IDENTITY_URL=http://identity-service:8083, PRODUCT_NOTIFICATION_SERVICE_TOKEN khớp NOTIFICATION_INTERNAL_TOKEN_PRODUCT, các NOTIFICATION_INTERNAL_TOKEN_<CALLER> khớp credential producer tương ứng. IDENTITY_KAFKA_TOPIC=ecommerce.identity.events.v1, ORDER_KAFKA_CHECKOUT_TOPIC=ecommerce.order.events.v1, PAYMENT_KAFKA_RESULT_TOPIC=ecommerce.payment.events.v1, FINANCE_KAFKA_RESULT_TOPIC=ecommerce.finance.events.v1; giữ consumer Cart checkout-paid cùng Order aggregate topic. Bootstrap servers D:9092 đặt theo đúng prefix service trong application.properties, không suy property topic không tồn tại.
- Kafka topic inventory gồm aggregate topics của các publisher và event-name topics hardcoded của Notification; tạo chúng không đồng nghĩa thông báo sẽ đến. Đặt retention.bytes=134217728 mỗi partition, segment.bytes=67108864, retention.ms=604800000, partitions3, RF1 để tập topic không chiếm hết30GiB; cảnh báo và không xem retention như backup. Không dùng relay chuyển topic để bỏ qua contract repair.

### 7. Phát hành, start/stop và bảo vệ ngân sách
- Tạo scripts/aws/release.sh (build/push), deploy.sh (SSM pull/recreate), lifecycle.py (start/stop/status), smoke.sh và load-smoke.js. Không có bộ tương đương trong up.sh: script hiện tại chỉ build/dev compose local. Dùng CLI hiện có, Bash/Python stdlib + AWS CLI; không thêm orchestration framework. Repo chưa có .github/workflows: thêm .github/workflows/aws-release.yml chỉ workflow_dispatch, OIDC GitHub role ràng buộc repo/environment thực tế và manual protected environment; không thêm auto-apply Terraform/auto-publish trên push. Không đổi branch protection.
- Chốt prerequisites công cụ: user-data cài bash/curl/jq/python3/postgresql-client và AWS CLI v2 từ nguồn chính thức cùng Docker; DB bootstrap Python dùng subprocess gọi psql, không phụ thuộc psycopg chưa khai báo. Lambda dùng boto3 có sẵn trong runtime AWS, timeout900s, bộ lọc tag+ID cố định; SSM gửi stop từng host, kiểm tra từng result trước StopInstances/StopDBInstance. Lambda không đợi RDS stop hoàn tất trong một invocation, kỳ sau kiểm tra trạng thái để idempotent. Lease thiếu/không parse được -> không start và gửi cảnh báo, watchdog không được suy ra người dùng muốn bật.
- Release script build trên CI, push SHA tag/digest ECR, lưu manifest hiện tại + trước đó không chứa secret vào S3 artifacts private. deploy.sh dùng SSM, trước deploy gate budget, target account/region, secret completeness, DB/broker readiness, data mounts và image digest. Không có secret/signing key -> fail trước start, không cho app sinh dev key. Code rollback chỉ quay digest; không tự undo migration.
- Start: xác nhận maintenance rule ưu tiên cao đang fixed-response503 -> RDS available -> D broker healthy -> A Eureka+Identity -> B/C service dependencies -> Gateway -> hai target group healthy -> gỡ riêng maintenance rule và smoke public. Retry bounded; thiếu prerequisite thì trả lỗi service cụ thể, giữ maintenance và không báo success. Host auto reboot không tự gỡ gate; không dùng target health làm công tắc duy nhất. Start đăng ký lại target theo ID/port cố định nếu đã deregister.
- Stop: tạo hoặc xác nhận maintenance rule503 trên listener HTTPS443, host=api.<domain>/pay.<domain>, ưu tiên cao hơn cả ba serving rule -> đọc lại xác nhận đúng condition/action/priority -> drain request đang xử lý/deregister targets và chờ deregistration hoàn tất -> Gateway -> B/C business service/outbox workers -> Identity/Eureka -> simulator/Kafka graceful -> stop EC2 -> stop RDS. Chờ container exit/flush dữ liệu, không terminate máy. Nếu tạo gate/drain/SSM thất bại thì báo SNS và không cưỡng bức dừng writer, giữ gate đã đóng rồi retry. RDS stopping/stopped xử lý idempotent; quá hạn command báo lỗi không xóa dữ liệu.
- Thêm EventBridge Scheduler + Lambda nhỏ scripts/aws/idle-stop.py do Terraform đóng gói: kiểm tra lease expires_at trong SSM mỗi15 phút, chỉ stop EC2/RDS có tag Project=ecommerce, Environment=cloud-course và ID từ Terraform. Start yêu cầu --hours 1..168; ghi lease, không bật máy vô hạn. Watchdog được CreateRule chỉ trên listener ARN cố định để đóng maintenance tại priority đã dành riêng; khi rule tồn tại, xác nhận đúng host/action/priority rồi reuse, không ghi đè rule lạ. Quyền ELB giới hạn listener/TG được phép; payload fixed-response503 do code kiểm tra, không tuyên bố IAM giới hạn được payload của CreateRule. Watchdog không có DeleteRule, không sửa serving rule hoặc mở forward; chỉ deregister đúng TG/instance ID, đọc trạng thái ALB, rồi SSM graceful stop trước StopInstances/StopDBInstance. Lỗi gate/drain/SSM -> SNS, không cưỡng bức kill writer, retry kỳ sau; drain resume qua nhiều invocation nếu cần. Lease active không bị auto-stop hoặc đóng maintenance.
- RDS tự bật sau tối đa7 ngày stop: handler phải kiểm tra cả DB khi EC2 đã stopped và lease hết hạn để stop lại; không start EC2 vì DB tự bật. Ngoài tạo maintenance rule có giới hạn ở trên, Lambda không được create/terminate/delete tài nguyên hoặc sửa forward. Hết project_end_at phát SNS yêu cầu teardown. ALB không có thao tác Stop: giữ ALB ở maintenance trong khoảng nghỉ vẫn tính phí ALB-hour/IPv4 và LCU phát sinh; không để watchdog tự xóa/recreate ALB. Storage/EIP vẫn tính tiền; teardown ALB do operator phê duyệt riêng qua Terraform, không chung đường dừng dữ liệu.
- Đồng bộ lifecycle: start, stop, deploy và watchdog phải giữ cùng một khóa môi trường trước khi đọc/quyết định theo lease hoặc thay đổi gate/target/EC2/RDS. Dùng object khóa riêng trong S3 artifacts private hiện có, acquire bằng conditional PutObject If-None-Match:*, nội dung chứa owner UUID duy nhất; release bằng conditional DeleteObject If-Match theo ETag của chính lần acquire. Không dùng GET rồi PUT làm khóa, không tự xóa khóa chỉ vì timestamp hết hạn. Bên không lấy được khóa không được mutate tài nguyên; watchdog bỏ kỳ đó. Sau acquire phải đọc lại lease, không dùng snapshot trước khóa. Giữ khóa đến khi mọi mutation/SSM command đang chạy đã kết thúc hoặc tiến trình điều phối đã bàn giao quyền sở hữu có kiểm chứng; không release khi lệnh stop còn chạy ngầm. Khóa qua nhiều invocation phải gắn operation ID riêng và bảo đảm không có hai invocation cùng thực hiện một operation; chưa có cơ chế bàn giao an toàn thì giữ khóa và yêu cầu recovery operator, không tự retry side effect song song. Khóa mồ côi chỉ operator được giải phóng sau khi xác nhận owner và mọi command liên quan không còn chạy; không force-unlock để vượt lỗi timeout. Terraform state lock không thay khóa lifecycle; reconcile/apply và lifecycle không được chạy đồng thời. Xác minh AWS CLI/SDK hỗ trợ điều kiện S3 cần thiết trước implementation; không fallback sang khóa best-effort.
- Terraform là owner cấu trúc listener/rule và khởi tạo maintenance; lifecycle chỉ tạo/gỡ maintenance rule trên listener/priority dành riêng, serving rules không đổi. Trước mỗi Terraform plan/apply phải đóng gate, reconcile/import maintenance rule do lifecycle tái tạo vào đúng resource address rồi mới plan để tránh duplicate priority hoặc xóa nhầm gate. Chỉ operator start có quyền DeleteRule trên maintenance rule đã xác minh; không cho watchdog quyền mở gate. Nếu reconcile thất bại thì giữ maintenance và dừng deploy, không bỏ qua Terraform error.
- Deploy từng service/nhóm theo dependency, không docker compose down toàn bộ. Một replica không bảo đảm zero downtime; báo maintenance window. Không tự tạo thêm replica để che gián đoạn khi chưa kiểm tra scheduler/dedupe.

### 8. Các cổng mở cho người dùng
- Hạ tầng deploy thành công không đồng nghĩa sản phẩm production-ready. Trước public rộng cần seed hợp lệ từ người dùng, frontend HTTPS thật, tất cả smoke/failure checks, chi phí dự báo nằm trong ngân sách và không còn lỗ hổng secret.
- Đã phát hiện thiếu email reset/reapplication thật; người dùng chọn xử lý trong kế hoạch tính năng riêng. Không thêm fake SMTP/inbox/log secret, không tuyên bố email gửi thành công. Trong lúc chờ, chỉ kiểm thử với người tham gia đã biết giới hạn; chưa mở đăng ký đại trà.
- Đã phát hiện integration Kafka không khớp: Identity aggregate topic ecommerce.identity.events.v1, Notification subscribe hardcoded event-name topics và handler đòi topic==eventType. Không sửa routing bằng relay ad-hoc trong IaC. Khi nghiệm thu báo rõ phần event không đạt và yêu cầu task contract repair trước mở đại trà; không đánh dấu thông báo đạt chỉ vì broker healthy. Các prerequisite tính năng này không cản hoàn tất code Terraform và deploy API kiểm thử, nhưng cản tuyên bố end-to-end người dùng thật.
- Payment simulator vẫn là mô phỏng, không nhận tiền/thẻ thật. Giữ nhãn mô phỏng; không thay cổng tiền thật trong kế hoạch hạ tầng.

## Critical files & anchors
- compose.yaml: anchors x-eureka-client, env tokens/URLs và simulator network namespace — nguồn inventory runtime, không copy default dev secret lên AWS.
- gateway-service/src/main/java/com/example/gateway_service/routing/ProxiedRequestHeaders.java: filter — dùng request đã normalize sau ALB; normalize phải chạy trước cả rate limit và filter này, giữ anti-spoof/local behavior.
- identity-service/src/main/java/com/example/identity_service/config/MediaConfig.java: awsMode chọn DefaultCredentialsProvider và regional S3; local vẫn static credentials/path-style. Chỉ bật AWS mode trong runtime đã cấu hình.
- product-service/src/main/java/com/example/product_service/media/service/S3MediaStorage.java: ensureBucket/createBucket — AWS bucket do Terraform tạo, không ứng dụng.
- notification-service/src/main/java/com/example/notification_service/config/NotificationKafkaConfig.java: @KafkaListener và NotificationEventHandler.handle — mismatch topic là gate chức năng thật, không hạ tầng tự chữa.

## Verification
Các mục dưới là acceptance checks cho implementation, không phải kết quả đã chạy. Bằng chứng Dockerfile đã có được ghi ở đầu file; việc cập nhật thiết kế ALB chỉ kiểm tra tài liệu, chưa chứng minh AWS runtime. Prerequisites: Docker, JDK21/Maven, Terraform, AWS CLI, operator role và domain đã cấp; không áp dụng AWS nếu chưa có quyền chi phí được xác nhận.

1. Terraform, cwd repository root: terraform -chdir=infra/bootstrap init rồi validate; terraform -chdir=infra/environments/cloud-course init -backend-config=<operator backend file>, validate, plan -out=<file ngoài Git>. Inspect plan: đúng4 EC2, RDS private, một ALB IPv4/hai public subnet khác AZ, hai target group/cross-zone, ACM DNS validation, Route53 Alias, không NAT; state không có password/signing key. Dùng terraform test mock provider assertion SG chỉ ALB mở80/443 public, EC2 không mở808x/8761/9092/5432 ra0.0.0.0/0; A8081 và C8089 chỉ nhận SG ALB; storage protection hiện diện. Assert listener default404, đúng host/path/method regex, maintenance503 ưu tiên cao hơn serving rules, hai TG vẫn được forward rules tham chiếu, access logs tắt; không có default-forward hoặc public health rule. Không chạy apply như một syntax check.
2. Packaging: docker build -t ecommerce-identity:check identity-service và tương tự từng image thay đổi; docker compose --env-file=<operator nonsecret config> -f infra/aws/compose.<host>.yaml config --quiet với nonsecret fixture config. Không in full config/env chứa secret. python3 -m unittest discover -s infra/aws/tests -v kiểm chứng runtime prerequisite guard; test Docker non-root với permission0440/0400, missing mount trước writer, simulator/Kafka persistence dùng dữ liệu disposable. Container chạy java, không Maven, non-root; stop/start giữ state mount. Chưa có CI/hook cho các check này; không tuyên bố branch protection hoặc AWS runtime đã được kiểm chứng từ local tests.
3. S3 code checks: mvn -f identity-service/pom.xml -Dtest=AvatarEndpointsTests,AvatarsTests,SigningKeyConfigTests test; mvn -f product-service/pom.xml -Dtest=MediaServiceTests test, cộng test mới cho awsMode trong đúng hai module. Dùng lsp references trước sửa record để cập nhật constructors và tests affected. Không chạy toàn bộ suite. Với AWS role thật: presigned PUT một PNG hợp lệ ->2xx; finalize/read qua API -> ảnh đúng; truy cập object không ký ->403; C/D role bị deny; bucket missing không tự tạo.
- Thêm test mới product-service/src/test/java/com/example/product_service/deployment/FreshDatabaseBootstrapTests.java với PostgreSQL16 disposable (Docker cần sẵn): DB trắng -> product-base.sql -> Flyway V1–V5 -> Hibernate validate và GET categories trả10 ngành hàng; chạy bootstrap lần2 không mất row đã thêm; chỉ có một trong ba bảng -> abort không mutate. Copy SQL vào test qua path repository-relative tường minh, không dùng H2 thay Postgres. Nếu Product POM chưa có Testcontainers, thêm test-scoped BOM/library tương thích Spring Boot đang dùng, không runtime dependency. Chạy riêng mvn -f product-service/pom.xml -Dtest=FreshDatabaseBootstrapTests test sau edit cuối; không truy cập Supabase/RDS trong check này.
4. Proxy: mvn -f gateway-service/pom.xml -Dtest=HeadersTests,RateLimitTests,RoutingTests test và test mới cho ALB normalization với Gateway + StubService, không dùng proxy khác làm bằng chứng ALB. Test XFF không giả, XFF giả đơn/nhiều giá trị/header, IPv4/IPv6 cuối, XFF thiếu/sai, Forwarded/Host/Proto/Port giả, peer không tin cậy, health không-XFF; chứng minh normalize chạy trước rate-limit và downstream cùng nhận IP thật/protohttps. CORS credentials đúng origin, origin khác không có quyền, cookie Secure không mất. Sau apply có kiểm soát, chạy qua ALB thật: DNS/certificate/HTTP redirect hợp lệ, hai TG healthy; GET pay và POST confirm đúng rule, sai host/method hoặc thêm path segment ->404; /internal, /__sim/state, actuator, Swagger không public; gọi trực tiếp EIP8081/8089/DB/Kafka từ Internet bị chặn. Dùng token fixture giả khi thử route, không ghi URL/token thật vào log. Local test không thay bằng chứng listener/SG/ACM ALB thật.
5. Sau seed do người dùng: scripts/aws/smoke.sh --base-url https://api.<domain> --pay-url https://pay.<domain>, thông tin fixture từ file quyền0600 không Git: customer/seller/admin riêng, product/address ID thật. Input -> output: register/login, refresh/logout; browse products/categories; upload ảnh; cart/checkout -> simulator /pay -> callback -> cùng payment/order cập nhật, replay callback không thêm tác động; kiểm tra tồn kho/finance/in-app nếu prerequisite event repair đã hoàn tất. Nếu event/email chưa sửa, báo blocked bước tương ứng, không nới expected assertion. Frontend checkout/reset cookie dùng browser trên frontend do người dùng cấp, không có frontend thì không claim UI proof.
6. Load smoke riêng: k6 run -e BASE_URL=https://api.<domain> scripts/aws/load-smoke.js, 50 VUs/30s, mỗi VU một request đọc luân phiên product/category rồi sleep12s (khoảng4,2rps steady, không phải50 request đồng thời). Như vậy test từ một IP vẫn dưới general300requests/min hiện có, không cần tắt rate limit. Nhóm sample kiểm thử ghi bằng fixtures riêng trong smoke, không spam checkout chung. Threshold ban đầu: unexpected5xx<1%, p95<2s trên browse; đây là mục tiêu kỹ thuật cùng plan, không SLA sản phẩm. Theo dõi CPUCreditBalance trong các phiên chạy thật qua CloudWatch5 phút và ghi trường hợp hết credit; không suy sustained capacity từ30s. Standard mode phải có CPUSurplusCreditsCharged=0. Nếu cần50 request đồng thời liên tục, đây là bài đo khác phải tính lại rate/concurrency và ngân sách, không diễn giải test này thành kết quả đó.
7. Failure drills trong môi trường thử, không lúc phục vụ public: stop B rồi cold restart A -> GET /api/v1/identity/regions/provinces vẫn2xx sau startup, Product route503 rõ ràng; stop D -> backlog không mất, start D -> consumer resume, nội dung trùng không áp dụng2 lần khi event prerequisite đã sửa; restart C -> simulator record còn, không hứa replay webhook in-memory. scripts/aws/lifecycle.py stop/start ->4 instance+RDS đúng trạng thái, privateIP/DNS/JWT thumbprint ổn định, volume không bị format lại. Xác nhận maintenance rule503 trước stop/drain, vẫn maintenance khi start thất bại hoặc chỉ một TG healthy; chỉ gỡ gate sau đủ prerequisite, listener mặc định luôn404. Kiểm chứng TG vẫn health-check khi gate đóng; target unhealthy không tự mở gate. Test lease expiry ngắn -> cảnh báo/đóng gate/stop đúng mục tiêu, lease active không stop hoặc đóng gate, DB tự bật sau lease được stop lại. ALB vẫn tồn tại khi stop, ghi rõ chi phí tiếp tục. Reconcile/import gate trước Terraform plan/apply không trùng priority hoặc mất maintenance.
8. Restore: tạo snapshot RDS, restore vào DB thử private tạm thời trong budget, đối chiếu sample key/row của fixtures và khả năng login/read; không ghi đè DB đang dùng. Chạy rollback manifest phiên bản trước có schema tương thích -> health và browse hoạt động; schema không tương thích thì từ chối rollback, giữ snapshot phục hồi đã thử. Xóa DB thử chỉ sau operator chấp thuận vì là tài nguyên dữ liệu, giữ báo cáo không có PII/secret.
9. Scripts mới: python3 -m unittest discover -s scripts/aws/tests với AWS CLI/SSM/ELB responses giả lập cô lập: lease active không stop/đóng gate; expiry chỉ tạo/reuse maintenance503 đúng listener/priority/host, drain đúng TG/ID rồi stop ID/tag cho phép; invalid JSON không start; tạo gate/drain/SSM failed không force kill; gặp rule lạ tại priority dành riêng thì abort/cảnh báo; RDS stopping/stopped idempotent; missing volume abort trước writer; một TG unhealthy không gỡ gate; watchdog không gọi DeleteRule, sửa serving rule hoặc create/delete ALB. Start/stop lặp idempotent; reconcile gate Terraform thất bại không mở public. Với bootstrap SQL dùng PostgreSQL test thật như mục3; mock không thay proof DB hoặc ALB AWS thật.
- Race acceptance bắt buộc: watchdog đọc lease expired rồi bị tạm dừng; start lấy khóa, đọc lại/gia hạn lease và hoàn tất mở gate; khi watchdog tiếp tục lấy được khóa, phải đọc lại lease active và không đóng gate/deregister/stop. Ordering ngược: watchdog giữ khóa và đang drain/SSM stop thì start không được gia hạn/mở gate cho đến khi operation stop hoàn tất và khóa được release an toàn. Kiểm thử thêm hai watchdog trùng kỳ, conditional acquire chỉ một winner, stale owner không release được khóa mới, SSM timeout không nhả khóa khi command còn chạy và owner crash không tự cướp khóa. Dùng fake AWS responses/barrier xác định thứ tự trong scripts/aws/tests; khi triển khai xác minh conditional S3 operations trên bucket thử không chứa dữ liệu người dùng.

## Assumptions & contingencies
- Cap khởi điểm168 giờ bật cả cụm là tổng mọi phiên test + đợt mở liên tục; thay đổi thời lượng phải tính lại forecast trước start. EBS/S3/EIP vẫn tính phí khi stop; ALB-hour/public IPv4 tính suốt thời gian giữ ALB, không chỉ giờ EC2 bật; LCU theo usage. Domain tính theo năm. Không để lịch tự tắt cắt đợt public còn lease. Chưa có dự toán mới đạt<=150 USD thì không apply; không suy việc đã duyệt thiết kế ALB là đã duyệt hóa đơn.
- Nếu credits cạn hoặc RAM/DB saturation làm không đạt test: không tự bật Unlimited, nâng máy hoặc bỏ kiểm tra. Thu metrics, đánh dấu chưa đạt50 concurrent và đưa dự toán cấu hình tăng cụ thể để người dùng chốt; dừng mở public. Không áp vào tài nguyên đắt hơn trong cùng approval.
- Nếu quyền Academy, domain, frontend hoặc secret chưa có: vẫn hoàn thành manifests/Terraform/scripts và local checks; bước AWS/browser phụ thuộc ghi blocked, không tạo fallback giả. Terraform apply và domain purchase chỉ thực hiện khi operator cung cấp tài khoản/chi phí/đầu vào ở phase triển khai, không trong lượt lập kế hoạch.
- Không di chuyển Supabase, không seed demo thay người dùng, không thay contract nghiệp vụ để làm smoke pass. Hai gate email và Kafka contract repair cần kế hoạch tính năng riêng; thiếu gate thì chỉ bàn giao deployment kiểm thử, không claim sẵn sàng dùng đại trà.

## Nguồn thiết kế ALB

- Authority: yêu cầu người dùng chuyển sang ALB và cập nhật PLAN ngày 2026-12-01; không mở rộng thành Multi-AZ backend, NAT hoặc auto-apply.
- [ALB subnet, cross-zone, DNS và attributes](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/application-load-balancers.html).
- [ALB X-Forwarded headers và append semantics](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/x-forwarded-headers.html).
- [Listener rule conditions, regex và HTTP method](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/rule-condition-types.html).
- [Health checks và fail-open](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/target-group-health-checks.html).
- [Access logs chứa request URL](https://docs.aws.amazon.com/elasticloadbalancing/latest/application/load-balancer-access-logs.html).
- [ACM DNS validation và managed renewal](https://docs.aws.amazon.com/acm/latest/userguide/dns-validation.html).
- [ELB pricing](https://aws.amazon.com/elasticloadbalancing/pricing/) và [public IPv4 pricing](https://aws.amazon.com/vpc/pricing/): xác minh Singapore/giá thực tế khi lập dự toán, chưa ghi nhận quote mới trong lần sửa PLAN này.

