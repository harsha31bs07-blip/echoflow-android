import { test } from "node:test";
import assert from "node:assert/strict";
import { signInstallToken, verifyInstallToken } from "../src/install-tokens.js";
import { createWorker } from "../src/worker.js";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";
import { hashInstall } from "../src/quotas.js";
import { quotaNamespace, seedQuota } from "../test-support/quota-storage.js";

const secret = "ab".repeat(32); // synthetic, never a deployed credential
const now = Math.floor(Date.now() / 1000);
const claims = (id = "beta-01", changes = {}) => ({ v: 1, aud: "echoflow-ai-beta", id, iat: now, exp: now + 3600, ...changes });
const body = { command: "order pizza", lessons: [{ lesson_id: "pizza", name: "Order pizza", params: [] }], safety: { screen: "SAFE" } };
const headers = { "content-type": "application/json", "x-echoflow-client": "1" };
const request = (token, endpoint = "match", payload = body) => new Request(`https://echoflow-ai.example.workers.dev/${endpoint}`, {
  method: "POST", headers: { ...headers, ...(token ? { "x-echoflow-install-token": token } : {}) }, body: JSON.stringify(payload),
});
function bindings(changes = {}) {
  return { AI_PROVIDER: "claude", AI_ENABLED: "true", ANTHROPIC_API_KEY: "not-real", INSTALL_TOKEN_SIGNING_KEY: secret,
    PER_INSTALL_PER_DAY: "2", PER_DAY: "900",
    QUOTAS: quotaNamespace(),
    ...changes };
}
function fakeWorker() {
  let calls = 0;
  const client = { messages: { async create() { calls++; return { stop_reason: "end_turn", content: [{ type: "text", text: '{"lesson_id":"pizza","params":{},"confidence":0.75}' }] }; } },
    beta: { messages: { async create() { calls++; return { stop_reason: "end_turn", content: [{ type: "text", text: '{"ok":true}' }] }; } } } };
  return { worker: createWorker(() => client), count: () => calls };
}

test("six identities sign and verify; invalid claims, signatures, expiry and rotation reject", async () => {
  for (let i = 1; i <= 6; i++) {
    const c = claims(`beta-0${i}`);
    assert.deepEqual(await verifyInstallToken(await signInstallToken(c, secret, now), secret, now), c);
  }
  const token = await signInstallToken(claims(), secret, now);
  for (const invalid of [undefined, "", "garbage", token + "=", "a".repeat(2049),
    token.replace(/^./, token[0] === "A" ? "B" : "A"), token.slice(0, -8) + "AAAAAAAA"]) {
    await assert.rejects(() => verifyInstallToken(invalid, secret, now), { status: 401 });
  }
  await assert.rejects(() => verifyInstallToken(token, "cd".repeat(32), now), { status: 401 });
  await assert.rejects(() => verifyInstallToken(token, secret, now + 3600), { status: 401 });
  for (const changes of [{ id: "beta-07" }, { id: ["beta-01"] }, { aud: "another-worker" }, { v: 2 }, { extra: "private" },
    { iat: now + 61 }, { exp: now }, { exp: now + 31 * 86400 }, { exp: "tomorrow" }]) {
    await assert.rejects(() => signInstallToken(claims("beta-01", changes), secret, now));
  }
  for (const key of [undefined, "short", "x".repeat(64)]) await assert.rejects(() => verifyInstallToken(token, key, now), { status: 503 });
});

test("default 25-attempt quota uses a UTC day and rejects corrupt or broken install counters", async () => {
  const token = await signInstallToken(claims(), secret, now);
  const { worker, count } = fakeWorker();
  const env = bindings({ PER_INSTALL_PER_DAY: undefined });
  const yesterday = new Date(Date.now() - 86400000).toISOString().slice(0, 10);
  const id = await hashInstall("beta-01");
  seedQuota(env.QUOTAS, 25, { [id]: 25 }, yesterday);
  for (let i = 0; i < 25; i++) assert.equal((await worker.fetch(request(token), env)).status, 200);
  assert.equal((await worker.fetch(request(token), env)).status, 429);
  assert.equal(count(), 25);
  seedQuota(env.QUOTAS, 25, { [id]: "corrupt" });
  assert.equal((await worker.fetch(request(token), env)).status, 503);
  const broken = bindings();
  broken.QUOTAS.storage.failures.get = true;
  assert.equal((await worker.fetch(request(token), broken)).status, 503);
  broken.QUOTAS.storage.failures.get = false;
  broken.QUOTAS.storage.failures.put = true;
  assert.equal((await worker.fetch(request(token), broken)).status, 503);
  assert.equal(count(), 25);
});

test("offline issuer emits exactly six synthetic tokens, with fixed errors and no ambient environment", async () => {
  const script = fileURLToPath(new URL("../scripts/issue-beta-tokens.mjs", import.meta.url));
  const run = (args, env = { INSTALL_TOKEN_SIGNING_KEY: secret }) => spawnSync(process.execPath, [script, ...args], { env, encoding: "utf8" });
  const result = run(["--all", "7"]);
  assert.equal(result.status, 0);
  assert.equal(result.stderr, "");
  const lines = result.stdout.trim().split("\n");
  assert.equal(lines.length, 6);
  for (let i = 0; i < lines.length; i++) {
    const [id, token] = lines[i].split("\t");
    assert.equal(id, `beta-0${i + 1}`);
    const payload = await verifyInstallToken(token, secret);
    assert.equal(payload.id, id);
    assert.equal(payload.exp - payload.iat, 7 * 86400);
  }
  for (const args of [["beta-07"], ["--all", "31"], ["--all", "7", "unexpected"]]) {
    const bad = run(args);
    assert.equal(bad.status, 1);
    assert.equal(bad.stdout, "");
    assert.ok(!bad.stderr.includes(secret));
  }
  assert.equal(run(["--all"], {}).status, 1);
});

test("both paid endpoints require authentication before quota and provider work", async () => {
  const { worker, count } = fakeWorker();
  for (const endpoint of ["match", "generate"]) {
    const payload = endpoint === "match" ? body : { prompt: 'Reply with JSON only: {"ok": true}' };
    const env = bindings();
    for (const token of [undefined, "forged"]) assert.equal((await worker.fetch(request(token, endpoint, payload), env)).status, 401);
    assert.equal(env.QUOTAS.calls, 0);
    const token = await signInstallToken(claims(), secret, now);
    assert.equal((await worker.fetch(request(token, endpoint, payload), env)).status, 200);
    assert.equal((await worker.fetch(request(token, endpoint, payload), bindings({ INSTALL_TOKEN_SIGNING_KEY: undefined }))).status, 503);
    assert.equal((await worker.fetch(request(token, endpoint, payload), bindings({ AI_ENABLED: "false" }))).status, 503);
  }
  assert.equal(count(), 2);
});

test("per-install quota is shared across endpoints and renewed tokens, separate across installs", async () => {
  const { worker, count } = fakeWorker();
  const env = bindings();
  const token = await signInstallToken(claims(), secret, now);
  assert.equal((await worker.fetch(request(token), env)).status, 200);
  const renewed = await signInstallToken(claims("beta-01", { exp: now + 7200 }), secret, now);
  assert.equal((await worker.fetch(request(renewed, "generate", { prompt: 'Reply with JSON only: {"ok": true}' }), env)).status, 200);
  assert.equal((await worker.fetch(request(token), env)).status, 429);
  assert.equal((await worker.fetch(request(await signInstallToken(claims("beta-02"), secret, now)), env)).status, 200);
  assert.equal(count(), 3);
  assert.equal(env.QUOTAS.storage.store.get("daily").total, 3);
  assert.ok(!JSON.stringify([...env.QUOTAS.storage.store]).includes("beta-"));
  assert.ok(!JSON.stringify([...env.QUOTAS.storage.store]).includes(token));
});

test("global backstop and invalid quota config fail closed; failures still consume attempts", async () => {
  const token = await signInstallToken(claims(), secret, now);
  const { worker, count } = fakeWorker();
  const env = bindings({ PER_DAY: "1" });
  assert.equal((await worker.fetch(request(token), env)).status, 200);
  assert.equal((await worker.fetch(request(await signInstallToken(claims("beta-02"), secret, now)), env)).status, 429);
  for (const value of ["0", "-1", "2junk", "1.5"]) assert.equal((await worker.fetch(request(token), bindings({ PER_INSTALL_PER_DAY: value }))).status, 503);
  assert.equal(count(), 1);
  const failed = createWorker(() => { throw new Error("private provider data"); });
  const failureEnv = bindings({ PER_INSTALL_PER_DAY: "1" });
  assert.equal((await failed.fetch(request(token), failureEnv)).status, 503);
  assert.equal((await failed.fetch(request(token), failureEnv)).status, 429);
});

test("safety rejects before authentication, and local mocks never inspect signing secrets", async () => {
  const { worker, count } = fakeWorker();
  const env = bindings();
  assert.equal((await worker.fetch(request(undefined, "match", { ...body, safety: { screen: "PAYMENT" } }), env)).status, 403);
  assert.equal(env.QUOTAS.calls, 0);
  const mock = bindings({ MOCK_MODE: "true", AI_ENABLED: "false" });
  Object.defineProperty(mock, "INSTALL_TOKEN_SIGNING_KEY", { get() { assert.fail("Mocks cannot read signing secrets"); } });
  const local = new Request("http://127.0.0.1:8787/match", { method: "POST", headers, body: JSON.stringify(body) });
  assert.equal((await worker.fetch(local, mock)).status, 200);
  assert.equal((await worker.fetch(request(undefined), mock)).status, 403);
  assert.equal(count(), 0);
});

test("parallel matching and recovery attempts cannot exceed one install's daily cap", async () => {
  const { worker, count } = fakeWorker();
  const env = bindings({ PER_INSTALL_PER_DAY: "2" });
  const token = await signInstallToken(claims(), secret, now);
  const responses = await Promise.all(Array.from({ length: 40 }, (_, i) => worker.fetch(
    i % 2 ? request(token) : request(token, "generate", { prompt: 'Reply with JSON only: {"ok": true}' }), env,
  )));
  assert.equal(responses.filter((r) => r.status === 200).length, 2);
  assert.equal(responses.filter((r) => r.status === 429).length, 38);
  assert.equal(count(), 2);
});

test("parallel attempts from all six installs cannot exceed the shared daily cap", async () => {
  const { worker, count } = fakeWorker();
  const env = bindings({ PER_INSTALL_PER_DAY: "25", PER_DAY: "7" });
  const tokens = await Promise.all(Array.from({ length: 6 }, (_, i) => signInstallToken(claims(`beta-0${i + 1}`), secret, now)));
  const responses = await Promise.all(Array.from({ length: 60 }, (_, i) => worker.fetch(request(tokens[i % 6]), env)));
  assert.equal(responses.filter((r) => r.status === 200).length, 7);
  assert.equal(responses.filter((r) => r.status === 429).length, 53);
  assert.equal(count(), 7);
});
