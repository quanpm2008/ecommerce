// The Worker against a fake GitHub and Discord. Run: node --test (in this folder)
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { afterEach, test } from "node:test";
import worker, { run } from "./worker.js";

const SHA = "a".repeat(40);
const ROLE = "900";
const env = { GITHUB_REPO: "o/r", GITHUB_TOKEN: "t", RELEASE_MANAGER_ROLE_ID: ROLE, PLAN_TTL_MINUTES: "60",
  REQUIRE_SECOND_APPROVER: "false", API_ORIGIN: "https://api.test" };
const realFetch = globalThis.fetch;
afterEach(() => { globalThis.fetch = realFetch; });

const deployRun = (number, title, extra = {}) => ({ id: number * 10, run_number: number, display_title: title, status: "completed",
  conclusion: "success", updated_at: new Date().toISOString(), ...extra });
const plan = (number, extra) => deployRun(number, `Plan ${SHA} by=an(1) services=changed migrations=false`, extra);
const real = (number, extra) => deployRun(number, `Deploy ${SHA} by=an(1) services=changed migrations=false`, extra);

const build = (extra = {}) => ({ head_sha: SHA, head_branch: "main", status: "completed", conclusion: "success",
  html_url: "https://github.test/run", ...extra });

function fakeGithub({ runs = [], built = [build()] } = {}) {
  const calls = [];
  globalThis.fetch = async (url, options = {}) => {
    const { pathname, hostname, searchParams } = new URL(url);
    const method = options.method ?? "GET";
    if (method !== "GET") calls.push({ method, path: pathname.replace("/repos/o/r", ""), body: options.body && JSON.parse(options.body) });
    if (method !== "GET") return new Response(null, { status: 204 });
    if (hostname === "api.test") return new Response("{}");
    if (pathname.endsWith("/deploy.yml/runs")) return Response.json({ workflow_runs: runs });
    if (pathname.endsWith("/build.yml/runs")) {
      // GitHub's status filter with a stuck index: it finds nothing, whatever has passed.
      if (searchParams.has("status")) return Response.json({ workflow_runs: [] });
      const sha = searchParams.get("head_sha");
      return Response.json({ workflow_runs: built.filter((b) => !sha || b.head_sha === sha) });
    }
    if (pathname.includes("/commits/")) return Response.json({ sha: SHA });
    throw new Error(`unexpected ${url}`);
  };
  return calls;
}

function command(name, options = {}, { roles = [ROLE], id = "2" } = {}) {
  return { type: 2, application_id: "app", token: "tok", member: { roles, user: { id, username: "binh" } },
    data: { name, options: Object.entries(options).map(([key, value]) => ({ name: key, value })) } };
}

test("only the role may use a command that can lead to a deploy", async () => {
  const calls = fakeGithub({ runs: [plan(5)] });
  for (const [name, options] of [["promote", {}], ["rollback", {}], ["confirm", { plan: 5 }], ["cancel", { plan: 5 }]]) {
    await assert.rejects(run(command(name, options, { roles: ["1"] }), env), /Release Manager/);
    await assert.rejects(run(command(name, options), { ...env, RELEASE_MANAGER_ROLE_ID: "" }), /Release Manager/);
  }
  assert.deepEqual(calls, []);
});

test("/promote only starts a dry run", async () => {
  const calls = fakeGithub();
  await run(command("promote", { services: "identity-service, assistant-service", migrations: true }), env);
  assert.equal(calls.length, 1);
  assert.equal(calls[0].path, "/actions/workflows/deploy.yml/dispatches");
  assert.deepEqual(calls[0].body, { ref: "main", inputs: { dry_run: "true", commit: SHA, services: "identity-service,assistant-service",
    allow_migrations: "true", requested_by: "binh(2)" } });
});

test("/promote refuses a commit without a good build, an unknown service, or a running deploy", async () => {
  let calls;
  for (const [built, message] of [
    [[], /chưa được build/],
    [[build({ head_branch: "other" })], /chưa được build/],
    [[build({ status: "in_progress", conclusion: null })], /đang build/],
    [[build({ conclusion: "failure" })], /không đạt \(failure\)/],
  ]) {
    calls = fakeGithub({ built });
    await assert.rejects(run(command("promote", { commit: "aaaaaaa" }), env), message);
    assert.deepEqual(calls, []);
  }
  await assert.rejects(run(command("promote", { commit: "main; x" }), env), /mã commit/);
  await assert.rejects(run(command("promote", { services: "carts" }), env), /carts/);
  assert.deepEqual(calls, []);
  calls = fakeGithub({ runs: [real(6, { status: "in_progress", conclusion: null })] });
  await assert.rejects(run(command("promote"), env), /#6 đang chạy/);
  assert.deepEqual(calls, []);
});

test("/promote reads each build's own result, and takes the newest good one by default", async () => {
  let calls = fakeGithub();
  await run(command("promote", { commit: "aaaaaaa" }), env);
  assert.equal(calls[0].body.inputs.commit, SHA);
  calls = fakeGithub({ built: [build({ head_sha: "c".repeat(40), conclusion: "failure" }), build(), build({ head_sha: "b".repeat(40) })] });
  await run(command("promote"), env);
  assert.equal(calls[0].body.inputs.commit, SHA);
});

test("/confirm deploys exactly what the plan showed", async () => {
  const calls = fakeGithub({ runs: [
    deployRun(5, `Plan ${"b".repeat(40)} by=an(1) services=cart-service,order-service migrations=true`), real(4)] });
  await run(command("confirm", { plan: 5 }), env);
  assert.deepEqual(calls[0].body.inputs, { dry_run: "false", rollback: "false", commit: "b".repeat(40),
    services: "cart-service,order-service", allow_migrations: "true", requested_by: "binh(2)" });
});

test("/confirm refuses a plan that is missing, unfinished, failed, old or outdated", async () => {
  const cases = [
    [[], /Không có kế hoạch/],
    [[real(5)], /Không có kế hoạch/],
    [[deployRun(5, `Plan ${SHA} by=an(1) services=cart-serv`)], /Không có kế hoạch/],
    [[plan(5, { status: "in_progress", conclusion: null })], /chưa chạy xong/],
    [[plan(5, { conclusion: "failure" })], /lỗi hoặc đã huỷ/],
    [[plan(5, { updated_at: new Date(Date.now() - 61 * 60_000).toISOString() })], /quá 60 phút/],
    [[real(6), plan(5)], /#6 sau kế hoạch/],
    [[deployRun(6, "some other name"), plan(5)], /#6 sau kế hoạch/],
  ];
  for (const [runs, message] of cases) {
    const calls = fakeGithub({ runs });
    await assert.rejects(run(command("confirm", { plan: 5 }), env), message);
    assert.deepEqual(calls, []);
  }
});

test("a second approver, when required, is someone else", async () => {
  const strict = { ...env, REQUIRE_SECOND_APPROVER: "true" };
  const calls = fakeGithub({ runs: [plan(5)] });
  await assert.rejects(run(command("confirm", { plan: 5 }, { id: "1" }), strict), /phải khác/);
  assert.deepEqual(calls, []);
  await run(command("confirm", { plan: 5 }, { id: "11" }), strict);
  assert.equal(calls.length, 1);
});

test("/rollback also goes through a plan and /confirm", async () => {
  let calls = fakeGithub();
  await run(command("rollback"), env);
  assert.equal(calls[0].body.inputs.dry_run, "true");
  assert.equal(calls[0].body.inputs.rollback, "true");
  calls = fakeGithub({ runs: [deployRun(7, "Plan rollback by=an(1) services=changed migrations=false")] });
  await run(command("confirm", { plan: 7 }), env);
  assert.equal(calls[0].body.inputs.dry_run, "false");
  assert.equal(calls[0].body.inputs.rollback, "true");
});

test("/cancel removes a plan and never touches a deploy", async () => {
  let calls = fakeGithub({ runs: [plan(5)] });
  await run(command("cancel", { plan: 5 }), env);
  assert.deepEqual([calls[0].method, calls[0].path], ["DELETE", "/actions/runs/50"]);
  calls = fakeGithub({ runs: [real(6, { status: "in_progress", conclusion: null })] });
  await assert.rejects(run(command("cancel", { plan: 6 }), env), /Không có kế hoạch/);
  assert.deepEqual(calls, []);
});

test("/status is open to everyone and lists what waits", async () => {
  fakeGithub({ runs: [plan(5), real(4), plan(3)] });
  const text = await run(command("status", {}, { roles: [] }), env);
  assert.match(text, /Chờ duyệt:\*\* #5 `aaaaaaa` \(changed\)$/);
  assert.match(text, /#4 /);
});

test("only requests signed by Discord are answered", async () => {
  const { publicKey, privateKey } = await crypto.subtle.generateKey("Ed25519", true, ["sign", "verify"]);
  const hex = (buffer) => Buffer.from(buffer).toString("hex");
  const signedEnv = { ...env, DISCORD_PUBLIC_KEY: hex(await crypto.subtle.exportKey("raw", publicKey)) };
  const send = async (payload, { sent = payload, headers } = {}) => {
    const signature = hex(await crypto.subtle.sign("Ed25519", privateKey, new TextEncoder().encode("123" + JSON.stringify(payload))));
    const waiting = [];
    const response = await worker.fetch(new Request("https://bot.test", { method: "POST", body: JSON.stringify(sent),
      headers: headers ?? { "X-Signature-Timestamp": "123", "X-Signature-Ed25519": signature } }), signedEnv, { waitUntil: (p) => waiting.push(p) });
    await Promise.all(waiting);
    return response;
  };
  const calls = fakeGithub();
  assert.deepEqual(await (await send({ type: 1 })).json(), { type: 1 });
  assert.equal((await send({ type: 1 }, { sent: command("promote") })).status, 401);
  assert.equal((await send({ type: 1 }, { headers: {} })).status, 401);
  assert.deepEqual(calls, []);
  assert.deepEqual(await (await send(command("promote", {}, { roles: [] }))).json(), { type: 5 });
  assert.equal(calls[0].path, "/api/v10/webhooks/app/tok/messages/@original");
  assert.match(calls[0].body.content, /Release Manager/);
});

test("the workflow has the run name and inputs the bot relies on", () => {
  const workflow = readFileSync(new URL("../../.github/workflows/deploy.yml", import.meta.url), "utf8");
  const name = /run-name: >-\n([\s\S]*?)\non:/.exec(workflow.replaceAll("\r\n", "\n"))[1].trim().split(/\n\s+/).join(" ");
  const values = ["Plan", SHA, "an(1)", "changed", "false"];
  assert.equal(name.replace(/\$\{\{.*?\}\}/g, () => values.shift()).trim(), plan(5).display_title);
  for (const input of ["commit", "services", "dry_run", "allow_migrations", "rollback", "requested_by"]) {
    assert.match(workflow, new RegExp(`^      ${input}:`, "m"));
  }
});
