import { test, before, after } from "node:test";
import assert from "node:assert/strict";
import { createWorker, callGemini, callGeminiMatch, callMatch, callClaude } from "../src/worker.js";
import { TEST_SIGNING_KEY, TEST_INSTALL_TOKEN } from "../test-support/install-token.js";
import { quotaNamespace } from "../test-support/quota-storage.js";

const originalFetch = globalThis.fetch;
before(() => { globalThis.fetch = async () => { assert.fail("Network is forbidden in relay tests."); }; });
after(() => { globalThis.fetch = originalFetch; });
const input = { command: "play music", lessons: [{ lesson_id: "music", name: "Play music", params: [] }], safety: { screen: "SAFE" } };
const match = { lesson_id: "music", params: {}, confidence: 0.9 };
const prompt = 'Reply with JSON only: {"ok": true}';
const env = (changes = {}) => ({ AI_ENABLED: "true", GEMINI_API_KEY: "synthetic-not-real", INSTALL_TOKEN_SIGNING_KEY: TEST_SIGNING_KEY, QUOTAS: quotaNamespace(), ...changes });
function post(path, body, token = TEST_INSTALL_TOKEN) {
  return new Request(`https://relay.example/${path}`, { method: "POST", headers: { "content-type": "application/json", "x-echoflow-client": "1", "x-echoflow-install-token": token }, body: JSON.stringify(body) });
}
const reply = (text, finishReason = "STOP") => ({ candidates: [{ finishReason, content: { parts: [{ text: text.slice(0, 4) }, { text: text.slice(4) }] } }] });
function transport(body, status = 200) {
  const calls = [];
  return { calls, fetchImpl: async (url, init) => {
    calls.push({ url, ...init, headers: new Headers(init.headers), body: JSON.parse(init.body) });
    return Response.json(body, { status });
  } };
}
const worker = (fake) => createWorker(() => assert.fail("Gemini must not construct a Claude client."), { fetchImpl: fake.fetchImpl });

test("match and connection test provider budgets leave room for thinking tokens", async () => {
  for (const [path, body, text] of [["match", input, JSON.stringify(match)], ["generate", { prompt }, '{"ok":true}']]) {
    const fake = transport(reply(text));
    const response = await worker(fake).fetch(post(path, body), env());
    assert.equal(response.status, 200);
    assert.equal(fake.calls.length, 1);
    assert.ok(fake.calls[0].body.generationConfig.maxOutputTokens >= 1024, `${path} needs a thinking budget`);
  }
});

test("default Gemini match matches Claude and sends bounded JSON with a header-only key", async () => {
  const fake = transport(reply(JSON.stringify(match)));
  const response = await worker(fake).fetch(post("match", input), env({ GEMINI_MODEL: "custom-model" }));
  assert.equal(response.status, 200);
  let claudeParams;
  const claude = await callMatch(input, { messages: { async create(params) {
    claudeParams = params;
    return { stop_reason: "end_turn", content: [{ type: "text", text: JSON.stringify(match) }] };
  } } });
  assert.deepEqual(await response.json(), claude.body);
  assert.equal(fake.calls.length, 1);
  const sent = fake.calls[0];
  assert.equal(sent.url, "https://generativelanguage.googleapis.com/v1beta/models/custom-model:generateContent");
  assert.equal(new URL(sent.url).search, "");
  assert.equal(sent.headers.get("x-goog-api-key"), "synthetic-not-real");
  assert.equal(sent.method, "POST");
  assert.deepEqual(sent.body.generationConfig, { maxOutputTokens: 2000, temperature: 0 });
  assert.deepEqual(sent.body.systemInstruction, { parts: [{ text: claudeParams.system }] });
  assert.deepEqual(JSON.parse(sent.body.contents[0].parts[0].text), { command: input.command, lessons: input.lessons });
  assert.equal(sent.body.contents[0].role, "user");
  assert.ok(!JSON.stringify(sent.body).includes(TEST_INSTALL_TOKEN));
  assert.ok(!sent.url.includes("synthetic-not-real"));
});

test("Gemini generate keeps the Claude envelope, system prompt and token budgets", async () => {
  for (const [text, budget] of [[prompt, 1024], ["You help a phone automation that is stuck", 4000]]) {
    const fake = transport(reply('{"ok":true}'));
    const response = await worker(fake).fetch(post("generate", { prompt: text }), env());
    let params;
    const expected = await callClaude(text, {}, { beta: { messages: { async create(p) {
      params = p;
      return { stop_reason: "end_turn", content: [{ type: "text", text: '{"ok":true}' }] };
    } } } });
    assert.equal(response.status, 200);
    assert.deepEqual(await response.json(), expected.body);
    assert.match(fake.calls[0].url, /models\/gemini-flash-lite-latest:generateContent$/);
    assert.equal(fake.calls[0].body.systemInstruction.parts[0].text, params.system);
    assert.deepEqual(fake.calls[0].body.generationConfig, { maxOutputTokens: budget, temperature: 0 });
    assert.equal(fake.calls[0].body.contents[0].parts[0].text, text);
  }
});

for (const [name, body, httpStatus, status, message] of [
  ["safety", reply("private", "SAFETY"), 200, 502, "The AI declined this request."],
  ["prompt block", { promptFeedback: { blockReason: "SAFETY" } }, 200, 502, "The AI declined this request."],
  ["cut off", reply("partial", "MAX_TOKENS"), 200, 502, "AI help's answer was cut off."],
  ["empty", reply(""), 200, 502, "AI help gave an empty answer."],
  ["rate limit", { error: "private" }, 429, 429, "AI help is busy right now. Try again in a minute."],
  ["upstream error", { error: "private" }, 500, 502, "AI help is unavailable right now."],
]) test(`Gemini generate maps ${name} to a fixed error`, async () => {
  const response = await worker(transport(body, httpStatus)).fetch(post("generate", { prompt }), env());
  assert.equal(response.status, status);
  assert.deepEqual(await response.json(), { error: { code: status, message } });
});

test("Gemini match rejects invalid and incomplete answers", async () => {
  for (const [body, message] of [
    [reply("garbage"), "AI help gave an invalid answer."],
    [reply(JSON.stringify({ ...match, lesson_id: "unknown" })), "AI help gave an invalid answer."],
    ...["MAX_TOKENS", "SAFETY", "OTHER", null].map((reason) => [reply(JSON.stringify(match), reason), "AI help gave an incomplete answer."]),
  ]) {
    const response = await worker(transport(body)).fetch(post("match", input), env());
    assert.equal(response.status, 502);
    assert.equal((await response.json()).error.message, message);
  }
});

test("Gemini deadlines abort hung fetches and ignore late answers on both endpoints", async () => {
  for (const matching of [true, false]) {
    let signal, resolve;
    const fetchImpl = (_url, init) => { signal = init.signal; return new Promise((done) => { resolve = done; }); };
    const result = matching ? await callGeminiMatch(input, env(), fetchImpl, 25) : await callGemini(prompt, env(), fetchImpl, 25);
    assert.deepEqual(result, { status: 504, body: { error: { code: 504, message: "AI help timed out." } } });
    assert.ok(signal.aborted);
    resolve(Response.json(reply(JSON.stringify(match))));
    await Promise.resolve();
    assert.equal(result.status, 504);
  }
});

test("missing Gemini key and unknown provider fail before quotas or transport", async () => {
  for (const changes of [{ GEMINI_API_KEY: undefined }, { AI_PROVIDER: "unknown" }, { AI_PROVIDER: "" }]) {
    const bindings = env(changes);
    const fake = transport(reply("{}"));
    const response = await worker(fake).fetch(post("match", input), bindings);
    assert.equal(response.status, 503);
    assert.equal((await response.json()).error.message, "AI help is being set up.");
    assert.equal(fake.calls.length, 0);
    assert.equal(bindings.QUOTAS.calls, 0);
  }
});

for (const AI_PROVIDER of ["gemini", "claude"]) test(`${AI_PROVIDER} rejects invalid tokens and sensitive screens before quotas or transport`, async () => {
  const bindings = env({ AI_PROVIDER, ANTHROPIC_API_KEY: "not-real" });
  const fake = transport(reply("{}"));
  const relay = worker(fake);
  assert.equal((await relay.fetch(post("match", input, "forged"), bindings)).status, 401);
  assert.equal((await relay.fetch(post("match", { ...input, safety: { screen: "PAYMENT" } }), bindings)).status, 403);
  assert.equal(bindings.QUOTAS.calls, 0);
  assert.equal(fake.calls.length, 0);
});
