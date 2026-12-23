// Discord slash commands that approve a deploy to AWS (Cloudflare Worker, no dependencies). Setup: README.md.
//
// The bot has no AWS access and stores nothing: it only starts .github/workflows/deploy.yml, and reads the state back
// from the runs of that workflow. A plan is a dry run; /confirm repeats it for real with the inputs in its name.

const GITHUB = "https://api.github.com";
const DISCORD = "https://discord.com/api/v10";
const SERVICES = ["discovery-service", "identity-service", "product-service", "cart-service", "order-service",
  "payment-service", "finance-service", "notification-service", "assistant-service", "gateway-service"];
// run-name in deploy.yml. The last field is fixed text, so a name GitHub cut short does not match at all.
const PLAN_NAME = /^(Plan|Deploy) (rollback|[0-9a-f]{40}) by=(\S+) services=([a-z, -]+) migrations=(true|false)$/;

/** An answer for the user, not a fault. */
class Refusal extends Error {}

export default {
  async fetch(request, env, ctx) {
    if (request.method !== "POST") return new Response("ecommerce deploy bot");
    const body = await request.text();
    if (!(await signedByDiscord(request, body, env.DISCORD_PUBLIC_KEY))) return new Response("bad signature", { status: 401 });
    const interaction = JSON.parse(body);
    if (interaction.type === 1) return Response.json({ type: 1 }); // Discord checking the endpoint
    // Discord wants an answer within three seconds: say "thinking" now, fill in the message when GitHub has answered.
    ctx.waitUntil(answer(interaction, env));
    return Response.json({ type: 5 });
  },
};

async function signedByDiscord(request, body, publicKey) {
  try {
    const key = await crypto.subtle.importKey("raw", fromHex(publicKey), { name: "Ed25519" }, false, ["verify"]);
    const signed = new TextEncoder().encode(request.headers.get("X-Signature-Timestamp") + body);
    return await crypto.subtle.verify("Ed25519", key, fromHex(request.headers.get("X-Signature-Ed25519")), signed);
  } catch {
    return false; // header missing or not hex
  }
}

function fromHex(text) {
  return Uint8Array.from(text.match(/../g), (byte) => parseInt(byte, 16));
}

async function answer(interaction, env) {
  let content;
  try {
    content = await run(interaction, env);
  } catch (error) {
    if (!(error instanceof Refusal)) console.error(error);
    content = error instanceof Refusal ? `⛔ ${error.message}` : "❌ Bot gặp lỗi, chưa làm gì. Xem log của Worker trên Cloudflare.";
  }
  await fetch(`${DISCORD}/webhooks/${interaction.application_id}/${interaction.token}/messages/@original`, {
    method: "PATCH",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify({ content: content.slice(0, 2000), allowed_mentions: { parse: [] } }),
  });
}

export async function run(interaction, env) {
  const command = interaction.data.name;
  const options = Object.fromEntries((interaction.data.options ?? []).map((o) => [o.name, o.value]));
  if (command === "status") return status(env);
  // The role's ID, not its name or the member's: managing who may deploy is giving or taking the role in Discord.
  if (!interaction.member?.roles?.includes(env.RELEASE_MANAGER_ROLE_ID)) {
    throw new Refusal("Bạn cần role Release Manager để dùng lệnh này.");
  }
  const { id, username } = interaction.member.user;
  const user = { id, tag: `${username.replace(/[^\w.-]/g, "")}(${id})` };
  switch (command) {
    case "promote": return promote(options, user, env);
    case "rollback": return planRollback(user, env);
    case "confirm": return confirm(options.plan, user, env);
    case "cancel": return cancel(options.plan, env);
    default: throw new Refusal("Lệnh không có.");
  }
}

// ---------------------------------------------------------------------------------------------------------------------
// Commands

async function promote({ commit, services = "changed", migrations = false }, user, env) {
  const picked = services.split(",").map((s) => s.trim()).filter(Boolean);
  const unknown = picked.filter((s) => !SERVICES.includes(s));
  if (!["changed", "all"].includes(services) && (unknown.length || !picked.length)) {
    throw new Refusal(`Không có service: ${unknown.join(", ")}. Dùng changed, all, hoặc: ${SERVICES.join(", ")}`);
  }
  refuseWhileDeploying(await deployRuns(env));
  const sha = commit ? await builtCommit(commit, env) : (await builds(env, "branch=main")).find(passed)?.head_sha;
  if (!sha) throw new Refusal("Chưa có bản build nào đạt trên main.");
  await startDeploy(env, { dry_run: true, commit: sha, services: picked.join(","), allow_migrations: migrations, requested_by: user.tag });
  return `🔎 Đang lập kế hoạch deploy \`${sha.slice(0, 7)}\` (${picked.join(", ")}). Khoảng 1–2 phút nữa kế hoạch hiện trong kênh CI/CD, `
    + "kèm lệnh `/confirm`. Chưa có gì thay đổi trên AWS.";
}

async function planRollback(user, env) {
  refuseWhileDeploying(await deployRuns(env));
  await startDeploy(env, { dry_run: true, rollback: true, services: "changed", allow_migrations: false, requested_by: user.tag });
  return "🔎 Đang lập kế hoạch rollback lần deploy gần nhất. Kế hoạch sẽ hiện trong kênh CI/CD, kèm lệnh `/confirm`. Chưa có gì thay đổi trên AWS.";
}

async function confirm(number, user, env) {
  const runs = await deployRuns(env);
  refuseWhileDeploying(runs);
  const plan = findPlan(runs, number);
  if (plan.status !== "completed") throw new Refusal(`Kế hoạch #${number} chưa chạy xong, chờ tin kế hoạch rồi duyệt.`);
  if (plan.conclusion !== "success") throw new Refusal(`Kế hoạch #${number} bị lỗi hoặc đã huỷ, không duyệt được.`);
  // What a plan shows is only true until something else is deployed.
  const later = runs.find((r) => r.kind !== "Plan" && r.number > number);
  if (later) throw new Refusal(`Đã có lần deploy #${later.number} sau kế hoạch #${number}. Lập kế hoạch mới.`);
  if (Date.now() - Date.parse(plan.updated) > env.PLAN_TTL_MINUTES * 60_000) {
    throw new Refusal(`Kế hoạch #${number} đã quá ${env.PLAN_TTL_MINUTES} phút. Lập kế hoạch mới.`);
  }
  if (env.REQUIRE_SECOND_APPROVER === "true" && plan.by.endsWith(`(${user.id})`)) {
    throw new Refusal("Người duyệt phải khác người lập kế hoạch.");
  }
  const rollback = plan.target === "rollback";
  await startDeploy(env, { dry_run: false, rollback, commit: rollback ? "" : plan.target, services: plan.services,
    allow_migrations: plan.migrations, requested_by: user.tag });
  return `🚀 Đã duyệt kế hoạch #${number}: ${rollback ? "rollback" : `deploy \`${plan.target.slice(0, 7)}\` (${plan.services})`}. `
    + "Kết quả sẽ báo trong kênh CI/CD.";
}

async function cancel(number, env) {
  const plan = findPlan(await deployRuns(env), number);
  // Nothing to undo: a plan changes nothing. Its run is removed (or stopped), so /confirm no longer finds a good one.
  if (plan.status === "completed") await github(env, `/actions/runs/${plan.id}`, "DELETE");
  else await github(env, `/actions/runs/${plan.id}/cancel`, "POST");
  return `🗑️ Đã bỏ kế hoạch #${number}.`;
}

async function status(env) {
  const [runs, [build], api] = await Promise.all([deployRuns(env), builds(env, "branch=main"), apiAnswers(env)]);
  const last = runs.find((r) => r.kind !== "Plan");
  const waiting = runs.filter((r) => r.kind === "Plan" && r.conclusion === "success" && r.number > (last?.number ?? 0)
    && Date.now() - Date.parse(r.updated) <= env.PLAN_TTL_MINUTES * 60_000);
  const what = (r) => (r.target === "rollback" ? "rollback" : `\`${r.target.slice(0, 7)}\` (${r.services})`);
  return [
    `**AWS:** ${api ? "✅ API đang trả lời" : "❌ API không trả lời (hệ thống tắt hoặc lỗi)"}`,
    `**Build mới nhất trên main:** ${build ? `\`${build.head_sha.slice(0, 7)}\`, ${build.conclusion ?? "đang chạy"}` : "chưa có"}`,
    `**Lần deploy gần nhất:** ${last ? `#${last.number} ${what(last)}, ${last.conclusion ?? "đang chạy"}, bởi ${last.by.split("(")[0]}` : "chưa có"}`,
    `**Chờ duyệt:** ${waiting.map((r) => `#${r.number} ${what(r)}`).join(", ") || "không có"}`,
  ].join("\n");
}

function findPlan(runs, number) {
  const plan = runs.find((r) => r.kind === "Plan" && r.number === number);
  if (!plan) throw new Refusal(`Không có kế hoạch #${number} (đã bỏ, đã cũ, hoặc sai số).`);
  return plan;
}

function refuseWhileDeploying(runs) {
  const active = runs.find((r) => r.kind !== "Plan" && r.status !== "completed");
  if (active) throw new Refusal(`Lần deploy #${active.number} đang chạy, chờ nó xong đã.`);
}

// ---------------------------------------------------------------------------------------------------------------------
// GitHub

async function github(env, path, method = "GET", body) {
  const response = await fetch(`${GITHUB}/repos/${env.GITHUB_REPO}${path}`, {
    method,
    headers: { Accept: "application/vnd.github+json", Authorization: `Bearer ${env.GITHUB_TOKEN}`,
      "X-GitHub-Api-Version": "2022-11-28", "User-Agent": "deploy-bot" },
    body: body && JSON.stringify(body),
  });
  if (response.status === 404 || response.status === 422) return null;
  if (!response.ok) throw new Refusal(`GitHub trả lời ${response.status} cho ${method} ${path.split("?")[0]}. Kiểm tra GITHUB_TOKEN của bot.`);
  const text = await response.text();
  return text ? JSON.parse(text) : {};
}

/** Newest first. A run whose name does not parse counts as a deploy, so it blocks rather than being missed. */
async function deployRuns(env) {
  const page = await github(env, "/actions/workflows/deploy.yml/runs?branch=main&event=workflow_dispatch&per_page=100");
  return (page?.workflow_runs ?? []).map((r) => {
    const [, kind = "?", target = "?", by = "?", services = "?", migrations] = PLAN_NAME.exec(r.display_title) ?? [];
    return { id: r.id, number: r.run_number, status: r.status, conclusion: r.conclusion, updated: r.updated_at,
      kind, target, by, services, migrations: migrations === "true" };
  });
}

/** Newest first. Never ask GitHub to filter by status: that index can stay stuck, and on 2026-12-23 it still left out a
 *  run 20 minutes after it had passed. Read the conclusion of each run instead. */
async function builds(env, query) {
  return (await github(env, `/actions/workflows/build.yml/runs?per_page=50&${query}`))?.workflow_runs ?? [];
}

const passed = (build) => build.status === "completed" && build.conclusion === "success";

async function builtCommit(commit, env) {
  if (!/^[0-9a-f]{7,40}$/.test(commit)) throw new Refusal("`commit` phải là mã commit, ví dụ `fb7c6f7`.");
  const sha = (await github(env, `/commits/${commit}`))?.sha;
  if (!sha) throw new Refusal(`Không có commit \`${commit}\`.`);
  const found = (await builds(env, `head_sha=${sha}`)).filter((b) => b.head_branch === "main");
  if (found.some(passed)) return sha;
  if (!found.length) throw new Refusal(`Commit \`${commit}\` chưa được build trên main.`);
  const running = found.find((b) => b.status !== "completed");
  if (running) throw new Refusal(`Commit \`${commit}\` đang build, chờ tin BUILD OK: ${running.html_url}`);
  throw new Refusal(`Commit \`${commit}\` build không đạt (${found[0].conclusion}): ${found[0].html_url}`);
}

async function startDeploy(env, inputs) {
  const text = Object.fromEntries(Object.entries(inputs).map(([k, v]) => [k, String(v)]));
  const started = await github(env, "/actions/workflows/deploy.yml/dispatches", "POST", { ref: "main", inputs: text });
  if (!started) throw new Refusal("GitHub không nhận lệnh: deploy.yml trên main chưa có, hoặc khác phiên bản với bot.");
}

async function apiAnswers(env) {
  try {
    return (await fetch(`${env.API_ORIGIN}/api/v1/categories`, { signal: AbortSignal.timeout(10_000) })).ok;
  } catch {
    return false;
  }
}
