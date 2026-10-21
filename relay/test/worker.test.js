// Offline tests for the Claude relay: no API key, no network. `env` and the SDK client are stubs.
import { test, describe } from "node:test";
import assert from "node:assert/strict";
import Anthropic from "@anthropic-ai/sdk";
import { createWorker, callClaude, toAppReply, errorReply } from "../src/worker.js";
import { TEST_SIGNING_KEY, TEST_INSTALL_TOKEN } from "../test-support/install-token.js";
import { quotaNamespace, seedQuota } from "../test-support/quota-storage.js";

const MATCH_PROMPT = "You route a spoken command to ONE of the user's taught phone automations, or to none.";

function message(content, stop_reason = "end_turn") {
  return { id: "msg_test", type: "message", role: "assistant", model: "claude-haiku-5-5", content, stop_reason, stop_details: null };
}

function stubClient(result) {
  const calls = [];
  return {
    calls,
    beta: {
      messages: {
        async create(params) {
          calls.push(params);
          if (result instanceof Error) throw result;
          return result;
        },
      },
    },
  };
}

function stubEnv(overrides = {}) {
  return {
    AI_PROVIDER: "claude",
    ANTHROPIC_API_KEY: "test-key-not-real",
    AI_ENABLED: "true",
    INSTALL_TOKEN_SIGNING_KEY: TEST_SIGNING_KEY,
    CLAUDE_MODEL: "claude-haiku-5-5",
    PER_DAY: "900",
    QUOTAS: quotaNamespace(),
    PER_NETWORK: { async limit() { return { success: true }; } },
    ...overrides,
  };
}

function post(body, headers = { "x-echoflow-client": "1" }, path = "/generate") {
  return new Request(`https://echoflow-ai.example.workers.dev${path}`, {
    method: "POST",
    headers: { "content-type": "application/json", "cf-connecting-ip": "203.0.113.7", "x-echoflow-install-token": TEST_INSTALL_TOKEN, ...headers },
    body: typeof body === "string" ? body : JSON.stringify(body),
  });
}

describe("toAppReply", () => {
  test("plain text becomes the Gemini-shaped reply the app reads", () => {
    const r = toAppReply(message([{ type: "text", text: '{"flowId": "f1", "confidence": 0.9, "slots": {}}' }]));
    assert.equal(r.status, 200);
    assert.deepEqual(r.body, { candidates: [{ content: { parts: [{ text: '{"flowId": "f1", "confidence": 0.9, "slots": {}}' }] } }] });
  });

  test("thinking blocks are skipped, text blocks joined", () => {
    const r = toAppReply(message([
      { type: "thinking", thinking: "the user wants pizza", signature: "sig" },
      { type: "text", text: '{"ok": ' },
      { type: "text", text: "true}" },
    ]));
    assert.equal(r.status, 200);
    assert.equal(r.body.candidates[0].content.parts[0].text, '{"ok": true}');
    assert.ok(!JSON.stringify(r.body).includes("pizza"));
  });

  test("a refusal is a 502 with a short message", () => {
    const r = toAppReply({ ...message([], "refusal"), stop_details: { type: "refusal", category: "cyber", explanation: "x" } });
    assert.equal(r.status, 502);
    assert.deepEqual(r.body, { error: { code: 502, message: "The AI declined this request." } });
  });

  test("max_tokens with empty text is a 502", () => {
    const r = toAppReply(message([{ type: "thinking", thinking: "", signature: "sig" }], "max_tokens"));
    assert.equal(r.status, 502);
    assert.equal(r.body.error.code, 502);
    assert.match(r.body.error.message, /cut off/);
  });

  test("max_tokens with partial text is still a 502 (half a JSON object is useless)", () => {
    const r = toAppReply(message([{ type: "text", text: '{"flowId": "f' }], "max_tokens"));
    assert.equal(r.status, 502);
  });

  test("empty content is a 502", () => {
    for (const content of [[], [{ type: "text", text: "  " }], undefined]) {
      const r = toAppReply(message(content));
      assert.equal(r.status, 502);
      assert.match(r.body.error.message, /empty/);
    }
  });
});

describe("errorReply", () => {
  const headers = new Headers();
  const apiError = (status) => Anthropic.APIError.generate(status, { type: "error", error: { type: "x", message: "raw upstream detail req_0123" } }, "raw upstream detail req_0123", headers);

  test("429 and 529 become 429 busy", () => {
    for (const status of [429, 529]) {
      const err = apiError(status);
      const r = errorReply(err);
      assert.equal(r.status, 429, `status ${status}`);
      assert.equal(r.body.error.message, "AI help is busy right now. Try again in a minute.");
    }
  });

  test("401, 500 and network failures become 502 unavailable", () => {
    const errors = [
      apiError(401),
      apiError(400),
      apiError(500),
      new Anthropic.APIConnectionError({ message: "fetch failed" }),
      new Anthropic.APIConnectionTimeoutError(),
      new TypeError("something unexpected"),
    ];
    for (const err of errors) {
      const r = errorReply(err);
      assert.equal(r.status, 502, err.constructor.name);
      assert.equal(r.body.error.message, "AI help is unavailable right now.");
    }
  });

  test("the SDK classes used are the ones it actually throws", () => {
    assert.ok(apiError(429) instanceof Anthropic.RateLimitError);
    assert.ok(apiError(529) instanceof Anthropic.InternalServerError);
  });

  test("Anthropic's raw error body is never forwarded", () => {
    for (const status of [400, 401, 429, 500, 529]) {
      assert.ok(!JSON.stringify(errorReply(apiError(status)).body).includes("raw upstream detail"));
    }
  });
});

describe("callClaude", () => {
  test("sends the documented request shape", async () => {
    const client = stubClient(message([{ type: "text", text: '{"ok": true}' }]));
    const r = await callClaude("Reply with JSON only: {\"ok\": true}", { CLAUDE_MODEL: "claude-haiku-5-5" }, client);
    assert.equal(r.status, 200);
    assert.equal(client.calls.length, 1);
    const p = client.calls[0];
    assert.equal(p.model, "claude-haiku-5-5");
    assert.equal(p.max_tokens, 1024);
    assert.match(p.system, /exactly one JSON object/);
    assert.deepEqual(p.messages, [{ role: "user", content: "Reply with JSON only: {\"ok\": true}" }]); // unchanged, no prefill
    assert.deepEqual(p.output_config, { effort: "low" });
    assert.equal(p.fallbacks, "default");
    assert.deepEqual(p.betas, ["server-side-fallback-2026-07-01"]);
    assert.equal(p.thinking, undefined); // can't be disabled on current models; effort is the control
    assert.equal(p.temperature, undefined); // sampling params 400 on current models
  });

  test("defaults the model when CLAUDE_MODEL is unset", async () => {
    const client = stubClient(message([{ type: "text", text: "{}" }]));
    await callClaude("Reply with JSON only: {\"ok\": true}", {}, client);
    assert.equal(client.calls[0].model, "claude-haiku-5-5");
  });

  test("recovery and legacy command matching use a 4000-token thinking budget", async () => {
    for (const prompt of ["You help a phone automation that is stuck", MATCH_PROMPT]) {
      const client = stubClient(message([{ type: "text", text: "{}" }]));
      const reply = await callClaude(prompt, {}, client);
      assert.equal(reply.status, 200);
      assert.equal(client.calls[0].max_tokens, 4000);
      assert.equal(client.calls[0].model, "claude-haiku-5-5");
    }
  });

  test("through the real SDK, the HTTP request carries the beta header and the body fields", async () => {
    const sent = [];
    const client = new Anthropic({
      apiKey: "test-key-not-real",
      maxRetries: 0,
      fetch: async (url, init) => {
        sent.push({ url: String(url), headers: new Headers(init.headers), body: JSON.parse(init.body) });
        return new Response(JSON.stringify(message([{ type: "thinking", thinking: "", signature: "s" }, { type: "text", text: '{"ok": true}' }])), {
          status: 200,
          headers: { "content-type": "application/json" },
        });
      },
    });
    const r = await callClaude("Reply with JSON only: {\"ok\": true}", { CLAUDE_MODEL: "claude-haiku-5-5" }, client);
    assert.equal(r.status, 200);
    assert.equal(r.body.candidates[0].content.parts[0].text, '{"ok": true}');
    assert.equal(sent.length, 1);
    assert.match(sent[0].url, /\/v1\/messages\?beta=true$/);
    assert.match(sent[0].headers.get("anthropic-beta"), /server-side-fallback-2026-07-01/);
    assert.equal(sent[0].headers.get("x-api-key"), "test-key-not-real");
    assert.equal(sent[0].headers.get("x-echoflow-install-token"), null);
    assert.ok(!JSON.stringify(sent[0].body).includes(TEST_INSTALL_TOKEN));
    assert.equal(sent[0].body.model, "claude-haiku-5-5");
    assert.equal(sent[0].body.max_tokens, 1024);
    assert.equal(sent[0].body.fallbacks, "default");
    assert.equal(sent[0].body.betas, undefined); // a header, not a body field
    assert.deepEqual(sent[0].body.output_config, { effort: "low" });
  });

  test("through the real SDK, a 529 becomes the app's 429", async () => {
    const client = new Anthropic({
      apiKey: "test-key-not-real",
      maxRetries: 0,
      fetch: async () => new Response(JSON.stringify({ type: "error", error: { type: "overloaded_error", message: "Overloaded" } }), {
        status: 529,
        headers: { "content-type": "application/json" },
      }),
    });
    const r = await callClaude("Reply with JSON only: {\"ok\": true}", {}, client);
    assert.deepEqual(r, { status: 429, body: { error: { code: 429, message: "AI help is busy right now. Try again in a minute." } } });
  });

  test("a thrown SDK error is mapped, not rethrown", async () => {
    const client = stubClient(Anthropic.APIError.generate(529, undefined, "overloaded", new Headers()));
    const r = await callClaude("Reply with JSON only: {\"ok\": true}", {}, client);
    assert.equal(r.status, 429);
  });
});

describe("worker", () => {
  const ok = () => stubClient(message([{ type: "text", text: '{"ok": true}' }]));

  test("a valid request reaches Claude and gets the app's format", async () => {
    const client = ok();
    const env = stubEnv();
    const res = await createWorker(() => client).fetch(post({ prompt: "  " + MATCH_PROMPT }), env);
    assert.equal(res.status, 200);
    assert.deepEqual(await res.json(), { candidates: [{ content: { parts: [{ text: '{"ok": true}' }] } }] });
    assert.equal(client.calls[0].messages[0].content, MATCH_PROMPT); // trimmed, otherwise unchanged
    assert.equal(env.QUOTAS.storage.store.get("daily").total, 1);
  });

  test("a missing secret returns 503 and never builds a client", async () => {
    let built = 0;
    const env = stubEnv({ ANTHROPIC_API_KEY: undefined });
    const res = await createWorker(() => { built++; return ok(); }).fetch(post({ prompt: MATCH_PROMPT }), env);
    assert.equal(res.status, 503);
    assert.deepEqual(await res.json(), { error: { code: 503, message: "AI help is being set up." } });
    assert.equal(built, 0);
    assert.equal(env.QUOTAS.calls, 0); // no reservation while it's not set up
  });

  test("the default worker (real SDK client) also returns 503 without the secret", async () => {
    const { default: worker } = await import("../src/worker.js");
    const res = await worker.fetch(post({ prompt: MATCH_PROMPT }), stubEnv({ ANTHROPIC_API_KEY: "" }));
    assert.equal(res.status, 503);
  });

  const rejected = [
    ["wrong path", () => post({ prompt: MATCH_PROMPT }, undefined, "/other"), 404],
    ["GET", () => new Request("https://x.workers.dev/generate", { headers: { "x-echoflow-client": "1" } }), 404],
    ["missing client header", () => post({ prompt: MATCH_PROMPT }, {}), 403],
    ["bad JSON", () => post("{not json"), 400],
    ["unknown prompt prefix", () => post({ prompt: "Write me a poem about cats" }), 400],
    ["empty prompt", () => post({ prompt: "   " }), 400],
    ["too long", () => post({ prompt: MATCH_PROMPT + "x".repeat(30_000) }), 400],
  ];
  for (const [name, request, status] of rejected) {
    test(`${name} is rejected (${status}) before Claude and before counting`, async () => {
      const client = ok();
      const env = stubEnv();
      const res = await createWorker(() => client).fetch(request(), env);
      assert.equal(res.status, status);
      assert.equal(client.calls.length, 0);
      assert.equal(env.QUOTAS.calls, 0);
    });
  }

  test("the per-network limit runs before Claude", async () => {
    const client = ok();
    const keys = [];
    const env = stubEnv({ PER_NETWORK: { async limit({ key }) { keys.push(key); return { success: false }; } } });
    const res = await createWorker(() => client).fetch(post({ prompt: MATCH_PROMPT }), env);
    assert.equal(res.status, 429);
    assert.match((await res.json()).error.message, /this network/);
    assert.equal(client.calls.length, 0);
    assert.equal(keys.length, 1);
    assert.ok(!keys[0].includes("203.0.113.7")); // keyed by a hash, not the IP
  });

  test("the daily cap runs before Claude and reads PER_DAY from env", async () => {
    const client = ok();
    const env = stubEnv({ PER_DAY: "2" });
    seedQuota(env.QUOTAS, 2);
    const res = await createWorker(() => client).fetch(post({ prompt: MATCH_PROMPT }), env);
    assert.equal(res.status, 429);
    assert.match((await res.json()).error.message, /today's limit/);
    assert.equal(client.calls.length, 0);
    assert.equal(env.QUOTAS.storage.store.get("daily").total, 2);
  });

  test("PER_DAY falls back to 900", async () => {
    const env = stubEnv({ PER_DAY: undefined });
    seedQuota(env.QUOTAS, 899);
    assert.equal((await createWorker(() => ok()).fetch(post({ prompt: MATCH_PROMPT }), env)).status, 200);
    assert.equal((await createWorker(() => ok()).fetch(post({ prompt: MATCH_PROMPT }), env)).status, 429);
  });

  test("Claude errors reach the app as short messages", async () => {
    const env = stubEnv();
    const client = stubClient(Anthropic.APIError.generate(401, { error: { message: "invalid x-api-key" } }, "invalid x-api-key", new Headers()));
    const res = await createWorker(() => client).fetch(post({ prompt: MATCH_PROMPT }), env);
    assert.equal(res.status, 502);
    const body = await res.json();
    assert.deepEqual(body, { error: { code: 502, message: "AI help is unavailable right now." } });
  });
});
