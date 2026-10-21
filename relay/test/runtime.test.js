import { test } from "node:test";
import assert from "node:assert/strict";
import { fileURLToPath } from "node:url";
import { build } from "esbuild";
import { Miniflare, convertV4MiniflareOptions } from "miniflare";
import { TEST_SIGNING_KEY, TEST_INSTALL_TOKEN } from "../test-support/install-token.js";
import { QUOTA_OBJECT_NAME, hashInstall } from "../src/quotas.js";
import { mkdtemp } from "node:fs/promises";
import { join } from "node:path";
import { tmpdir } from "node:os";

test("bundled Worker runs locally with SQLite quotas/rate bindings and no outbound network", { timeout: 30_000 }, async () => {
  const bundle = await build({
    entryPoints: [fileURLToPath(new URL("../src/worker.js", import.meta.url))],
    bundle: true, format: "esm", platform: "browser", target: "es2022", write: false,
  });
  let outboundCalls = 0;
  const options = convertV4MiniflareOptions({
    modules: true,
    script: bundle.outputFiles[0].text,
    compatibilityDate: "2025-09-01",
    bindings: { MOCK_MODE: "true", AI_ENABLED: "false", PER_DAY: "4" },
    durableObjects: { QUOTAS: { className: "DailyQuotas", useSQLite: true } },
    ratelimits: { PER_NETWORK: { namespace_id: "2001", simple: { limit: 15, period: 60 } } },
    outboundService: async () => { outboundCalls++; return new Response("Outbound network is disabled.", { status: 503 }); },
  });
  const runtime = new Miniflare({ ...options, telemetry: { enabled: false }, logRequests: false });
  try {
    const body = {
      command: "order two pizzas",
      lessons: [{ lesson_id: "pizza", name: "Order pizza", params: [{ name: "qty", type: "integer" }] }],
      safety: { screen: "SAFE" },
    };
    const send = (path, payload = body, extraHeaders = {}, host = "127.0.0.1") => runtime.dispatchFetch(`http://${host}:8787${path}`, {
      method: "POST", headers: { "content-type": "application/json", "x-echoflow-client": "1", ...extraHeaders }, body: JSON.stringify(payload),
    });
    const match = await send("/match");
    assert.equal(match.status, 200);
    assert.deepEqual(await match.json(), { lesson_id: "pizza", params: { qty: "2" }, confidence: 0.75 });
    const unknown = await send("/match", { ...body, command: "check weather" });
    assert.deepEqual(await unknown.json(), { lesson_id: null, params: {}, confidence: 0 });
    assert.equal((await send("/match", body, { "x-echoflow-mock-error": "502" })).status, 502);
    assert.equal((await send("/match", { ...body, safety: { screen: "PAYMENT" } })).status, 403);
    assert.equal((await send("/match", body, {}, "echoflow-ai.example.workers.dev")).status, 403);
    const legacy = await send("/generate", { prompt: 'Reply with JSON only: {"ok": true}' });
    assert.deepEqual(await legacy.json(), { candidates: [{ content: { parts: [{ text: '{"ok":true}' }] } }] });
    assert.equal((await send("/match")).status, 429); // Four admitted attempts, no charge for rejected screens/hosts.
    assert.equal(outboundCalls, 0);
  } finally {
    await runtime.dispose();
  }
});

test("signed authentication runs in workerd and rejects before any outbound call", { timeout: 30_000 }, async () => {
  const bundle = await build({ entryPoints: [fileURLToPath(new URL("../src/worker.js", import.meta.url))],
    bundle: true, format: "esm", platform: "browser", target: "es2022", write: false });
  let outboundCalls = 0;
  const options = convertV4MiniflareOptions({ modules: true, script: bundle.outputFiles[0].text,
    compatibilityDate: "2025-09-01", durableObjects: { QUOTAS: { className: "DailyQuotas", useSQLite: true } },
    bindings: { AI_PROVIDER: "claude", AI_ENABLED: "true", MOCK_MODE: "false", PER_DAY: "1", PER_INSTALL_PER_DAY: "25",
      INSTALL_TOKEN_SIGNING_KEY: TEST_SIGNING_KEY, ANTHROPIC_API_KEY: "not-real" },
    outboundService: async () => { outboundCalls++; return new Response("No outbound calls.", { status: 503 }); },
  });
  const runtime = new Miniflare({ ...options, telemetry: { enabled: false }, logRequests: false });
  try {
    const quotas = await runtime.getDurableObjectNamespace("QUOTAS");
    const seeded = await quotas.get(quotas.idFromName(QUOTA_OBJECT_NAME)).fetch("https://quota.internal/reserve", {
      method: "POST", body: JSON.stringify({ globalLimit: 1, installLimit: null, installHash: null }),
    });
    assert.deepEqual(await seeded.json(), { allowed: true });
    for (const path of ["/match", "/generate"]) {
      const body = path === "/match" ? { command: "play music", lessons: [{ lesson_id: "music", name: "Play music", params: [] }], safety: { screen: "SAFE" } } : { prompt: 'Reply with JSON only: {"ok": true}' };
      for (const [token, status] of [[null, 401], ["forged", 401], [TEST_INSTALL_TOKEN, 429]]) {
        const headers = { "content-type": "application/json", "x-echoflow-client": "1" };
        if (token) headers["x-echoflow-install-token"] = token;
        const response = await runtime.dispatchFetch(`https://echoflow-ai.example.workers.dev${path}`, { method: "POST", headers, body: JSON.stringify(body) });
        assert.equal(response.status, status);
      }
    }
    assert.equal(outboundCalls, 0);
  } finally { await runtime.dispose(); }
});

test("SQLite quotas enforce concurrent caps and survive a complete local runtime restart", { timeout: 45_000 }, async () => {
  const bundle = await build({ entryPoints: [fileURLToPath(new URL("../src/worker.js", import.meta.url))],
    bundle: true, format: "esm", platform: "browser", target: "es2022", write: false });
  const persistence = await mkdtemp(join(tmpdir(), "echoflow-phase8-quotas-"));
  let outboundCalls = 0;
  const options = { ...convertV4MiniflareOptions({ name: "echoflow-quota-tests", modules: true, script: bundle.outputFiles[0].text,
    compatibilityDate: "2025-09-01", durableObjects: { QUOTAS: { className: "DailyQuotas", useSQLite: true } },
    // V5 derives isolated storage from resourcePersistencePath unless shared storage is on.
    resourcePersistencePath: persistence,
    bindings: { AI_ENABLED: "false", MOCK_MODE: "true", PER_DAY: "7" },
    outboundService: async () => { outboundCalls++; return new Response("Outbound network is disabled.", { status: 503 }); },
  }), telemetry: { enabled: false }, logRequests: false };
  let runtime = new Miniflare(options);
  try {
    const namespace = await runtime.getDurableObjectNamespace("QUOTAS");
    const stub = namespace.get(namespace.idFromName(QUOTA_OBJECT_NAME));
    const hashes = await Promise.all(Array.from({ length: 6 }, (_, i) => hashInstall(`beta-0${i + 1}`)));
    const installOnly = namespace.get(namespace.idFromName("isolated-install-cap-test"));
    const installResults = await Promise.all(Array.from({ length: 40 }, () => installOnly.fetch("https://quota.internal/reserve", {
      method: "POST", body: JSON.stringify({ globalLimit: 900, installLimit: 2, installHash: hashes[0] }),
    }).then((response) => { assert.equal(response.status, 200); return response.json(); })));
    assert.equal(installResults.filter((result) => result.allowed).length, 2);
    assert.equal(installResults.filter((result) => result.reason === "install").length, 38);
    const reserve = (stub, installHash) => stub.fetch("https://quota.internal/reserve", {
      method: "POST", body: JSON.stringify({ globalLimit: 7, installLimit: 2, installHash }),
    }).then((response) => { assert.equal(response.status, 200); return response.json(); });
    const results = await Promise.all(Array.from({ length: 60 }, (_, i) => reserve(stub, hashes[i % 6])));
    assert.equal(results.filter((result) => result.allowed).length, 7);
    for (let i = 0; i < 6; i++) assert.ok(results.filter((result, index) => index % 6 === i && result.allowed).length <= 2);
    await runtime.dispose();
    runtime = new Miniflare(options);
    const restored = await runtime.getDurableObjectNamespace("QUOTAS");
    assert.deepEqual(await reserve(restored.get(restored.idFromName(QUOTA_OBJECT_NAME)), hashes[0]), { allowed: false, reason: "global" });
    assert.equal(outboundCalls, 0);
  } finally { await runtime.dispose(); }
});
