# EchoFlow AI relay (`echoflow-ai`)

Optional Gemini or Claude advice for the startup Android app. This Worker is separate from the hackathon
relay (`echoflow-relay`); that separate Gemini relay is untouched. Structured matching, local
mocks and Android integration are implemented. Six hand-issued install tokens protect paid calls; one SQLite-backed Durable Object reserves daily quotas atomically.
These changes are local and have not been deployed or provisioned.

## Modes and switches

- `AI_ENABLED=false` is the default and the paid-call kill switch for **both endpoints**. Only
  the exact value `true` enables REAL mode, which also requires the Worker secret
  for the selected provider, an `INSTALL_TOKEN_SIGNING_KEY` Worker secret and a valid beta install
  token. No signing/provider key belongs in the app or repository.
- `AI_PROVIDER` selects `gemini` (default when unset) or `claude`. Unknown values and missing
  provider keys return 503 "AI help is being set up." before quota reservation. Gemini uses
  `GEMINI_API_KEY` and `GEMINI_MODEL=gemini-flash-lite-latest`; Claude uses
  `ANTHROPIC_API_KEY` and retains its existing models. Configure secrets only through Wrangler:

  ```powershell
  npx wrangler secret put GEMINI_API_KEY
  # Only needed when AI_PROVIDER=claude:
  npx wrangler secret put ANTHROPIC_API_KEY
  ```

- `MOCK_MODE=false` is the default. Enable it locally with `wrangler dev --var MOCK_MODE:true`
  or a gitignored `.dev.vars`. Mocks never inspect a key or construct an SDK client, even when
  AI is enabled. They work with `AI_ENABLED=false`.
- Mock request URLs must use `localhost`, `127.0.0.1`, or `[::1]`. Public, LAN and lookalike
  hosts receive 403. Forwarded-host and Host headers cannot override this check. Bind local
  development to `127.0.0.1`.
- Both endpoints require `x-echoflow-client: 1`. This marker is **not authentication**.
  Both REAL endpoints also require `x-echoflow-install-token`; loopback mocks do not.
  Tokens are issued privately and stored only on the device.

The existing network limit (15/minute) and global daily cap (`PER_DAY=900`, UTC day) apply to
both modes and endpoints. REAL mode also has `PER_INSTALL_PER_DAY=25`, shared across both
endpoints per signed install identity. The `QUOTAS` binding routes every reservation to the
same `DailyQuotas` object, named `shared-daily-quotas`. A storage transaction checks both caps
and commits both counts together before provider work; concurrent requests cannot overwrite
each other's increments. Rejected requests do not consume either daily count. Admitted
attempts still count if the provider fails or the client disconnects; there are no refunds.
Loopback mocks reserve only the global count and never require a token.

Missing/broken/corrupt storage, bad limits and unconfirmed or malformed reservations fail
closed. The Worker stops waiting for quota admission after one second and never constructs
a provider client for a late response. A timed-out reservation might still consume an attempt
on the object; this is conservative accounting, not a provider call. Provider deadlines and
the Android fallback remain unchanged. The object keeps only the latest UTC day's counts,
replaces them on rollover, and schedules idle cleanup two days after the last admitted
attempt. Cleanup alarms may be delayed. Daily request caps are not currency spending caps;
provider input/output costs and platform usage still matter. Paid calls remain off by default.

Wrangler declares the SQLite binding and `daily-quotas-v1` migration. Workers KV (`COUNTS`)
is no longer used. Old KV counts are not imported. For any future cutover, keep paid calls
off until a new UTC day starts; changing the coordinator name, deleting its storage or creating
a replacement namespace would reset counts. Preserve the object identity across upgrades.
Quotas are enforced per token by the Worker.

The Worker emits no application logs, disables SDK logging, and returns fixed error messages.
Neither commands, provider replies, screen content nor raw thrown errors are logged or stored.
Only the UTC day and quota counters keyed by hashed install IDs are persisted.

## POST /match

Requires `Content-Type: application/json`. The complete UTF-8 body is capped at 32 KiB, including
streamed bodies without a truthful Content-Length. Unknown fields are rejected.

```json
{
  "command": "order two pizzas",
  "lessons": [
    {
      "lesson_id": "pizza",
      "name": "Order pizza",
      "params": [{ "name": "qty", "type": "integer" }]
    }
  ],
  "safety": { "screen": "SAFE" }
}
```

The command is 1–1000 characters; the catalog contains 1–50 lessons with unique IDs (up to 128
characters), names of 1–256 characters and up to 16 unique parameter definitions per lesson.
Parameter names start with a letter and contain only letters, digits or underscores (up to 32
characters); prototype-related names are disallowed. Types are `string` or `integer`.

Only the explicit safety verdict `SAFE` is accepted. Payment, OTP, login, password, cart,
checkout, unknown and missing verdicts receive 403 **before** counting or provider work. The
relay trusts the caller's verdict; Android performs the fresh sensitive-screen check locally.
Screen snapshots and labels are not accepted by this endpoint.

Successful response:

```json
{ "lesson_id": "pizza", "params": { "qty": "2" }, "confidence": 0.75 }
```

No match is `{ "lesson_id": null, "params": {}, "confidence": 0 }`. Replies may contain only
these three fields, an ID from the submitted catalog and parameters declared for that lesson.
Values are strings of 1–256 characters; integers must be digit strings from 1 to 9999.
Confidence must be finite and between 0 and 1. Missing parameters remain missing for the app
to resolve locally. Advice must still pass local decisions and safety checks.

Mocks use deterministic keyword overlap against lesson names, ignoring filler words,
quantities and `{slot}` placeholders, with simple plural normalization. They require overlap
of at least 0.3 and a 0.15 margin over the next candidate, cap confidence at 0.75 and return no
match for negated or ambiguous commands. Only a declared integer `qty` is extracted, when
exactly one quantity appears. Other parameters are left empty.

With `AI_PROVIDER=claude`, REAL matching uses the standard Anthropic SDK POST to `https://api.anthropic.com/v1/messages`
with `x-api-key`, `anthropic-version: 2023-06-01`, JSON content type, fixed `claude-haiku-5-5`,
512 max tokens, low effort and a JSON-only system prompt. SDK retries and provider fallbacks
are disabled. A 3-second deadline aborts the call and returns 504; late answers are ignored.
One enclosing code fence is stripped before strict parsing. Invalid JSON, unknown IDs,
undeclared parameters and unfinished replies return 502. Provider 429/529 return 429.

With Gemini, both endpoints POST to the Google `v1beta/models/{GEMINI_MODEL}:generateContent`
REST API, passing the key only in `x-goog-api-key`, never the URL. The same system and user
text and token budgets are sent with temperature 0. `/match` keeps the same hard 3-second
deadline and strict parser; any finish reason other than `STOP` returns 502. There are no
retries. Google 429 maps to the existing busy response; other HTTP errors return generic 502.

All errors use `{ "error": { "code": 403, "message": "..." } }`. The app should use its
on-device fallback on non-200, malformed JSON, a null match or insufficient confidence.

## POST /generate compatibility

The original `{ "prompt": "..." }` contract and
`{ "candidates": [{ "content": { "parts": [{ "text": "..." }] } }] }` response remain supported.
The same three EchoFlow prompt prefixes, 30,000-character prompt limit and 10-second timeout
are preserved. Claude retains its existing SDK beta fallback behavior. Its legacy model defaults to
`CLAUDE_MODEL=claude-haiku-5-5`, with 64 max tokens for the connection test and 1,024 for recovery
and legacy command matching. The body has a 256 KiB streaming cap. REAL calls also require
the `AI_ENABLED=true` switch. Gemini returns the same app envelope, maps safety blocks to
502 declined and `MAX_TOKENS` to 502 cut off, and aborts timed-out calls with 504.

Legacy callers can omit `safety` until Android changes land; supplied verdicts must be `SAFE`.
Mocks return `{ "ok": true }` for the connection test, a wait suggestion for recovery, or a
null flow match, inside the original envelope. Keyword matching uses the structured `/match`
endpoint. Android sends matching through `/match`; recovery and settings tests use `/generate`.

## Local tests and five curl examples

```powershell
cd C:\dev\echoflow-app\relay
npm ci
npm test
npx wrangler dev --local --ip 127.0.0.1 --var MOCK_MODE:true
```

`npm test` runs unit tests with stubbed SDK and Gemini fetch transports and a bundled Miniflare/workerd test
using explicit synthetic bindings, local SQLite-backed Durable Objects and rate limits.
It does not load `.dev.vars` or secrets and blocks outbound networking. Tests cover concurrent
global/per-install admission, shared endpoint and renewed-token quotas, UTC rollover, atomic
rollback, corrupt storage, idle cleanup and a complete local runtime restart with persisted
counts. The test tools are pinned to the versions already used by Wrangler. No deployment
command or real provider request is needed. Persistence-test databases stay in a newly
created `echoflow-phase8-quotas-*` directory under the OS temporary folder.

In a second PowerShell terminal, define the request and headers once:

```powershell
$url = 'http://127.0.0.1:8787/match'
$headers = @('-H', 'Content-Type: application/json', '-H', 'x-echoflow-client: 1')
$request = @{
    command = 'order two pizzas'
    lessons = @(
        @{ lesson_id = 'pizza'; name = 'Order pizza'; params = @(@{ name = 'qty'; type = 'integer' }) }
        @{ lesson_id = 'music'; name = 'Play music'; params = @() }
    )
    safety = @{ screen = 'SAFE' }
}

# 1. Deterministic match: pizza, qty=2, confidence=0.75.
$request | ConvertTo-Json -Depth 8 -Compress | curl.exe -sS -i $url @headers --data-binary '@-'

# 2. Unknown command: null lesson, empty params, confidence=0.
$request.command = 'check the weather'
$request | ConvertTo-Json -Depth 8 -Compress | curl.exe -sS -i $url @headers --data-binary '@-'

# 3. Four-second reply: curl's three-second timeout expires (exit code 28).
$request.command = 'order two pizzas'
$request | ConvertTo-Json -Depth 8 -Compress | curl.exe -sS -i $url @headers --max-time 3 -H 'x-echoflow-mock-delay-ms: 4000' --data-binary '@-'

# 4. Simulated provider failure: 502 with a fixed error envelope.
$request | ConvertTo-Json -Depth 8 -Compress | curl.exe -sS -i $url @headers -H 'x-echoflow-mock-error: 502' --data-binary '@-'

# 5. Sensitive screen: 403 before matching or counting.
$request.safety.screen = 'PAYMENT'
$request | ConvertTo-Json -Depth 8 -Compress | curl.exe -sS -i $url @headers --data-binary '@-'
```

Local mock controls: `x-echoflow-mock-delay-ms` accepts 0–10000; `x-echoflow-mock-error` accepts
429, 502 or 503; `x-echoflow-mock-reply: invalid-json` deliberately returns malformed JSON with
status 200. Controls work on both endpoints and are rejected outside mock mode. The slow
control intentionally exceeds the app's three-second command deadline for Phase 2 testing.
