# Execution Plan: Luồng CI/CD tự động với bot Discord

Date: 2026-12-09

## Status

Active. Giai đoạn 0–2 xong, chạy trên `main` của cả hai repo. CD frontend chạy thật từ 2026-12-22. CD backend
(`deploy.yml`) đã deploy cả 9 service qua bot Discord (2026-12-23, bản `cd3ad90`) và đã rollback thật
`discovery-service` (2026-12-23, `deploy/discord-bot/README.md`).

## Outcome

- Mỗi PR: CI tự chạy test/build cho service bị sửa; bot Discord báo pass/fail, service nào bị sửa, test nào lỗi,
  có migration mới không.
- Merge vào `main`: image được build một lần, đẩy lên GHCR, bot báo bản build. Không tự deploy.
- AWS chỉ đổi khi có lệnh trên Discord: `/promote` (kế hoạch) → `/confirm`; có `/cancel`, `/rollback` và `/status`.
  Không còn `/release`: chỉ có một môi trường, nên không có bản staging để gắn tag rồi đưa lên.

## Context

- NFR-PERF-07 (`docs/NFR.md`): image production là jar qua multi-stage build, không chạy `mvn spring-boot:run`.
- NFR-SCAL-05, REQ-ENG-010: chạy trên ít VM bằng Docker Compose, không Kubernetes.
- NFR-OPS-01: `/actuator/health` cho healthcheck và chờ deploy.
- Decision 0001 (cookie refresh `Secure`, `SameSite=Strict`), decision 0002 (rate limit theo địa chỉ socket).
- API spec §3.1: dev/staging `https://api-dev.<domain>`, production `https://api.<domain>`.
- Hạ tầng: AWS (EC2). 1 hay 2 VM chưa chốt; không đổi pipeline, chỉ đổi host và file env.

## CD lên AWS (2026-12-22, thay giai đoạn 3)

Hạ tầng thật là ECS Fargate, ECR, ALB nội bộ sau CloudFront, RDS (`docs/aws-cloudfront-runbook.md`), không phải EC2 với
Docker Compose qua SSH như dự kiến ban đầu. Chỉ có một môi trường nên không có staging riêng; HTTPS do CloudFront lo.

| Phần | Luồng | Trạng thái |
|---|---|---|
| Frontend | push `main` → lint, build → S3 → xoá cache CloudFront (`deploy-frontend.yml`, repo frontend) | Đang chạy |
| Backend | `build.yml` (GHCR, smoke) → tin Discord → `/promote` → kế hoạch → `/confirm` → `deploy.yml`: ECR → rolling update ECS → smoke test CloudFront → rollback nếu lỗi → Discord | Đang chạy: cả 9 service đã deploy bằng CD (2026-12-23, `cd3ad90`) |

`deploy/ecs-deploy.py` chỉ deploy service có code đổi so với bản đang chạy (`APP_RELEASE`), giữ nguyên task definition
trừ image và số phiên bản, dùng chung khoá `operations/environment.lock` với `scripts/aws/`. Nó dừng trước khi đổi gì
nếu hệ thống đang tắt, có migration mới (trừ khi bật `allow_migrations`), hoặc image thiếu OpenTelemetry agent.

### Mở rộng CD cho Assistant

- Theo [REQ-AST-001](../../requirements/assistant.md), giữ JWT tại Gateway, token riêng với Identity, schema `assistant` và Gemini key ngoài Git.
- Thêm image có ADOT, inventory Terraform/ECS, bootstrap, mạng, operator và bot. Kiểm tra bằng Terraform mock, test bootstrap, rollout/rollback và smoke qua Gateway.
- Trước khi dùng CD cho 10 service: duyệt chi phí, bootstrap dưới maintenance theo runbook, cập nhật Worker. Không dùng CD để sửa cấu hình hoặc tạo service. Nếu bootstrap lỗi, giữ maintenance, phục hồi theo runbook; rollback image không hoàn tác Flyway.
- 23/12: Duyệt kèm cấu hình VNPay đang chạy, thay proof simulator bằng giao dịch VNPay Sandbox, Gateway healthy, API và IPN trả `97` khi sai checksum. Nếu lỗi, phục hồi maintenance. Chỉ rút hạn tới 01:19 27/12 giờ Việt Nam khi triển khai Assistant và forecast ≤150 USD. Dự toán tải thấp: gross 64,18 USD đến hết 22/12 UTC + (91 giờ × 0,512 USD + 5 ngày × 4,60 USD cho giám sát, lưu trữ và edge) × 1,10 + 3 USD frontend ≈ 143,73 USD. Kiểm tra lại trước apply.
- [ ] Nghiệm thu AWS sau khi duyệt hạ tầng và release: `/promote services:assistant-service`, kiểm tra plan rồi `/confirm`, kiểm tra chat có đăng nhập.

Việc cần làm:

- [ ] (Làm sau cũng được) Environment `production` trên GitHub: có người duyệt, chỉ cho nhánh `main`. GitHub tự tạo
      environment này ở lần chạy đầu, chưa có bảo vệ; lúc đó ai push được vào repo cũng deploy và dùng role được.
- [x] Role `ecommerce-github-deploy` trên AWS từ `deploy/aws/github-deploy-{trust,policy}.json`, thời gian phiên tối đa
      2 giờ (cần nâng lên 3 giờ, mục dưới). OIDC provider đã có (`infra/environments/cloud-course/frontend-publisher.tf`).
- [ ] **Trước khi merge `deploy.yml` mới:** nâng Maximum session duration của role `ecommerce-github-deploy` trên AWS lên
      3 giờ (IAM > Roles > Edit). `deploy.yml` xin phiên 10800 giây; role còn 2 giờ thì AWS từ chối đăng nhập, và
      `/promote`, `/confirm`, `/rollback` đều lỗi.
- [ ] Người vận hành hạ tầng (`mquang279`) xem phần sửa để Terraform và CD không ghi đè nhau: `ecs.tf` có
      `ignore_changes = [desired_count, task_definition]` và `skip_destroy = true`, `lifecycle.py start` giữ bản CD deploy
      gần nhất. Chi tiết: `docs/aws-cloudfront-runbook.md`, mục "Khi backend được deploy bằng CD".
- [x] Migration identity V14, product V7 và V8 (`CREATE EXTENSION pg_trgm`/`vector`): hai service khởi động được với các
      migration này trong lần deploy 9 service (2026-12-23, `migrations=true`), không lỗi quyền.
- [x] Chạy thử `dry_run`, rồi deploy riêng `discovery-service` (kết quả ở Progress).
- [x] Deploy 8 service còn lại (2026-12-23, kết quả ở Progress).
- [ ] Thử tay trên bản `cd3ad90`: đặt đơn "Mua ngay" và thanh toán. Smoke test chỉ gọi vài API công khai, không kiểm tra
      hai luồng này.
- [x] Cài bot Discord theo `deploy/discord-bot/README.md` (2026-12-23).
- [x] Deploy thật qua bot: `/promote services:discovery-service` → `/confirm` (2026-12-23, kết quả ở Progress).
- [x] Rollback thật qua bot: `/rollback` → `/confirm` (2026-12-23, kết quả ở Progress). Khi bot lỗi:
      Actions > Deploy backend > Run workflow, chạy với `dry_run` rồi chạy lại không có `dry_run`.

Thứ tự khi không deploy tất cả: `order-service` mới gọi API mới của `identity-service`, nên identity phải lên trước hoặc cùng
lần (script tự xếp identity trước order trong một lần deploy). Tin kế hoạch không cảnh báo phụ thuộc kiểu này.

Thời gian: service lên lần lượt, mỗi cái 4–8 phút, cả 9 khoảng 55 phút; rollback cả 9 cũng lâu chừng đó. Vì vậy các giới hạn
đi cùng nhau, đổi một cái phải tính lại cả bộ: `--budget-minutes` 75 (quá mức này thì không bắt đầu service mới mà rollback),
`--timeout` 15 phút mỗi service, job 175 phút, phiên AWS 3 giờ.

Giới hạn: không chạy Terraform (biến môi trường, secret mới cần `terraform apply` rồi `scripts/aws/deploy.py`; script in cảnh báo). `payment-service` gián
đoạn mỗi lần deploy (min 0%, max 100%). Deploy `discovery-service` làm API danh mục trả 503 khoảng 30 giây (Eureka mới khởi động chưa có danh bạ). Chưa có assistant-service trên AWS. Job bị huỷ giữa chừng không kịp rollback; nếu
khoá `environment.lock` còn sót, kiểm tra không có thao tác nào đang chạy rồi xoá object đó trong bucket artifacts.

## Scope

In scope: GitHub Actions cho `ecommerce` và `ecommerce-frontend`, image trên GHCR, deploy bằng Docker Compose qua
SSH lên EC2, bot Discord (webhook báo tin + slash command qua Cloudflare Worker).

Out of scope: Kubernetes, nhiều instance gateway, thay database đang dùng.

## Approach

| Giai đoạn | Làm gì | Xong khi |
|---|---|---|
| 0. Chuẩn bị repo | Dockerfile 2 target (`dev`/`prod`), `compose.prod.yaml`, `.env.prod.example`, frontend đọc URL API lúc chạy | Image prod build và chạy được (đã xong, xem Validation) |
| 1. CI + bot báo PR | `ci.yml` (test theo service bị sửa, frontend lint/build), `notify-pr.yml` gửi Discord webhook | Mở PR thử trên fork → bot báo đúng pass/fail |
| 2. Build image | `build.yml` khi push `main`: build target `prod`, đẩy `ghcr.io/quanpm2008/<repo>/<service>:sha-<short>` | Image xuất hiện trên GHCR |
| 3. Staging (đã thay bằng "CD lên AWS") | Dựng EC2, `deploy.yml` (SSH → `docker compose pull/up` → chờ health → smoke test → rollback nếu lỗi), tự chạy sau build | Merge → staging tự lên, bot báo kết quả |
| 4. Bot lệnh + production | Worker nhận `/status /promote /confirm /cancel /rollback`, gọi `workflow_dispatch` | `/promote` + `/confirm` deploy đúng bản trong kế hoạch lên AWS |

Thử nghiệm: làm trên fork cá nhân của 2 repo với kênh Discord thử. Các trigger `push` vào `main`,
`workflow_run`, `workflow_dispatch` chỉ chạy theo file workflow trên nhánh mặc định, nên một nhánh trong repo nhóm
chỉ thử được phần CI của PR. Chạy ổn trên fork thì mở PR `ci/deploy-prep` vào repo nhóm.

Phân quyền bot: role Discord `Release Manager`; Worker kiểm tra role ID, không kiểm tra tên người, nên thêm/bớt người
chỉ cần gán role. Cờ `REQUIRE_SECOND_APPROVER` (người `/confirm` phải khác người `/promote`) tắt khi mới có 1 người
giữ role, bật khi có từ 2 người.

## Risks And Recovery

- Flyway chỉ chạy tiến: rollback image không hoàn tác schema. Migration phải tương thích ngược (expand/contract);
  bot cảnh báo khi bản promote có migration mới; `deploy.sh` sao lưu DB trước khi deploy production.
- Mỗi môi trường phải có `IDENTITY_TOKEN_SIGNING_KEY` cố định, nếu không mỗi lần deploy đăng xuất mọi người
  (`compose.prod.yaml` từ chối chạy khi thiếu).
- Staging và production phải dùng database riêng.
- RAM: mỗi môi trường khoảng 11 JVM (heap mặc định 384 MB) + Kafka + OpenSearch (512 MB heap); ước lượng 6–8 GB/môi trường, cần đo thực tế.
- Rollback: deploy lại tag trước (`IMAGE_TAG` cũ) bằng cùng `deploy.yml`.
- **Product-service không khởi động trên database trống** (2026-12-09, thấy khi chạy smoke test): migration V1–V7 không
  tạo bảng gốc `categories`, `products`, `reviews` (trước đây do `ddl-auto=update` tạo), V7 lỗi `relation "products"
  does not exist`. Database dev dùng chung đã có các bảng này nên không lộ ra. Smoke test tạm tạo chúng bằng
  `product-service/src/test/resources/test-base-schema.sql` như test của product. Trước khi tạo database mới cho
  staging/production cần một baseline migration do người phụ trách product-service viết (không được sửa migration
  đã chạy; database dev đã ở V7). Khi có secret `SMOKE_DB_URL`, smoke test dùng bản sao database dev nên không cần
  bước tạm này; nó chỉ còn cho trường hợp database trống.
- **Supabase session pooler chỉ cho 15 kết nối cho cả nhóm** (`EMAXCONNSESSION ... pool_size: 15`, đo 2026-12-09):
  8 service có database, mỗi service Hikari mặc định giữ 10 kết nối, nên một stack đầy đủ chiếm hết pool trong vòng
  một phút và chặn mọi người khác. Vì vậy smoke test không nối thẳng Supabase mà chép dữ liệu sang database tạm
  (`deploy/copy-shared-db.sh`, một kết nối `pg_dump`). `compose.prod.yaml` giới hạn pool mỗi service
  (`DB_POOL_SIZE`, mặc định 5, `DB_MIN_IDLE` 1; NFR-PERF-09). Staging/production cần database riêng có đủ kết nối.

## Progress

- [x] Dockerfile 9 service: target `dev` (giữ cách chạy cũ) và `prod` (jar trên `eclipse-temurin:21-jre`, user
      không root, có `curl` cho healthcheck); payment-simulator multi-stage.
- [x] `compose.yaml` và `up.sh` build target `dev`; `DEVELOPMENT.md`, `identity-service/RUN.md` cập nhật.
- [x] `compose.prod.yaml`: chạy image theo `IMAGE_REGISTRY`/`IMAGE_TAG`, không mount source, chỉ mở 4 cổng public
      (app, API, media, trang thanh toán), mọi cổng là biến, bỏ `container_name` cố định, healthcheck mọi service,
      bắt buộc signing key và origin public, thêm service `frontend`.
- [x] `.env.prod.example` (đã mở trong `.gitignore`).
- [x] Frontend: `API_BASE_URL`/`MEDIA_PUBLIC_BASE_URL` đọc lúc container khởi động (`src/services/runtimeConfig.ts`,
      `docker/40-runtime-config.sh`), cache header nginx.
- [x] Giai đoạn 1–2 (viết): `ci.yml` (paths-filter → test Maven + kiểm tra image theo service bị sửa; frontend lint/build/image),
      `build.yml` (build + đẩy GHCR mọi service, smoke test cả stack trên runner bằng `compose.prod.yaml`,
      `deploy/ci-env.sh`, `deploy/smoke-test.sh`), job cuối gửi Discord (`.github/scripts/notify_discord.py`, bản sao ở
      repo frontend). Trigger gồm `ci-sandbox` để thử không đụng `main`.
- [x] Smoke test dùng dữ liệu đã seed: `deploy/copy-shared-db.sh` chép 8 schema của app từ Supabase vào database tạm
      (PostgreSQL 17 + pgvector như Supabase, `POSTGRES_IMAGE`); smoke test đăng nhập bằng admin ngẫu nhiên do
      bootstrap tạo trên bản sao, nên chỉ cần một secret.
- [ ] Thêm secret `SMOKE_DB_URL` (`postgresql://<user>:<password>@<host>:5432/postgres?sslmode=require`) vào repo
      `ecommerce`; không có thì smoke test chạy trên database trống.
- [x] CI dựng PostgreSQL 16/Kafka/ElasticMQ cho test finance, order, payment, product (`.github/scripts/test-deps.sh`):
      PR #14 lần 1 lỗi hàng loạt vì các test này cần hạ tầng chạy sẵn; tin Discord không cắt mất service nữa.
- [x] Payment `PaymentCollectionPostgresTests` không xoá 2 bảng của V9 (`payment_paid_checkout`,
      `payment_order_refund_inbox`) khi dọn dữ liệu: lỗi khoá ngoại khi chạy sau `OrderRefundPostgresTests`. Maven chạy
      các lớp test theo thứ tự file trên đĩa nên CI lúc đỏ (PR #19) lúc xanh (PR #20) với cùng code. Sửa: xoá thêm 2
      bảng đó trước `payments.deleteAll()`. Kiểm tra (PostgreSQL/Kafka của `test-deps.sh`, Java 21): trước khi sửa,
      `OrderRefundPostgresTests` rồi `PaymentCollectionPostgresTests` thì 6/6 lỗi; sau khi sửa, cả 51 test qua với
      `-Dsurefire.runOrder=alphabetical` và `reversealphabetical`.
- [ ] Payment-simulator `SimulatorServerTests.paymentConfirmDispatches...` (gửi lại request cũ nhận 409 thay vì 200):
      chưa thấy lại, PR #19 và #20 đều qua.
- [x] Sau khi merge `main` (2026-12-14): thêm `assistant-service` vào `ci.yml`, ma trận và smoke test của `build.yml`,
      `compose.prod.yaml`; Dockerfile của nó theo 3 target như các service khác (bỏ `Dockerfile.prod` không ai dùng);
      `compose.yaml` build target `dev`. `opensearch` (mới từ `main`) vào `compose.prod.yaml` (không tên cố định, không
      mở cổng) và danh sách smoke test. Token mới vào `.env.prod.example`; `ci-env.sh` sinh ngẫu nhiên cả token có
      `TOKEN` giữa tên (`IDENTITY_INTERNAL_TOKEN_*`, trước đây rơi về token dev mặc định).
- [x] Build image tự thử lại 1 lần (`ci.yml`, `build.yml`): PR #14 lần 3, discovery lỗi ở `dependency:go-offline`
      (lỗi tải Maven, cùng Dockerfile đã build được ở 2 lần trước; chạy lại trên máy với `.m2` trống thì thành công).
- [x] Nguyên nhân thật (log PR #14 lần 4, discovery lỗi cả lần thử lại): Maven Central trả 429 Too Many Requests cho
      POM cha đầu tiên; Maven 3.9 chỉ thử lại 3 lần cách 5 s rồi bỏ. Cờ `-Dmaven.wagon.http.retryHandler.count=3` trong
      Dockerfile không có tác dụng (Maven 3.9 mặc định không dùng transport wagon). Sửa: 11 Dockerfile đặt
      `MAVEN_ARGS` với `aether.connector.http.retryHandler.count=6`, `interval=10000` (thử lại 429/503); `ci.yml` đặt
      cùng biến cho bước test và ghi cache layer image (`cache-to`), để lần chạy lại của PR không tải lại từ Maven
      Central khi `pom.xml` không đổi.
- [x] Merge PR #14 vào `ci-sandbox` (run 49255173137): finance-service lỗi `dependency:go-offline` cả 2 lần, mỗi lần
      ~3,5 phút (hết số lần thử lại 429). Khác CI của PR (finance qua): `build.yml` không có bước test nên 11 image
      cùng tải từ Maven Central một lúc, và cache của PR không dùng được trên nhánh khác. Sửa: CI tải từ bản sao Maven
      Central của Google (`MAVEN_MIRROR` trong `ci.yml`/`build.yml`, truyền vào Dockerfile qua `build-arg`; bước test
      của `ci.yml` ghi `~/.m2/settings.xml`). Không truyền (compose, `up.sh`) thì vẫn tải từ Maven Central. Kiểm tra:
      finance `go-offline` với `.m2` trống qua mirror, Maven 3.9.16 và 3.10: BUILD SUCCESS, không request nào tới
      `repo.maven.apache.org`.
- [x] Merge PR #17 (run 49261235296): 11 image qua, smoke lỗi khi nạp bản sao database dùng chung (`operator class
      public.gin_trgm_ops does not exist`): `copy-shared-db.sh` dump theo schema (`-n`) nên bỏ mọi extension không
      ghi bằng `-e`, mà index của product V8 và identity V14 cần `pg_trgm`. Sửa: dump cả `vector` và `pg_trgm`; bước
      nạp chạy hết bản dump rồi liệt kê mọi câu lỗi (không dừng ở câu đầu), vẫn làm smoke test lỗi nếu có.
- [x] Smoke lần sau: `Bind for 0.0.0.0:8089 failed: port is already allocated`. `main` 6b565a0 tách network của
      payment-simulator khỏi payment-service (simulator tự mở 8089 trong `compose.yaml`), còn `compose.prod.yaml` vẫn
      mở 8089 trên payment-service. Sửa: payment-service `ports: !reset []`, payment-simulator mở
      `PAYMENT_PAGE_PUBLIC_PORT`. Render compose prod với env CI: không cổng nào trùng.
- [x] Smoke test tách ra `deploy/smoke.sh` (`up <tag>`, `test`, `logs`, `down`, `apps`), dùng chung cho hai nơi:
      `build.yml` sau merge (image trên GHCR, như trước) và job `smoke` mới của `ci.yml` trên PR (image build ngay trên
      runner bằng `docker/bake-action`, dùng cache layer của Actions, không push). Job PR chỉ chạy khi PR sửa compose,
      `.env.prod.example`, `deploy/`, `.github/`, Dockerfile, `pom.xml` hoặc `src/main/resources` của service; bị skip
      (tính là đạt nếu sau này bật required check) với PR khác. Lý do: lỗi 8089 và `pg_trgm` chỉ lộ sau merge, `main`
      giữ commit hỏng đến khi có PR sửa. Không chạy smoke trên máy dev (quyết định của người phụ trách CI/CD).
- [x] Chạy thử trên GitHub (backend): PR #19 `ci/deploy-prep` → `ci-sandbox` (run 49269963040): smoke test của PR
      qua (~4 phút), mọi test qua trừ payment (lỗi test đã biết ở trên). Merge vào `ci-sandbox` (run 49270801037):
      11 image đẩy lên GHCR (~30 s mỗi image nhờ cache), smoke test qua (~4 phút), Discord báo BUILD OK.
- [x] Bỏ `ci-sandbox` khỏi trigger của `ci.yml`, `build.yml`.
- [x] Merge `ci/deploy-prep` vào `main` (backend); chạy thử repo frontend.
- [x] CD backend (viết): `deploy.yml`, `deploy/ecs-deploy.py`, chế độ `public` của `smoke-test.sh`, tin Discord `deploy`;
      `build.yml` build image kèm OpenTelemetry agent mà task definition trên ECS nạp (image trước đó không có).
- [ ] Product-service: baseline migration cho bảng gốc (Risks).
- [x] Chạy CD backend lần đầu trên AWS (2026-12-23), từ nhánh `ci/cd-aws` bằng trigger tạm (đã gỡ): commit 8e52904, build
      run 51124598199 (11 image, smoke test, 5 phút 51 giây), deploy run 51124598282 (14 phút 14 giây, gồm chờ build):
      đăng nhập OIDC, kế hoạch 9 service, `discovery-service` `:12` → `:13` (khoảng 5 phút, 0 task lỗi), smoke test qua
      CloudFront đạt, khoá đã nhả. Rollback chưa xảy ra trên AWS, mới có test với AWS giả lập.
- [x] Giai đoạn 4: bot (`deploy/discord-bot/`), `ecs-deploy.py --rollback` và tin kế hoạch đã viết (2026-12-23), test với
      GitHub/AWS giả lập. Đã cài bot (2026-12-23): Worker `ecommerce-deploy-bot` trên Cloudflare, public key và role
      Release Manager trong `wrangler.toml`, đăng ký lệnh bằng `register-commands.mjs`.
- [x] Deploy đầu tiên qua bot (2026-12-23). Lần `/confirm` đầu (run 51235358374) dừng trước khi đổi gì vì một thao tác tay
      ngoài CD đang giữ khoá (10:02–10:14). Lần sau: `discovery-service` `:14` (f2dddc7) → `:15` (cd3ad90), bắt đầu 10:25,
      ổn định sau 4 phút 42 giây, 0 task lỗi, nhả khoá 10:31, không rollback. `:14` là lần chạy thứ hai của trigger tạm
      (01:01 cùng ngày).
- [x] Rollback đầu tiên qua bot (2026-12-23): `discovery-service` `:15` → `:14`, bắt đầu 10:39, ổn định sau 4 phút 42 giây,
      0 task lỗi, nhả khoá 10:44; 9 service đều 1/1 task. Tự rollback khi deploy lỗi thì chưa xảy ra trên AWS.
- [x] Deploy cả 9 service qua bot lần đầu (2026-12-23, run 51247967519, `services=all migrations=true`): discovery từ f2dddc7,
      8 service còn lại từ 74bc812, đều lên cd3ad90. Bắt đầu thay service 11:36, gateway (cuối cùng) xong 12:28, cả run 56 phút
      28 giây; smoke test đạt, không rollback, khoá đã nhả, 9 service đều 1/1 task. Lâu nhất: cart 7 phút 39 giây,
      payment 6 phút 59 giây.
- [x] Nâng giới hạn thời gian (2026-12-23, chưa chạy trên GitHub): lần trên, gateway bắt đầu chỉ khoảng 2 phút trước mốc 50
      phút; trễ hơn là script rollback cả 8 service đã lên. `--budget-minutes` 50 → 75, job 115 → 175 phút, phiên AWS
      2 → 3 giờ. Không tăng riêng 50 được: phiên 2 giờ không đủ để rollback hết.

## Decisions

- 2026-12-09: Build một lần, deploy nhiều nơi: CI build target `prod` một lần lúc merge, promote/release chỉ gắn tag.
- 2026-12-09: Một số phiên bản chung cho cả hệ thống (backend và frontend cùng `vX.Y.Z`).
- 2026-12-09: File deploy nằm trong repo `ecommerce` (`compose.prod.yaml`), không tạo repo deploy riêng.
- 2026-12-23: Merge không bao giờ tự deploy; bỏ trigger `workflow_run` và biến `CD_AUTO_DEPLOY`. Bot không giữ quyền AWS
  và không lưu gì: kế hoạch là một lần chạy `dry_run` của `deploy.yml`, `/confirm` đọc lại nó từ tên lần chạy.
- 2026-12-23: Lệnh duyệt trên Discord chỉ áp dụng cho backend; frontend vẫn tự deploy khi merge (`deploy-frontend.yml`).
- 2026-12-23: Rollback dựa vào nhãn trong task definition (bản trước, lần deploy), không deploy lại tag cũ: bản 74bc812
  đang chạy trên AWS không có image trên GHCR.
- 2026-12-09: Smoke test chạy trên bản sao dữ liệu dev, không nối thẳng database dev: tránh hết pool của Supabase,
  và migration của commit mới được thử trên dữ liệu thật trước khi chạy lên database dùng chung.
- Chờ quyết định — HTTPS: cookie refresh `Secure` nên ngoài localhost phải chạy HTTPS (cần domain). Decision 0002
  đếm rate limit theo địa chỉ socket, nên đặt reverse proxy (Caddy/ALB) trước gateway sẽ gộp mọi người dùng vào một
  IP. Hai hướng: (A) gateway tự giữ TLS (Spring Boot SSL bundle), không đổi decision; (B) Caddy tự cấp chứng chỉ cho
  cả 4 địa chỉ public + sửa decision 0002 và gateway để tin `X-Forwarded-For` chỉ từ proxy.

## Validation

- `docker compose -f compose.yaml -f compose.prod.yaml config` với env thử: hợp lệ; không service nào còn `build`,
  volume source hay `container_name`; cổng public chỉ 80/8081/8333/8089; signing key PEM nhiều dòng đọc đúng.
- `docker compose -f compose.yaml config`: mọi service Java vẫn build target `dev`.
- Smoke test chạy trên máy dev với image `prod` build tại chỗ (2026-12-09): `ci-env.sh` → `compose.prod.yaml` +
  database pgvector + bảng gốc product → 10 service healthy sau 49 s; `smoke-test.sh` đạt 5/5 (health, categories,
  provinces, đăng nhập admin, `/users/me`).
- `notify_discord.py`/`job_result.py` với dữ liệu giả: tin PR và tin build đúng giới hạn Discord, mention bị tắt.
- Test với `test-deps.sh` trong container Java 21 dùng chung network của `ci-deps` (2026-12-10): finance 21/21,
  order 106 (1 skip), product 40 (1 skip) đạt; payment 44/50, 6 lỗi do test dọn dữ liệu thiếu bảng (chạy riêng class
  đó thì đạt).
- Workflow: kiểm tra cấu trúc bằng script (YAML, `needs`/`steps` tham chiếu đúng, file được gọi tồn tại);
  chưa chạy actionlint. `ci.yml` đã chạy trên GitHub (PR #14, 3 lần); `build.yml` chưa.
- Sau khi thêm assistant (2026-12-14): `compose.yaml` + `compose.prod.yaml` với env từ `ci-env.sh` render được; 11
  service Java chạy từ image GHCR, không còn `build`/bind mount; `opensearch` không tên cố định, không cổng; 26 token
  ngẫu nhiên, không còn token dev mặc định; token assistant↔identity khớp. `compose.yaml` build assistant target `dev`.
- `docker build` target `prod` cho cả 9 service và payment-simulator (2026-12-09): đều đạt, image ~0,5–0,7 GB (image
  dev 1,09 GB); chạy bằng user `app`. discovery-service chạy thử: `/actuator/health` = UP.
- Nối thẳng Supabase (2026-12-09): 12/13 container healthy, identity-service lỗi `EMAXCONNSESSION` (pool 15 đã đầy);
  đã dừng ngay. Lần chạy này product-service đã áp migration V7 của `main` lên database dev (extension `vector`, bảng
  `product_embeddings` trống).
- Bản sao Supabase (2026-12-09): `copy-shared-db.sh` chép 76 bảng (4,4 MB, 1.600 sản phẩm, 228 user) trong 40 s;
  cả stack healthy sau 46 s; `smoke-test.sh` đạt 5/5 (admin do bootstrap tạo trên bản sao). Đường dự phòng (database trống + bảng gốc
  product) vẫn chạy được trên PostgreSQL 17.
- Frontend: `npm run lint`, `npm run build` đạt; image chạy với `API_BASE_URL` ghi đúng `/runtime-config.js`
  (`Cache-Control: no-store`), fallback SPA và cache `/assets/` đúng; script escape được `"` và `\`.

- CD backend (2026-12-22): `python3 -m unittest discover -s deploy/tests` 12/12 (AWS giả lập: rollback khi task không lên
  hoặc smoke test lỗi, dừng khi hệ thống tắt/có khoá/có migration); `smoke-test.sh <CloudFront> public` đạt 5/5 trên hệ
  thống thật. Chưa chạy: `deploy.yml` trên GitHub, đẩy ECR, cập nhật ECS, build image kèm agent.

## Result

Điền khi xong giai đoạn 4.
