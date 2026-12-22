# Bot Discord duyệt deploy

Merge vào `main` chỉ build image và báo Discord. AWS chỉ thay đổi khi người có role **Release Manager** duyệt:

```
merge → build + smoke test → Discord: BUILD OK
  /promote          → chạy thử, Discord: kế hoạch #12 (service nào đổi, migration mới, cấu hình Terraform đổi)
  /confirm plan:12  → deploy thật đúng kế hoạch đó → Discord: DEPLOY OK, hoặc FAILED và đã rollback
```

| Lệnh | Ai dùng được | Tác dụng |
|---|---|---|
| `/status` | Mọi người | API có chạy không, bản build mới nhất, lần deploy gần nhất, kế hoạch chờ duyệt |
| `/promote [commit] [services] [migrations]` | Release Manager | Lập kế hoạch, chưa thay đổi gì. Mặc định: bản build đạt mới nhất, các service có thay đổi |
| `/confirm plan:<số>` | Release Manager | Deploy thật theo kế hoạch |
| `/cancel plan:<số>` | Release Manager | Bỏ kế hoạch chưa duyệt. Không dừng được lần deploy đang chạy |
| `/rollback` | Release Manager | Lập kế hoạch đưa AWS về trước lần deploy gần nhất, cũng cần `/confirm` |

Kế hoạch hết hạn sau 60 phút, hoặc ngay khi có lần deploy khác chạy sau nó. Rollback không hoàn tác database.

Bot là một Cloudflare Worker (`worker.js`). Nó không có quyền AWS và không lưu dữ liệu, chỉ gọi workflow `deploy.yml`.
Người có quyền ghi vào repo vẫn chạy được `deploy.yml` trong tab Actions, dùng khi bot hỏng.

## Cài đặt (một lần)

Đã cài ngày 2026-12-23 cho server "Phát triển ứng dụng Cloud": app `Ecommerce Deploy`, Worker
<https://ecommerce-deploy-bot.mynameisquangminh.workers.dev>. Các bước dưới đây để cài lại hoặc chuyển sang tài khoản khác.

Cần `deploy.yml` mới đã có trên `main`, Node.js 22 trở lên và một tài khoản Cloudflare miễn phí.

1. **Token GitHub**: người cài bot (phải có quyền ghi vào repo) tự tạo ở <https://github.com/settings/tokens/new>
   (Tokens classic), chỉ chọn quyền `public_repo`, có ngày hết hạn. Token này ghi được vào **mọi repo public** của người
   đó, nên chỉ dán vào Worker (bước 5), không gửi cho ai. Phạm vi hẹp hơn: chủ repo `quanpm2008` tạo fine-grained token chỉ
   cho repo `ecommerce`, quyền **Actions: Read and write** và **Contents: Read-only**.
2. **App Discord**: <https://discord.com/developers/applications> > New Application. Lấy **Application ID** và **Public Key**
   ở General Information, **Bot Token** ở tab Bot.
3. **Mời app vào server**: mở `https://discord.com/oauth2/authorize?client_id=<APPLICATION_ID>&scope=applications.commands`.
4. **Role**: tạo role `Release Manager`, gán cho người được duyệt. Bật Developer Mode (User Settings > Advanced), chuột phải
   vào role > Copy Role ID, chuột phải vào server > Copy Server ID.
5. **Worker**: điền `DISCORD_PUBLIC_KEY` và `RELEASE_MANAGER_ROLE_ID` vào `wrangler.toml` (hai giá trị này không bí mật), rồi:

   ```bash
   cd deploy/discord-bot
   npx wrangler login
   npx wrangler deploy                    # in ra địa chỉ https://ecommerce-deploy-bot.<tài khoản>.workers.dev
   npx wrangler secret put GITHUB_TOKEN   # dán token ở bước 1
   ```

6. **Nối Discord với Worker**: General Information > **Interactions Endpoint URL** = địa chỉ ở bước 5. Discord gọi thử
   ngay, lưu được nghĩa là chữ ký đúng.
7. **Đăng ký lệnh** (chạy lại khi sửa `commands.json`): `node register-commands.mjs`, dán Bot Token khi được hỏi. Đổi app hoặc
   server thì sửa hai mã ở đầu file này. Bot Token chỉ dùng ở bước này, không đưa vào Worker hay git.
8. **Thử**: `/status` → `/promote services:discovery-service` → đọc kế hoạch → `/cancel`. Sau đó mới thử `/confirm`.

Khi có từ hai Release Manager, đặt `REQUIRE_SECOND_APPROVER = "true"` rồi `npx wrangler deploy` lại: người duyệt phải khác
người lập kế hoạch.

## Sửa bot

`node --test` trong thư mục này (CI cũng chạy). Tên lần chạy trong `deploy.yml` (`run-name`) và `PLAN_NAME` trong `worker.js`
phải khớp nhau, có test kiểm tra. Sửa xong chạy `npx wrangler deploy`; merge không tự cập nhật Worker.
