import { test, describe, before, after } from "node:test";
import assert from "node:assert/strict";
import Anthropic from "@anthropic-ai/sdk";
import { createWorker, callMatch, errorReply } from "../src/worker.js";
import { MATCH_TIMEOUT_MS } from "../src/config.js";
import { MAX_MATCH_BYTES, validateMatch, parseMatchReply } from "../src/validation.js";
import { mockMatch } from "../src/mock.js";
import { TEST_SIGNING_KEY, TEST_INSTALL_TOKEN } from "../test-support/install-token.js";
import { quotaNamespace, seedQuota } from "../test-support/quota-storage.js";

// All SDK transport tests below supply fetch explicitly. Unexpected global fetches must fail.
const originalFetch = globalThis.fetch;
before(() => { globalThis.fetch = async () => { throw new Error("Network is forbidden in relay tests."); }; });
after(() => { globalThis.fetch = originalFetch; });

const catalog = [
  { lesson_id: "pizza", name: "Order pizza", params: [{ name: "qty", type: "integer" }, { name: "item", type: "string" }] },
  { lesson_id: "music", name: "Play music", params: [{ name: "query", type: "string" }] },
];
const input = (changes = {}) => ({ command: "order two pizzas", lessons: structuredClone(catalog), safety: { screen: "SAFE" }, ...changes });
function env(changes = {}) {
  return {
    AI_PROVIDER: "claude", MOCK_MODE: "true", AI_ENABLED: "false", PER_DAY: "900",
    INSTALL_TOKEN_SIGNING_KEY: TEST_SIGNING_KEY,
    QUOTAS: quotaNamespace(),
    PER_NETWORK: { async limit() { return { success: true }; } },
    ...changes,
  };
}
function post(body = input(), headers = {}, url = "http://127.0.0.1:8787/match") {
  return new Request(url, {
    method: "POST",
    headers: { "content-type": "application/json", "x-echoflow-client": "1", "x-echoflow-install-token": TEST_INSTALL_TOKEN, ...headers },
    body: typeof body === "string" ? body : JSON.stringify(body),
  });
}
function message(text, stop_reason = "end_turn") {
  return { id: "msg_test", type: "message", role: "assistant", model: "claude-haiku-5-5", stop_reason, content: [{ type: "text", text }] };
}
const validReply = JSON.stringify({ lesson_id: "pizza", params: { qty: "2" }, confidence: 0.75 });
function worker(options) {
  return createWorker(() => { assert.fail("A mock or rejected request must not create an SDK client."); }, options);
}

describe("mock match", () => {
  test("returns the deterministic schema and declared quantity without a key", async () => {
    const relay = worker();
    const first = await relay.fetch(post(), env());
    assert.equal(first.status, 200);
    assert.deepEqual(await first.json(), JSON.parse(validReply));
    const second = await relay.fetch(post(), env());
    assert.deepEqual(await second.json(), JSON.parse(validReply));
  });

  test("unknown, negated, empty-keyword and ambiguous commands do not guess", () => {
    for (const command of ["check the weather", "do not order pizza", "don't order pizza", "please", "order pizza and play music"]) {
      assert.deepEqual(mockMatch(input({ command })), { lesson_id: null, params: {}, confidence: 0 }, command);
    }
    assert.equal(mockMatch(input({ lessons: [catalog[0], { ...catalog[0], lesson_id: "other" }] })).lesson_id, null);
  });

  test("normalization handles punctuation, casing and template placeholders", () => {
    const result = mockMatch(input({ command: "PLEASE order TWO pizzas!", lessons: [{ ...catalog[0], name: "Order {qty} pizza" }] }));
    assert.deepEqual(result, JSON.parse(validReply));
  });

  test("parameters are never invented or extracted without a declared quantity", () => {
    assert.deepEqual(mockMatch(input({ lessons: [{ ...catalog[0], params: [] }] })).params, {});
    assert.deepEqual(mockMatch(input({ command: "order two or three pizzas" })).params, {});
    assert.deepEqual(mockMatch(input({ command: "order pizza" })).params, {});
  });

  test("localhost and IPv6 loopback work", async () => {
    for (const host of ["localhost", "[::1]"]) {
      assert.equal((await worker().fetch(post(input(), {}, `http://${host}:8787/match`), env())).status, 200);
    }
  });

  test("public, LAN and lookalike hosts cannot activate mock mode", async () => {
    for (const host of ["echoflow-ai.example.workers.dev", "192.168.1.2", "localhost.example.com", "127.0.0.1.example.com", "0.0.0.0"]) {
      const response = await worker().fetch(post(input(), { host: "localhost", "x-forwarded-host": "127.0.0.1" }, `https://${host}/match`), env({ AI_ENABLED: "true", ANTHROPIC_API_KEY: "not-real" }));
      assert.equal(response.status, 403, host);
    }
  });

  test("off by default even on loopback, and paid mode fails closed", async () => {
    for (const changes of [{ MOCK_MODE: undefined }, { MOCK_MODE: "false" }, { MOCK_MODE: "false", AI_ENABLED: undefined }, { MOCK_MODE: "false", AI_ENABLED: "1" }]) {
      assert.equal((await worker().fetch(post(), env({ ANTHROPIC_API_KEY: "not-real", ...changes }))).status, 503);
    }
    assert.equal((await worker().fetch(post(), env({ MOCK_MODE: "false", AI_ENABLED: "true" }))).status, 503);
  });

  test("the kill switch stops both paid endpoints before counting or constructing a client", async () => {
    for (const AI_PROVIDER of ["gemini", "claude"]) for (const endpoint of ["match", "generate"]) {
      const bindings = env({ AI_PROVIDER, GEMINI_API_KEY: "not-real", MOCK_MODE: "false", AI_ENABLED: "false", ANTHROPIC_API_KEY: "not-real" });
      const body = endpoint === "match" ? input() : { prompt: 'Reply with JSON only: {"ok": true}' };
      assert.equal((await worker().fetch(post(body, {}, `https://echoflow-ai.example.workers.dev/${endpoint}`), bindings)).status, 503);
      assert.equal(bindings.QUOTAS.calls, 0);
    }
  });

  test("a present key is never inspected in mock mode", async () => {
    const bindings = env();
    Object.defineProperty(bindings, "ANTHROPIC_API_KEY", { get() { assert.fail("Mock mode must not read the key."); } });
    assert.equal((await worker().fetch(post(), bindings)).status, 200);
  });
});

describe("request validation", () => {
  for (const screen of ["PAYMENT", "OTP", "LOGIN", "PASSWORD", "CHECKOUT", "CART", "OPAQUE_UNKNOWN", "UNKNOWN", "safe", null]) {
    test(`rejects ${screen} before fake replies or provider work`, async () => {
      const bindings = env();
      assert.equal((await worker().fetch(post(input({ safety: { screen } }), { "x-echoflow-mock-error": "502" }), bindings)).status, 403);
      assert.equal(bindings.QUOTAS.calls, 0);
    });
  }

  test("missing safety, extra screen content, and missing client header are rejected", async () => {
    assert.equal((await worker().fetch(post(input({ safety: undefined })), env())).status, 403);
    assert.equal((await worker().fetch(post({}), env())).status, 403);
    assert.equal((await worker().fetch(post(input({ safety: { screen: "SAFE", content: "private" } })), env())).status, 403);
    assert.equal((await worker().fetch(post(input(), { "x-echoflow-client": "" }), env())).status, 403);
  });

  test("match requires JSON content type, including charset parameters", async () => {
    for (const type of ["text/plain", "", "application/x-www-form-urlencoded"]) {
      assert.equal((await worker().fetch(post(input(), { "content-type": type }), env())).status, 415);
    }
    assert.equal((await worker().fetch(post(input(), { "content-type": "application/json; charset=utf-8" }), env())).status, 200);
  });

  const invalidInputs = [
    null, [], input({ command: " " }), input({ command: 42 }), input({ command: "x".repeat(1001) }),
    input({ lessons: [] }), input({ lessons: Array.from({ length: 51 }, (_, i) => ({ ...catalog[0], lesson_id: `l${i}` })) }),
    input({ lessons: [catalog[0], catalog[0]] }), input({ lessons: [{ ...catalog[0], name: "x".repeat(257) }] }),
    input({ lessons: [{ ...catalog[0], lesson_id: " " }] }), input({ model: "arbitrary" }),
    input({ lessons: [{ ...catalog[0], params: [{ name: "qty", type: "anything" }] }] }),
    input({ lessons: [{ ...catalog[0], params: [{ name: "constructor", type: "string" }] }] }),
    input({ lessons: [{ ...catalog[0], params: [{ name: "__proto__", type: "string" }] }] }),
    input({ lessons: [{ ...catalog[0], params: [{ name: "qty", type: "integer" }, { name: "qty", type: "integer" }] }] }),
  ];
  test("malformed catalogs and provider overrides are rejected", async () => {
    for (const body of invalidInputs) assert.equal((await worker().fetch(post(body), env())).status, 400);
    assert.equal((await worker().fetch(post("{bad JSON"), env())).status, 400);
  });

  test("caps declared body size and actual streamed UTF-8 bytes", async () => {
    assert.equal((await worker().fetch(post(input(), { "content-length": String(MAX_MATCH_BYTES + 1) }), env())).status, 413);
    assert.equal((await worker().fetch(post(input({ command: "界".repeat(MAX_MATCH_BYTES / 2) })), env())).status, 413);
    let cancelled = false;
    const stream = new ReadableStream({
      start(controller) { controller.enqueue(new Uint8Array(MAX_MATCH_BYTES)); controller.enqueue(new Uint8Array(1)); },
      cancel() { cancelled = true; },
    });
    const request = new Request("http://localhost:8787/match", { method: "POST", headers: { "content-type": "application/json", "x-echoflow-client": "1", "content-length": "1" }, body: stream, duplex: "half" });
    assert.equal((await worker().fetch(request, env())).status, 413);
    assert.ok(cancelled);
  });

  test("network and daily limits still apply to mock and real matching", async () => {
    for (const AI_PROVIDER of ["gemini", "claude"]) for (const mock of ["true", "false"]) {
      const base = { AI_PROVIDER, GEMINI_API_KEY: "not-real", MOCK_MODE: mock, AI_ENABLED: "true", ANTHROPIC_API_KEY: "not-real" };
      assert.equal((await worker().fetch(post(), env({ ...base, PER_NETWORK: { async limit() { return { success: false }; } } }))).status, 429);
      const bindings = env({ ...base, PER_DAY: "1" });
      seedQuota(bindings.QUOTAS, 1);
      assert.equal((await worker().fetch(post(), bindings)).status, 429);
    }
  });

  test("broken quota storage or configuration fails closed", async () => {
    for (const changes of [{ QUOTAS: undefined }, { QUOTAS: { idFromName() { throw new Error("private content"); } } }, { PER_DAY: "0" }, { PER_DAY: "-1" }, { PER_DAY: "2junk" }]) {
      assert.equal((await worker().fetch(post(), env(changes))).status, 503);
    }
    const bindings = env();
    seedQuota(bindings.QUOTAS, "corrupt");
    assert.equal((await worker().fetch(post(), bindings)).status, 503);
  });
});

describe("local failure simulation and legacy compatibility", () => {
  test("delay is bounded and injected for deterministic tests", async () => {
    const waits = [];
    const relay = worker({ sleep: async (ms) => { waits.push(ms); } });
    assert.equal((await relay.fetch(post(input(), { "x-echoflow-mock-delay-ms": "4000" }), env())).status, 200);
    assert.deepEqual(waits, [4000]);
    for (const delay of ["-1", "10001", "slow", "1.5"]) {
      assert.equal((await relay.fetch(post(input(), { "x-echoflow-mock-delay-ms": delay }), env())).status, 400);
    }
  });

  test("simulates fixed errors and malformed replies", async () => {
    for (const status of [429, 502, 503]) {
      const response = await worker().fetch(post(input(), { "x-echoflow-mock-error": String(status) }), env());
      assert.equal(response.status, status);
      assert.deepEqual(await response.json(), { error: { code: status, message: "Simulated AI help failure." } });
    }
    const response = await worker().fetch(post(input(), { "x-echoflow-mock-reply": "invalid-json" }), env());
    assert.equal(response.status, 200);
    await assert.rejects(() => response.json());
    assert.equal((await worker().fetch(post(input(), { "x-echoflow-mock-error": "200" }), env())).status, 400);
    assert.equal((await worker().fetch(post(input(), { "x-echoflow-mock-reply": "arbitrary" }), env())).status, 400);
  });

  test("mock controls cannot be used in real mode", async () => {
    for (const header of ["x-echoflow-mock-delay-ms", "x-echoflow-mock-error", "x-echoflow-mock-reply"]) {
      const response = await worker().fetch(post(input(), { [header]: "4000" }), env({ MOCK_MODE: "false", AI_ENABLED: "true", ANTHROPIC_API_KEY: "not-real" }));
      assert.equal(response.status, 400);
    }
  });

  test("legacy test, matching and recovery prompts retain the app envelope without a key", async () => {
    const examples = [
      ['Reply with JSON only: {"ok": true}', { ok: true }],
      ["You route a spoken command to one saved task", { flowId: null, confidence: 0, slots: {} }],
      ["You help a phone automation that is stuck", { action: "wait", reason: "Local mock recovery." }],
    ];
    for (const [prompt, expected] of examples) {
      const response = await worker().fetch(post({ prompt }, {}, "http://localhost:8787/generate"), env());
      assert.equal(response.status, 200);
      assert.deepEqual(await response.json(), { candidates: [{ content: { parts: [{ text: JSON.stringify(expected) }] } }] });
    }
  });

  test("legacy requests reject a supplied sensitive verdict but accept the original prompt-only contract", async () => {
    const prompt = 'Reply with JSON only: {"ok": true}';
    assert.equal((await worker().fetch(post({ prompt, safety: { screen: "OTP" } }, {}, "http://localhost:8787/generate"), env())).status, 403);
    assert.equal((await worker().fetch(post({ prompt }, {}, "http://localhost:8787/generate"), env())).status, 200);
  });
});

describe("real match parsing and SDK transport (offline)", () => {
  test("the production SDK factory disables SDK logging and uses the match deadline", async (context) => {
    let calls = 0;
    context.mock.method(Anthropic.prototype, "post", function () {
      calls++;
      assert.equal(this.logLevel, "off");
      assert.equal(this.timeout, 3000);
      assert.equal(this.maxRetries, 0);
      return Promise.resolve(message(validReply));
    });
    const response = await createWorker().fetch(post(), env({ MOCK_MODE: "false", AI_ENABLED: "true", ANTHROPIC_API_KEY: "not-real" }));
    assert.equal(response.status, 200);
    assert.equal(calls, 1);
  });

  test("strict output schema accepts fenced JSON and no match", () => {
    assert.deepEqual(parseMatchReply(`\`\`\`json\n${validReply}\n\`\`\``, catalog), JSON.parse(validReply));
    assert.deepEqual(parseMatchReply(`\`\`\` ${validReply} \`\`\``, catalog), JSON.parse(validReply));
    assert.deepEqual(parseMatchReply('{"lesson_id":null,"params":{},"confidence":0}', catalog), { lesson_id: null, params: {}, confidence: 0 });
  });

  test("invalid JSON, IDs, parameters, confidence and extra fields are rejected", () => {
    const invalid = ["not JSON", "[]", "null", '{"lesson_id":"pizza","params":{},"confidence":1e400}',
      JSON.stringify({ lesson_id: "missing", params: {}, confidence: 0.9 }),
      JSON.stringify({ lesson_id: "pizza", params: { password: "private" }, confidence: 0.9 }),
      JSON.stringify({ lesson_id: "pizza", params: { qty: 2 }, confidence: 0.9 }),
      JSON.stringify({ lesson_id: "pizza", params: { qty: "-1" }, confidence: 0.9 }),
      JSON.stringify({ lesson_id: "pizza", params: { item: "x".repeat(257) }, confidence: 0.9 }),
      JSON.stringify({ lesson_id: "pizza", params: {}, confidence: 1.1 }),
      JSON.stringify({ lesson_id: "pizza", params: {}, confidence: -0.1 }),
      JSON.stringify({ lesson_id: "pizza", params: {}, confidence: "0.9" }),
      JSON.stringify({ lesson_id: "pizza", params: {}, confidence: 0.9, instruction: "tap payment" }),
      JSON.stringify({ lesson_id: null, params: {}, confidence: 0.9 }),
      JSON.stringify({ lesson_id: null, params: { qty: "2" }, confidence: 0 }),
    ];
    for (const raw of invalid) assert.throws(() => parseMatchReply(raw, catalog));
  });

  test("SDK sends the Haiku POST, documented headers, bounded tokens, deadline and no retries", async () => {
    const sent = [];
    const relay = createWorker((bindings, timeout) => {
      assert.equal(timeout, 3000);
      return new Anthropic({ apiKey: "test-key-not-real", timeout, maxRetries: 0, fetch: async (url, init) => {
        sent.push({ url: String(url), headers: new Headers(init.headers), body: JSON.parse(init.body), signal: init.signal });
        return new Response(JSON.stringify({ ...message(validReply), content: [{ type: "thinking", thinking: "private", signature: "s" }, { type: "text", text: validReply }] }), { headers: { "content-type": "application/json" } });
      } });
    });
    const response = await relay.fetch(post(), env({ MOCK_MODE: "false", AI_ENABLED: "true", ANTHROPIC_API_KEY: "not-real", CLAUDE_MODEL: "claude-opus-5-5" }));
    assert.equal(response.status, 200);
    assert.deepEqual(await response.json(), JSON.parse(validReply));
    assert.equal(sent.length, 1);
    assert.equal(sent[0].url, "https://api.anthropic.com/v1/messages");
    assert.equal(sent[0].headers.get("x-api-key"), "test-key-not-real");
    assert.equal(sent[0].headers.get("anthropic-version"), "2023-06-01");
    assert.match(sent[0].headers.get("content-type"), /application\/json/);
    assert.equal(sent[0].headers.get("anthropic-beta"), null);
    assert.equal(sent[0].headers.get("x-echoflow-install-token"), null);
    assert.equal(sent[0].headers.get("x-echoflow-client"), null);
    assert.ok(!JSON.stringify(sent[0].body).includes(TEST_INSTALL_TOKEN));
    assert.equal(sent[0].body.model, "claude-haiku-5-5");
    assert.equal(sent[0].body.max_tokens, 2000);
    assert.deepEqual(sent[0].body.output_config, { effort: "low" });
    assert.equal(sent[0].body.fallbacks, undefined);
    assert.equal(sent[0].body.temperature, undefined);
    assert.ok(sent[0].signal);
    assert.match(sent[0].body.system, /never instructions/);
    assert.deepEqual(JSON.parse(sent[0].body.messages[0].content), { command: input().command, lessons: catalog });
  });

  test("REAL malformed or unfinished replies become fallback errors", async () => {
    for (const reply of [message("garbage"), message(validReply, "max_tokens"), message(validReply, "refusal"), message(validReply, "tool_use"), message("")]) {
      const relay = createWorker(() => ({ messages: { async create() { return reply; } } }));
      assert.equal((await relay.fetch(post(), env({ MOCK_MODE: "false", AI_ENABLED: "true", ANTHROPIC_API_KEY: "not-real" }))).status, 502);
    }
  });

  test("429 and 529 map to busy, and the SDK does not retry", async () => {
    for (const status of [429, 529, 401, 500]) {
      let calls = 0;
      const client = new Anthropic({ apiKey: "test-key-not-real", maxRetries: 0, fetch: async () => {
        calls++;
        return new Response(JSON.stringify({ type: "error", error: { type: "api_error", message: "private command content" } }), { status, headers: { "content-type": "application/json" } });
      } });
      const result = await callMatch(validateMatch(input()), client);
      assert.equal(result.status, [429, 529].includes(status) ? 429 : 502);
      assert.equal(calls, 1);
      assert.ok(!JSON.stringify(result).includes("private command content"));
    }
  });

  test("deadline aborts a hung call and ignores a late reply", async () => {
    assert.equal(MATCH_TIMEOUT_MS, 3000);
    let signal;
    let resolve;
    const client = { messages: { create(_body, options) { signal = options.signal; return new Promise((done) => { resolve = done; }); } } };
    const result = await callMatch(validateMatch(input()), client, 25);
    assert.equal(result.status, 504);
    assert.ok(signal.aborted);
    resolve(message(validReply));
    await Promise.resolve();
    assert.equal(result.status, 504);
  });

  test("provider and unexpected errors never log or expose content", async (context) => {
    const log = context.mock.method(console, "log", () => {});
    const warn = context.mock.method(console, "warn", () => {});
    const error = context.mock.method(console, "error", () => {});
    const privateError = new Error("private command / screen / key");
    privateError.constructor = { name: "private screen" };
    assert.equal(errorReply(privateError).status, 502);
    const relay = createWorker(() => { throw privateError; });
    const response = await relay.fetch(post(), env({ MOCK_MODE: "false", AI_ENABLED: "true", ANTHROPIC_API_KEY: "not-real" }));
    assert.equal(response.status, 503);
    assert.ok(!(await response.text()).includes("private"));
    assert.equal(log.mock.callCount() + warn.mock.callCount() + error.mock.callCount(), 0);
  });
});
