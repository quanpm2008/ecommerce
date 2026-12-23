#!/usr/bin/env python3
"""Posts a CI/CD summary to a Discord channel through a webhook. Standard library only.

Usage: notify_discord.py pr      (end of ci.yml: the PR, what changed, each job's result, new migrations)
       notify_discord.py build   (end of build.yml: images pushed, smoke test, the tag to deploy)
       notify_discord.py deploy  (end of deploy.yml: services updated, smoke test, rollback)

Environment:
  DISCORD_WEBHOOK_URL  repository secret; empty = print the message and exit (fork PRs get no secrets)
  GITHUB_TOKEN         to read the PR, its files and commits
  NEEDS_JSON           ${{ toJSON(needs) }}: the result of every job this one waited for
  PR_NUMBER            pr mode
  RELEASE              deploy mode: the commit deployed (empty for a rollback)
  IS_PLAN, IS_ROLLBACK deploy mode: "true" for a dry run / a rollback; REQUESTED_BY: who asked for it
  RESULTS_DIR          job_result.py output, default "results"
  AREA_PREFIX          path prefix dropped before grouping changed files (frontend: "ecommerce-frontend/")
  DRY_RUN=1            print the payload instead of sending it
  GITHUB_REPOSITORY, GITHUB_SERVER_URL, GITHUB_API_URL, GITHUB_RUN_ID, GITHUB_SHA, GITHUB_REF_NAME: set by Actions

PR titles, branch names and commit messages are untrusted: they only ever go into the JSON payload, and mentions are
disabled so a title cannot ping @everyone.
"""
import glob
import json
import os
import sys
import time
import urllib.error
import urllib.request

GREEN, RED, GREY = 0x2EA043, 0xCF222E, 0x8C959F
ICONS = {"success": "✅", "failure": "❌", "cancelled": "⛔", "skipped": "⏭️"}


# ---------------------------------------------------------------------------------------------------------------------
# Input

def env(name, default=""):
    return os.environ.get(name, default) or default


def github_get(path):
    url = f"{env('GITHUB_API_URL', 'https://api.github.com')}{path}"
    req = urllib.request.Request(url, headers={
        "Accept": "application/vnd.github+json",
        "Authorization": f"Bearer {env('GITHUB_TOKEN')}",
        "X-GitHub-Api-Version": "2022-11-28",
    })
    with urllib.request.urlopen(req, timeout=20) as resp:
        return json.load(resp)


def github_get_all(path, limit_pages=3):
    items = []
    for page in range(1, limit_pages + 1):
        sep = "&" if "?" in path else "?"
        batch = github_get(f"{path}{sep}per_page=100&page={page}")
        items.extend(batch)
        if len(batch) < 100:
            break
    return items


def load_results():
    results = []
    for path in sorted(glob.glob(os.path.join(env("RESULTS_DIR", "results"), "*.json"))):
        try:
            with open(path, encoding="utf-8") as fh:
                results.append(json.load(fh))
        except (OSError, ValueError):
            continue
    return results


def load_needs():
    try:
        return json.loads(env("NEEDS_JSON", "{}"))
    except ValueError:
        return {}


# ---------------------------------------------------------------------------------------------------------------------
# Formatting (pure functions, tested with fake data)

def clip(text, limit):
    text = text or ""
    return text if len(text) <= limit else text[: limit - 1] + "…"


def duration(seconds):
    seconds = int(round(seconds or 0))
    return f"{seconds // 60}m{seconds % 60:02d}s" if seconds >= 60 else f"{seconds}s"


def overall_status(needs, results):
    states = [job.get("result") for job in needs.values()] + [r.get("status") for r in results]
    if any(s == "failure" for s in states):
        return "failure"
    if any(s == "cancelled" for s in states):
        return "cancelled"
    return "success"


def results_value(results, limit=1024):
    """One line per service, every service always listed: failed test names are added only while they fit (fewest
    names first), so a long list never pushes a service out of the field or cuts it mid-line."""
    for per_service in (3, 2, 1, 0):
        value = "\n".join(result_line(r, per_service) for r in results)
        if len(value) <= limit:
            return value
    kept = []
    for line in value.split("\n"):
        if len("\n".join(kept + [line, "… (xem log)"])) > limit:
            break
        kept.append(line)
    return "\n".join(kept + ["… (xem log)"])


def result_line(r, max_tests=3):
    icon = ICONS.get(r.get("status"), "❔")
    name = r.get("name", "?")
    if r.get("status") == "skipped":
        return f"{icon} {name}: bỏ qua"
    parts = []
    if r.get("has_reports"):
        tests, bad = r.get("tests", 0), r.get("failures", 0) + r.get("errors", 0)
        parts.append(f"{bad}/{tests} test lỗi" if bad else f"{tests} test")
        parts.append(duration(r.get("time")))
    elif r.get("outcome") == "failure":
        parts.append("lỗi khi build/test (xem log)")
    if r.get("image") == "failure":
        parts.append("build image lỗi")
    line = f"{icon} **{name}**" + (f": {', '.join(parts)}" if parts else "")
    if r.get("failed_tests") and max_tests > 0:
        shown = r["failed_tests"][:max_tests]
        more = len(r["failed_tests"]) - len(shown)
        line += "\n   └ " + ", ".join(f"`{clip(t, 70)}`" for t in shown) + (f" +{more}" if more > 0 else "")
    return line


def area_of(path, prefix):
    if prefix and path.startswith(prefix):
        path = path[len(prefix):]
    parts = path.split("/")
    if len(parts) == 1:
        return "(gốc repo)"
    if parts[0] == "src" and len(parts) > 2:
        return "/".join(parts[:2])
    return parts[0]


def changed_areas(files, prefix):
    counts = {}
    for f in files:
        area = area_of(f.get("filename", ""), prefix)
        counts[area] = counts.get(area, 0) + 1
    ordered = sorted(counts.items(), key=lambda kv: (-kv[1], kv[0]))
    return ", ".join(f"`{area}` ({n})" for area, n in ordered)


def new_migrations(files):
    return [f["filename"] for f in files
            if f.get("status") == "added" and "/db/migration/" in f.get("filename", "")]


def add_field(embed, name, value, inline=False):
    if value:
        embed.setdefault("fields", []).append({"name": clip(name, 256), "value": clip(value, 1024), "inline": inline})


def run_url():
    return f"{env('GITHUB_SERVER_URL', 'https://github.com')}/{env('GITHUB_REPOSITORY')}/actions/runs/{env('GITHUB_RUN_ID')}"


def add_smoke_field(embed, smoke, skipped_reason):
    if smoke:
        add_field(embed, "Smoke test", f"{ICONS.get(smoke.get('status'), '❔')} "
                  + {"success": "hệ thống khởi động và trả lời API đúng",
                     "failure": "lỗi, xem log và artifact `smoke-logs`",
                     "skipped": skipped_reason}.get(smoke.get("status"), smoke.get("status", "")))


def pr_embed(pr, files, commits, results, needs, prefix=""):
    status = overall_status(needs, results)
    smoke = next((r for r in results if r.get("name") == "smoke"), None)
    results = [r for r in results if r.get("name") != "smoke"]
    word = {"success": "CI PASSED", "failure": "CI FAILED", "cancelled": "CI CANCELLED"}[status]
    draft = " (draft)" if pr.get("draft") else ""
    embed = {
        "title": clip(f"{ICONS[status]} {word} · PR #{pr.get('number')}{draft}: {pr.get('title', '')}", 256),
        "url": pr.get("html_url"),
        "color": {"success": GREEN, "failure": RED}.get(status, GREY),
        "description": clip(
            f"**{(pr.get('user') or {}).get('login', '?')}** · `{pr['head']['ref']}` → `{pr['base']['ref']}`\n"
            f"{pr.get('commits', len(commits))} commit · +{pr.get('additions', 0)} −{pr.get('deletions', 0)}"
            f" · {pr.get('changed_files', len(files))} file\n[Xem log CI]({run_url()})", 4096),
        "footer": {"text": f"{env('GITHUB_REPOSITORY')} · run {env('GITHUB_RUN_ID')}"},
    }
    add_field(embed, "Phần bị sửa", changed_areas(files, prefix))
    if results:
        add_field(embed, "Kết quả", results_value(results))
    else:
        add_field(embed, "Kết quả", "Không có phần nào cần test (chỉ sửa tài liệu hoặc file ngoài các service).")
    # No smoke result: the PR touches nothing that can stop the stack from starting (ci.yml changes.smoke).
    add_smoke_field(embed, smoke, "không chạy")
    migrations = new_migrations(files)
    if migrations:
        add_field(embed, "⚠️ Migration mới (không tự hoàn tác khi rollback)",
                  "\n".join(f"`{clip(m, 120)}`" for m in migrations))
    if commits:
        add_field(embed, f"Commit ({len(commits)})", commits_table(commits, pr.get("html_url")))
    return embed


def commits_table(commits, pr_url=None, last=8, width=48, author_width=12):
    """The PR's last commits as a fixed-width table in a code block: Discord embeds render no Markdown tables.
    A code block in an embed field wraps past about 50 characters on desktop, so a row is kept within `width`, and the
    message goes last: on a narrower screen only its tail wraps, the ID and author columns stay aligned."""
    def cell(text):
        # A backtick in a commit message would close the code block early.
        return (text or "").replace("`", "'").replace("\n", " ").strip()

    rows = []
    for c in commits[-last:]:
        info = c.get("commit") or {}
        message = (info.get("message") or "").splitlines()
        author = (c.get("author") or {}).get("login") or (info.get("author") or {}).get("name") or "?"
        rows.append(((c.get("sha") or "")[:7], cell(message[0] if message else ""), cell(author)))
    head = ("ID", "Commit message", "Người commit")
    aw = min(max(len(head[2]), *(len(r[2]) for r in rows)), author_width)
    mw = min(max(len(head[1]), *(len(r[1]) for r in rows)), width - 7 - 2 - aw - 2)

    def line(sha, message, author):
        return f"{sha:<7}  {clip(author, aw):<{aw}}  {clip(message, mw)}".rstrip()

    lines = [line(head[0], head[1], head[2]), f"{'─' * 7}  {'─' * aw}  {'─' * mw}"] + [line(*r) for r in rows]
    out = "```\n" + "\n".join(lines) + "\n```"
    if len(commits) > last:
        out = f"… và {len(commits) - last} commit trước đó\n" + out
    if pr_url:
        out += f"\n[Xem tất cả commit]({pr_url}/commits)"
    return out


def build_embed(commit, results, needs):
    status = overall_status(needs, results)
    sha = env("GITHUB_SHA")[:7]
    word = {"success": "BUILD OK", "failure": "BUILD FAILED", "cancelled": "BUILD CANCELLED"}[status]
    images = [r for r in results if r.get("name") != "smoke"]
    smoke = next((r for r in results if r.get("name") == "smoke"), None)
    message = ((commit or {}).get("commit") or {}).get("message", "")
    author = ((commit or {}).get("author") or {}).get("login") or (((commit or {}).get("commit") or {}).get("author") or {}).get("name", "?")
    embed = {
        "title": clip(f"{ICONS[status]} {word} · {env('GITHUB_REF_NAME')} @ {sha}", 256),
        "url": run_url(),
        "color": {"success": GREEN, "failure": RED}.get(status, GREY),
        "description": clip(f"**{author}**: {message.splitlines()[0] if message else ''}\n[Xem log]({run_url()})", 4096),
        "footer": {"text": f"{env('GITHUB_REPOSITORY')} · run {env('GITHUB_RUN_ID')}"},
    }
    ok = sum(1 for r in images if r.get("status") == "success")
    if images:
        failed = [r["name"] for r in images if r.get("status") != "success"]
        add_field(embed, f"Image ({ok}/{len(images)})",
                  "Tất cả đã đẩy lên GHCR" if not failed else "Lỗi: " + ", ".join(f"`{n}`" for n in failed))
    add_smoke_field(embed, smoke, "không chạy (build lỗi)")
    if status == "success":
        add_field(embed, "Deploy lên AWS (cần duyệt)", f"Gõ `/promote commit:{sha}` để xem kế hoạch, rồi `/confirm` để deploy.")
    return embed


def deploy_embed(commit, result, needs):
    """result: deploy/ecs-deploy.py's results/deploy.json; None when the job stopped before the script ran."""
    result = result or {}
    status = overall_status(needs, [result] if result else [])
    plan, undo = env("IS_PLAN") == "true", env("IS_ROLLBACK") == "true"
    word = ("ROLLBACK " if undo else "DEPLOY ") + ("PLAN " if plan else "")
    word += {"success": "READY" if plan else "OK", "failure": "FAILED", "cancelled": "CANCELLED"}[status]
    number = env("GITHUB_RUN_NUMBER")
    release = result.get("release") or env("RELEASE")
    message = (((commit or {}).get("commit") or {}).get("message") or "").splitlines()
    embed = {
        "title": clip(f"{'📋' if plan and status == 'success' else ICONS[status]} {word} #{number} · AWS"
                      + ("" if undo else f" @ {release[:7] or '?'}"), 256),
        "url": run_url(),
        "color": {"success": GREEN, "failure": RED}.get(status, GREY),
        "description": clip(f"{message[0] if message else ''}\nYêu cầu bởi **{env('REQUESTED_BY', '?').split('(')[0]}** · "
                            f"[Xem log]({run_url()})", 4096),
        "footer": {"text": f"{env('GITHUB_REPOSITORY')} · run {env('GITHUB_RUN_ID')}"},
    }
    changes = result.get("changes") or []
    if changes:
        add_field(embed, f"Service ({len(changes)})", "\n".join(f"`{c}`" for c in changes))
    add_field(embed, "Ghi chú", result.get("note"))
    if result.get("migrations"):
        add_field(embed, "⚠️ Migration mới (không tự hoàn tác khi rollback)",
                  "\n".join(f"`{clip(m, 120)}`" for m in result["migrations"]))
    if result.get("config_changed"):
        add_field(embed, "⚠️ Cấu hình Terraform đã đổi (CD không áp dụng)",
                  "\n".join(f"`{clip(f, 120)}`" for f in result["config_changed"])
                  + "\nService cần biến môi trường mới sẽ lỗi nếu chưa `terraform apply`.")
    if plan and status == "success" and result.get("blocked"):
        add_field(embed, "Chưa deploy được", "Có migration mới. Kiểm tra migration rồi gõ lại `/promote` với `migrations:True`, "
                  "hoặc chỉ chọn service không có migration.")
    elif plan and status == "success" and changes:
        add_field(embed, "Chờ duyệt", f"`/confirm plan:{number}` để {'rollback' if undo else 'deploy'} · `/cancel plan:{number}` để bỏ")
    if status != "success":
        add_field(embed, "Lỗi", result.get("error") or "Dừng trước khi deploy (không được duyệt, hoặc lỗi chuẩn bị): xem log.")
    if result.get("rollback") == "done":
        add_field(embed, "Rollback", "✅ các service đã về bản trước")
    elif result.get("rollback") == "failed":
        add_field(embed, "Rollback", "❌ cần xử lý tay: " + ", ".join(f"`{s}`" for s in result.get("rollback_failed", [])))
    return embed


# ---------------------------------------------------------------------------------------------------------------------
# Output

def send(embed):
    payload = {"username": "CI/CD", "embeds": [embed], "allowed_mentions": {"parse": []}}
    webhook = env("DISCORD_WEBHOOK_URL")
    if env("DRY_RUN") == "1" or not webhook:
        if not webhook:
            print("DISCORD_WEBHOOK_URL is empty: message not sent.", file=sys.stderr)
        print(json.dumps(payload, ensure_ascii=False, indent=2))
        return
    data = json.dumps(payload).encode("utf-8")
    for attempt in range(3):
        req = urllib.request.Request(webhook, data=data, method="POST",
                                     headers={"Content-Type": "application/json", "User-Agent": "ci-notify"})
        try:
            with urllib.request.urlopen(req, timeout=20):
                print("Sent to Discord.")
                return
        except urllib.error.HTTPError as err:
            if err.code == 429 and attempt < 2:
                time.sleep(float(err.headers.get("Retry-After", "2")))
                continue
            print(f"Discord answered {err.code}: {err.read()[:300]!r}", file=sys.stderr)
            return
        except urllib.error.URLError as err:
            print(f"Discord unreachable: {err}", file=sys.stderr)
            return


def main():
    mode = sys.argv[1] if len(sys.argv) > 1 else "pr"
    results, needs = load_results(), load_needs()
    repo = env("GITHUB_REPOSITORY")
    if mode == "pr":
        number = env("PR_NUMBER")
        try:
            pr = github_get(f"/repos/{repo}/pulls/{number}")
            files = github_get_all(f"/repos/{repo}/pulls/{number}/files")
            commits = github_get_all(f"/repos/{repo}/pulls/{number}/commits")
        except (urllib.error.URLError, ValueError) as err:
            print(f"Could not read PR #{number}: {err}", file=sys.stderr)
            pr = {"number": number, "title": "", "head": {"ref": "?"}, "base": {"ref": "?"}}
            files, commits = [], []
        send(pr_embed(pr, files, commits, results, needs, env("AREA_PREFIX")))
    elif mode == "deploy":
        try:
            commit = github_get(f"/repos/{repo}/commits/{env('RELEASE')}") if env("RELEASE") else None
        except (urllib.error.URLError, ValueError):
            commit = None
        send(deploy_embed(commit, next((r for r in results if r.get("name") == "deploy"), None), needs))
    else:
        try:
            commit = github_get(f"/repos/{repo}/commits/{env('GITHUB_SHA')}")
        except (urllib.error.URLError, ValueError):
            commit = None
        send(build_embed(commit, results, needs))


if __name__ == "__main__":
    main()
