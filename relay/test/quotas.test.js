import { test } from "node:test";
import assert from "node:assert/strict";
import { DailyQuotas, reserveQuota, hashInstall, QUOTA_OBJECT_NAME } from "../src/quotas.js";
import { createWorker } from "../src/worker.js";
import { quotaNamespace, seedQuota, MemoryQuotaStorage } from "../test-support/quota-storage.js";
import { TEST_SIGNING_KEY, TEST_INSTALL_TOKEN } from "../test-support/install-token.js";

const reserve = (object, changes = {}) => object.fetch(new Request("https://quota.internal/reserve", {
  method: "POST", body: JSON.stringify({ globalLimit: 900, installLimit: null, installHash: null, ...changes }),
}));
const paidRequest = () => new Request("https://relay.example/match", {
  method: "POST", headers: { "content-type": "application/json", "x-echoflow-client": "1", "x-echoflow-install-token": TEST_INSTALL_TOKEN },
  body: JSON.stringify({ command: "play music", lessons: [{ lesson_id: "music", name: "Play music", params: [] }], safety: { screen: "SAFE" } }),
});
const paidEnv = (QUOTAS) => ({ QUOTAS, AI_PROVIDER: "claude", AI_ENABLED: "true", ANTHROPIC_API_KEY: "not-real", INSTALL_TOKEN_SIGNING_KEY: TEST_SIGNING_KEY });

test("coordinator charges both counts together, with independent installs and anonymous mocks", async () => {
  const env = { QUOTAS: quotaNamespace(), PER_DAY: "3", PER_INSTALL_PER_DAY: "1" };
  const one = { id: "beta-01" }, two = { id: "beta-02" };
  assert.equal(await reserveQuota(env, one), null);
  const first = structuredClone(env.QUOTAS.storage.store.get("daily"));
  assert.equal(await reserveQuota(env, one), "install");
  assert.deepEqual(env.QUOTAS.storage.store.get("daily"), first);
  assert.equal(await reserveQuota(env, two), null);
  assert.equal(await reserveQuota(env, null), null);
  const full = structuredClone(env.QUOTAS.storage.store.get("daily"));
  assert.equal(await reserveQuota(env, { id: "beta-03" }), "global");
  assert.deepEqual(env.QUOTAS.storage.store.get("daily"), full);
  assert.equal(full.total, 3);
  assert.deepEqual(full.installs, { [await hashInstall(one.id)]: 1, [await hashInstall(two.id)]: 1 });
  assert.equal(Object.keys(full.installs)[0].length, 64);
});

test("storage reads, writes and alarm failures fail closed without partial charges or logs", async (context) => {
  const log = context.mock.method(console, "log", () => {});
  const warn = context.mock.method(console, "warn", () => {});
  const error = context.mock.method(console, "error", () => {});
  for (const operation of ["get", "put", "alarm"]) {
    const namespace = quotaNamespace();
    seedQuota(namespace, 1, { [await hashInstall("beta-02")]: 1 });
    const before = structuredClone([...namespace.storage.store]);
    namespace.storage.failures[operation] = true;
    const worker = createWorker(() => assert.fail("Failed reservations must never construct a provider client."));
    const reply = await worker.fetch(paidRequest(), paidEnv(namespace));
    assert.equal(reply.status, 503);
    assert.ok(!(await reply.text()).includes("private"));
    assert.deepEqual([...namespace.storage.store], before);
    assert.equal(namespace.storage.alarm, null);
  }
  assert.equal(log.mock.callCount() + warn.mock.callCount() + error.mock.callCount(), 0);
});

test("UTC rollover resets counts; a clock moving backward cannot reset them", async (context) => {
  let time = Date.parse("2026-10-10T23:59:59.000Z");
  context.mock.method(Date, "now", () => time);
  const env = { QUOTAS: quotaNamespace(), PER_DAY: "1", PER_INSTALL_PER_DAY: "1" };
  const install = { id: "beta-01" };
  assert.equal(await reserveQuota(env, install), null);
  assert.equal(await reserveQuota(env, install), "global");
  time += 1_000;
  assert.equal(await reserveQuota(env, install), null);
  assert.equal(env.QUOTAS.storage.store.get("daily").day, "2026-10-11");
  assert.equal(env.QUOTAS.storage.store.get("daily").total, 1);
  assert.equal(env.QUOTAS.storage.alarm, time + 2 * 86400_000);
  time -= 1_000;
  await assert.rejects(() => reserveQuota(env, install), { status: 503 });
  assert.equal(env.QUOTAS.storage.store.get("daily").day, "2026-10-11");
});

test("idle retention alarm clears expired counts, but a stale alarm preserves newer counts", async (context) => {
  let time = Date.parse("2026-10-10T12:00:00.000Z");
  context.mock.method(Date, "now", () => time);
  const namespace = quotaNamespace();
  await reserve(namespace.object);
  const firstAlarm = namespace.storage.alarm;
  time += 86400_000;
  await reserve(namespace.object);
  time = firstAlarm;
  await namespace.object.alarm();
  assert.equal(namespace.storage.store.get("daily").total, 1);
  time = namespace.storage.alarm;
  await namespace.object.alarm();
  assert.equal(namespace.storage.store.size, 0);
  assert.equal(namespace.storage.alarm, null);
});

test("a new object instance retains persisted counts instead of relying on process memory", async () => {
  const storage = new MemoryQuotaStorage();
  const input = { globalLimit: 1, installLimit: 1, installHash: await hashInstall("beta-01") };
  assert.deepEqual(await (await reserve(new DailyQuotas({ storage }), input)).json(), { allowed: true });
  assert.deepEqual(await (await reserve(new DailyQuotas({ storage }), input)).json(), { allowed: false, reason: "global" });
});

test("corrupt stored counters, identities or days never reset to free quota", async () => {
  const today = new Date().toISOString().slice(0, 10), id = await hashInstall("beta-01");
  const valid = { day: today, total: 1, installs: { [id]: 1 } };
  for (const state of [null, [], {}, { ...valid, total: -1 }, { ...valid, total: 1.5 }, { ...valid, total: "1" },
    { ...valid, total: Number.MAX_SAFE_INTEGER + 1 }, { ...valid, day: "2026-02-30" }, { ...valid, day: "9999-01-01" },
    { ...valid, installs: [] }, { ...valid, installs: { private: 1 } }, { ...valid, installs: { [id]: -1 } },
    { ...valid, installs: { [id]: "1" } }, { ...valid, installs: { [id]: 2 } }, { ...valid, extra: "private" }]) {
    const namespace = quotaNamespace();
    namespace.storage.store.set("daily", state);
    const response = await reserve(namespace.object);
    assert.equal(response.status, 503);
    assert.deepEqual(namespace.storage.store.get("daily"), state);
    assert.equal(namespace.storage.alarm, null);
  }
});

test("private reservation schema is bounded and exposes no public counter endpoint", async () => {
  const namespace = quotaNamespace();
  for (const input of [{ globalLimit: 0 }, { globalLimit: 1.5 }, { globalLimit: "1" }, { installLimit: 1 },
    { installHash: "private", installLimit: 1 }, { installHash: await hashInstall("beta-01"), installLimit: 0 },
    { installHash: await hashInstall("beta-01") }, { day: "2099-01-01" }, { command: "private" }, { globalLimit: Number.MAX_SAFE_INTEGER + 1 }]) {
    assert.equal((await reserve(namespace.object, input)).status, 503);
  }
  assert.equal((await namespace.object.fetch(new Request("https://quota.internal/reserve", { method: "POST", body: "x".repeat(513) }))).status, 503);
  for (const path of ["/", "/counts", "/reserve"]) {
    assert.equal((await namespace.object.fetch(new Request(`https://quota.internal${path}`))).status, 404);
    assert.equal((await createWorker().fetch(new Request(`https://relay.example${path}`), {})).status, 404);
  }
  assert.equal(namespace.storage.store.size, 0);
});

test("coordinator keeps at most six hashed identities and rejects a seventh without charging", async () => {
  const namespace = quotaNamespace();
  for (let i = 1; i <= 6; i++) assert.equal((await reserve(namespace.object, { installHash: await hashInstall(`beta-0${i}`), installLimit: 25 })).status, 200);
  const before = structuredClone(namespace.storage.store.get("daily"));
  assert.equal((await reserve(namespace.object, { installHash: await hashInstall("seventh"), installLimit: 25 })).status, 503);
  assert.deepEqual(namespace.storage.store.get("daily"), before);
});

test("missing, unavailable or malformed coordinator responses stop provider work", async () => {
  const worker = createWorker(() => assert.fail("Unconfirmed quotas must never construct a provider client."));
  for (const response of [new Response("private", { status: 500 }), new Response("not JSON"),
    Response.json(null), Response.json({ allowed: true, extra: "private" }), Response.json({ allowed: "true" }),
    Response.json({ allowed: false, reason: "unknown" })]) {
    const namespace = { idFromName: (name) => { assert.equal(name, QUOTA_OBJECT_NAME); return name; }, get: () => ({ fetch: async () => response }) };
    const reply = await worker.fetch(paidRequest(), paidEnv(namespace));
    assert.equal(reply.status, 503);
    assert.ok(!(await reply.text()).includes("private"));
  }
  assert.equal((await worker.fetch(paidRequest(), paidEnv(undefined))).status, 503);
});

test("quota timeout aborts waiting, ignores a late admission, and never constructs a provider client", async () => {
  let finish, signal;
  const namespace = { idFromName: (name) => name, get: () => ({ fetch(_url, options) {
    signal = options.signal;
    return new Promise((resolve) => { finish = resolve; });
  } }) };
  const worker = createWorker(() => assert.fail("Late quota admission must not trigger provider work."), { quotaTimeoutMs: 25 });
  const reply = await worker.fetch(paidRequest(), paidEnv(namespace));
  assert.equal(reply.status, 503);
  assert.equal(signal.aborted, true);
  finish(Response.json({ allowed: true }));
  await new Promise((resolve) => setImmediate(resolve));
  assert.equal(reply.status, 503);
});
