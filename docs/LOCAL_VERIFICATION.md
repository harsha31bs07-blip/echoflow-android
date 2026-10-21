# Local verification and lint follow-up

Phase 7, 10 October 2026. These changes do not deploy the app, relay or website.

## Device helpers

`scripts/run.ps1` requires one authorized device, the main user profile, a running debug EchoFlow process, and no unfinished command in the available log history. It reads only that process's `EchoOrchestrator` log and accepts these metadata-only messages:

```text
command event=start id=<number>
command event=ask id=<number>
command event=run id=<number> status=<RunStatus enum>
command event=end id=<number>
```

The markers are debug-only. They contain no spoken command, lesson name, parameters, answer, recovery text or screen content. The runner snapshots existing events, follows the newly started command ID, ignores stale completion messages, and sends each explicitly supplied answer once. It prints only question notifications and the saved run-status enum. An `end` marker means the command lifecycle ended; it does not prove the requested task succeeded. `HALTED` and `CANCELLED` still require investigation. No recorded run status is reported explicitly.

The legacy `-NoRun` switch is accepted for existing callers; both paths now wait for command completion rather than the first speech callback. `-KeepApp` avoids the initial Home key. On timeout, the runner requests EchoFlow Stop and reports that completion was not verified. It cannot prove the app received Stop if ADB disconnected. If the process restarts or the log buffer loses relevant markers, verification can time out; missing evidence is never treated as success.

Run only approved, harmless commands after setting up the debug APK with the local mock relay and leaving any Gemini key unset. These helpers do not configure AI or check saved key values. Review each answer before passing `-Answers`; an affirmative answer can start teaching or a replay. No script should be used to operate payment, login, password, OTP or checkout controls.

`scripts/install.ps1 -ApkPath <debug APK>` installs a prebuilt APK using `adb install -r`. Omitting `-ApkPath` retains the manual build shortcut. Build/installation failures stop the script. It does not change accessibility-service lists, microphone grants, power settings or app data. Enable EchoFlow accessibility yourself if Android disables it after installation. Never resolve a signature conflict by removing an existing app.

`scripts/echo.ps1 log` prints only the whitelisted lifecycle/status metadata. Its explicit `snap`, `find`, `tap` and `shot` commands remain manual debugging tools that can expose or interact with another app's screen; they are not used by the verification runner or offline tests.

The old V8 device drivers and `scripts/emptycart.ps1` now stop immediately. They used obsolete package/scratch paths, content-bearing speech logs, destructive resets and automated cart changes. Previously saved recordings and their offline composition scripts are unchanged. A tester must remove any cart items themselves.

## Offline script checks

```powershell
powershell -NoProfile -File .\scripts\tests\LocalScripts.Tests.ps1
```

The checks use a fake ADB script and empty fake APK under TEMP. They never invoke real ADB, Gradle, a provider or a phone. Coverage includes forbidden cleanup/settings operations, PowerShell parsing, metadata filtering, shell quoting, stale events, duplicate questions, timeout Stop, busy commands, device/profile mismatches and install failures. Temporary fixtures remain under TEMP.

## Android lint decisions

Baseline: 42 warnings, zero errors after Phase 6.

| Finding | Baseline count | Phase 7 treatment |
|---|---:|---|
| InlinedApi | 8 | Guard supplied-audio extras and exported receiver flags with API 33, and shade dismissal with API 31. Supplied audio was already factory-gated to debug/API 33; the local attach guard makes that requirement explicit. API 30–32 use the legacy receiver overload, with a narrow `UnspecifiedRegisterReceiverFlag` suppression on that private helper because those versions have no exported-state flag. The explicitly exported ADB hook remains debug-only. |
| DataExtractionRules | 1 | Add explicit Android 12+ exclusions for all supported app-data domains in both cloud backup and device transfer, keeping `allowBackup=false` and setting `fullBackupContent=false` for older devices. This protects private preferences, lessons and history during transfer as well as backup. The rule structure has a regression test; an actual OEM transfer has not been tested. |
| DrawAllocation | 1 | Use the float-coordinate `drawRoundRect` overload instead of allocating `RectF` on each animation frame. |
| SwitchIntDef | 1 | Explicitly ignore accessibility events other than the two teaching event types already handled. |
| StaticFieldLeak | 1 | Narrow suppression on the process-wide Orchestrator property: its context is `applicationContext`, voice is obtained through the currently attached service, and detach clears the service/gateway. This is not a heap-profile verification of every runtime reference. |
| ClickableViewAccessibility | 1 | Narrow suppression on the drag listener: taps return false to View's normal click/long-click handling; consumed drags must not synthesize clicks. Calling `performClick` there would duplicate the existing tap. Device screen-reader behavior remains untested. |
| ObsoleteSdkInt | 3 | Remove the tile's redundant API 29 subtitle guard. The API 26 autofill guard and `mipmap-anydpi-v26` folder remain harmless cleanup items for minSdk 30. |
| SetTextI18n | 24 | Retain visible warnings. The current UI is English-only; resource extraction/localization is deferred before multilingual support. No global suppression. |
| UnusedAttribute | 1 | Retain `isAccessibilityTool`: Android 31+ uses it; Android 30 ignores the attribute. |
| UnusedResources | 1 | Retain the unused mint color as a cosmetic resource cleanup item. |

Verified remaining warnings: 28 (24 localization, one API-specific attribute, two redundant SDK/resource declarations, one unused color), with zero lint errors. Remaining warnings are not claimed to have been fixed.

The existing Kotlin deprecation warnings for status/navigation bar color setters in `Kit.kt` and Gradle's deprecation notice are separate from the lint count; this phase does not modernize those APIs or upgrade build tooling.

API 30/31/33 behavior, drag gestures and backup/transfer behavior still need separately authorized device checks. Local compilation, JVM tests and lint do not replace those checks. Release network policy is unchanged.

## Phase 8 relay quotas

`npm test` in `relay/` passed 90 tests, with zero failures, cancellations or skips. The concurrency regression first reproduced the old KV bug: 60 simultaneous requests were admitted against a global cap of 7. With atomic reservations, the local SQLite/workerd runtime admitted exactly 7 of 60 requests across six hashed identities, and exactly 2 of 40 requests against one install's cap of 2. Counts survived a complete runtime shutdown/restart using a dedicated TEMP database.

Offline tests also cover shared matching/recovery quotas, renewal without reset, UTC rollover, rollback on storage/alarm failures, corrupt state, delayed cleanup alarms and late quota responses. The committed TOML was parsed separately to verify the SQLite binding/migration, disabled defaults, daily caps and unchanged network burst limit. Existing matching, recovery, kill-switch and safety tests still pass. No secret files or real provider networking were used. Miniflare blocks outbound requests; SDK tests inject fake transports.

Phase 8 changes relay quota storage and its documentation only; Android checks were not rerun because app/core code is unchanged. Cloud namespace provisioning, real network latency, provider cost evaluation and any deployment remain untested. Daily caps bound admitted attempts, not money; stolen-token/device-binding and individual-revocation risks remain. See `relay/BETA_TOKENS.md` for cutover and storage-identity precautions.

## Phase 7 validation

The final offline Gradle run used a clean committed-source TEMP copy with only this phase's Android source/tests overlaid, no `local.properties`, and empty generated Gemini key fields in both variants. `--rerun-tasks --no-build-cache` executed all 81 actionable tasks. Core: 243 passed; app debug: 61 passed; app release: 61 passed; zero failed/skipped tests. `assembleDebug` and `lintDebug` passed. The 15 offline script checks passed. No phone was operated and no provider API, deploy, merge or push was performed.
