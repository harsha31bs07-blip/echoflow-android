# Android relay integration, Phase 2

Command matching without a Gemini key now uses `POST <relay>/match`. The request contains only
`command`, `lessons` (flow ID as `lesson_id`, saved name and slot name/type definitions), and
`safety: {screen: "SAFE"}`. It includes no saved examples, taught slot values, application
metadata, replay steps or screen content. Numeric slots become `integer`; other slots become
`string`. Returned `lesson_id` maps to `flowId` and `params` to `slots`.

The app checks a fresh accessibility capture before command matching, immediately before AI
matching, and after the AI wait. It blocks payment, OTP, login, password, checkout and cart
screens, missing captures or packages, unreadable/loading content, truncated captures and
withheld children. It does not substitute an older cached screen when a fresh capture fails.
A previous guard trip must be explicitly resumed with "continue" on a safe screen. Stop and
other meta commands remain available. Exact matches are also blocked on unsafe screens.
The app's own screen is excluded by the existing capturer; if no readable underlying app
screen is available, matching hands control back to the user.

Matching and recovery share `AiScreenPolicy` in `core`. Visible progress indicators also
block requests, even when other labels are readable. Recovery captures on the service's
capture thread before requesting advice and again after the wait, publishing those captures
for action gating. Missing captures never reuse cached content for AI. Changes to the app,
activity, screen dimensions or captured application elements discard the old advice; a later
request may use the new safe screen. General replay action rules remain separate so taught
safe cart navigation stays on-device.

Relay command matching has a three-second deadline, cancels the socket on timeout and ignores
late answers. Non-200 replies, network errors, null matches, invalid JSON, extra fields,
unknown IDs or parameters, nonfinite confidence and confidence below the local decision
layer's unknown threshold (0.45) retain the original on-device candidates. A valid AI match
still passes through `IntentMatcher`, `DecisionLayer`, replay and `ActionGateway`/`SafetyGuard`.
Screen changes during the wait discard all candidates. Exact/template matches on safe screens
skip AI. Code fences are stripped before strict parsing, and replies are bounded.

Application logs do not include utterances, slot values, AI recovery replies, question/choice
text, speech text, taught screen labels, action text or raw command/replay exceptions. Speech
diagnostics retain character counts in all build types; status and voice answers remain intact.
Run-history storage is unchanged.

## Beta install tokens (Phase 3 lite)

Both paid relay endpoints now require a hand-issued install token. Paste it under Advanced,
save it privately on the phone, and leave the Gemini key empty to use the relay. Tokens are
never APK fields and are not redisplayed after save. They go only in
`x-echoflow-install-token` on relay requests; both relay clients refuse redirects. The pasted
Gemini-key path and its payload remain unchanged and receive no install token.
Authentication failures retain the local fallback. Loopback mocks still need no token.
Tokens are issued privately; the Worker enforces per-token quotas.

## Local debug setup

The following commands are for manual testing. The implementation checks used a temporary
source-only copy without `local.properties`, keys or generated artifacts, so existing signing
and provider settings were not loaded.

```powershell
# Run the existing Worker locally, with paid calls disabled.
cd C:\dev\echoflow-app\relay
npx wrangler dev --local --ip 127.0.0.1 --var MOCK_MODE:true --var AI_ENABLED:false

# In a second terminal, build the Android debug variant.
cd C:\dev\echoflow-app
.\gradlew.bat :app:assembleDebug '-Pechoflow.debugRelayUrl=http://127.0.0.1:8787'
adb reverse tcp:8787 tcp:8787
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

The override is optional, belongs only to the debug variant and accepts only
`http://127.0.0.1:8787` or `http://localhost:8787`. Debug resources permit HTTP only for those
loopback hosts; the client additionally restricts the port. The release variant ignores the
override and accepts only HTTPS relay URLs. Main/release manifest and network resources are
unchanged. Android's [domain configuration rules](https://developer.android.com/privacy-and-security/security-config)
are applied through `src/debug`, so the local exception is absent from release builds.

A pasted Gemini key takes priority over the relay. Use a debug build and app with no selected
Gemini key to test mocks. Invoke a paraphrase while a readable non-sensitive app screen is
visible; exact/template matches remain local. The mock is intentionally conservative and
normally needs confirmation. Its delay/error headers are documented in `relay/README.md` for
curl testing; automated Android tests inject equivalent slow and failing transports.

## Existing pasted-Gemini-key path (payload unchanged)

A pasted key overrides a build-time Gemini key and bypasses the relay for matching, recovery
and the connection test. Destination:

```text
POST https://generativelanguage.googleapis.com/v1beta/models/<GEMINI_MODEL>:generateContent
Content-Type: application/json
x-goog-api-key: <key selected on the phone>
```

The committed model default is `gemini-flash-lite-latest`; a build can override it. No local
properties or actual key/model settings were inspected. The key is in the header, not the
URL or prompt. JSON body:

```json
{
  "contents": [{ "parts": [{ "text": "<prompt>" }] }],
  "generationConfig": { "responseMimeType": "application/json", "temperature": 0.0 }
}
```

There is no explicit Gemini output-token limit. The prompt is one of:

- **Command matching:** instructions plus the spoken/typed command (double quotes replaced
  with single quotes) and every saved flow's `id`, `app` (app label or package), `template`,
  first five `examples`, and `slots` strings formatted as `name (text|number, e.g. taughtValue)`.
  These command/catalog fields are not redacted. No screenshots, screen labels or replay steps
  are sent for matching. The existing Gemini command deadline is 2.5 seconds. Phase 2's local
  screen gate now precedes either provider path; the pasted-key payload itself is unchanged.
- **Recovery:** `RecoveryPrompt.build()` includes the filled task/template, filled stuck-step
  description, step number/total, app label, taught target description when present, filled
  next-step description when present, last eight tried-recovery messages, and up to 80 visible
  screen items. Each item has an index, class/type, label (at most 80 characters), short view ID,
  top/middle/bottom position and tap/text-box/scroll/pop-up/no-effect flags. Snapshot redaction
  drops editable/password field text and content descriptions, masks digit runs of four or
  more and masks emails. Static hints are retained with the same masking. It
  does **not** redact task, step, target, next-step or tried-message strings; those can contain
  filled slot values. No images are sent. Recovery keeps its existing 10-second Gemini wait
  and the replay engine's local safety gates.
- **Connection test:** only `Reply with JSON only: {"ok": true}`, with the existing 10-second
  Gemini wait.

No Gemini payload fields, endpoint, headers, model selection or generation settings were
changed in Phase 2. Its existing HTTP/coroutine implementation is retained. With no key,
recovery and connection tests still use the legacy relay `/generate` envelope and 10.5-second
wait. No provider was contacted during verification.

## Regression checks

```powershell
.\gradlew.bat :core:test :app:testDebugUnitTest :app:testReleaseUnitTest :app:assembleDebug
```

Tests use synthetic fixtures, coroutine virtual time and a loopback
[MockWebServer](https://github.com/square/okhttp/tree/parent-4.12.0/mockwebserver).
They cover request mapping, fallback and exact-match bypass, three-second timeout and parent
cancellation, sensitive/unknown screens and explicit resume, late unsafe screens, strict
reply parsing, HTTP request headers, oversized replies, redirects, blocking-socket cancellation,
debug/release URL restrictions and log hygiene. They execute no Gemini or Anthropic calls.
Device accessibility/voice behavior and a phone-to-Worker `adb reverse` session require manual
review; the JVM tests do not establish those device behaviors.

Phase 2 verification: 20 tests passed in each of the debug and release variants; the unchanged
core suite's 203 passing results were reused from Gradle's cache. Debug APK assembly succeeded.
Generated variant configuration confirmed that the local override was present only in debug,
and the merged release manifest contained no debug network exception or cleartext enablement.
