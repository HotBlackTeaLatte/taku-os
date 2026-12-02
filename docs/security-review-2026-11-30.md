# Security review and fix spec, 2026-11-30

Baseline: `main` at `663cbc10`. Status: **agreed 2026-11-30**; decisions recorded under "Decisions". Implementation on branch `vela/safe-review`.

## Scope and method

This was a read-only review aimed at one question: can a third-party app (UID >= 10000, not platform-signed) reach, use, replace or extract a Taku OS user's keys and secrets, or get root? The review covered exported components, the App Permission Center, native broker and plugin sockets, loopback services, boot-time services, signing, CI, dependencies and agent instruction files.

No repository script, build or test was run. Every finding below was confirmed by reading the code on `main`. Finding 1 was also confirmed against the published REA runtime lock: the shipped launcher has the same hash as the in-repo file. Nothing here has been reproduced on an emulator yet. Every fix must be checked on an isolated emulator before merge (see "Verification").

Areas found clean, so not in the fix list:
- CI triggers and pinned actions; lockfiles resolve only to the npm registry.
- No obfuscated code, bidi or hidden characters; no injected instructions in `AGENTS.md` or skill docs.
- `AgentOpenAccessProvider`, `SystemAiProvider`, `OnboardingProvider` and the provider-side Permission Center check.
- The UID checks on the broker, account and audio sockets.
- Secret file modes (0700 directories, 0600 files) and log hygiene.

## Summary

| # | Finding | Severity | Who can exploit it |
| --- | --- | --- | --- |
| 1 | Root Frida server with no authentication on `127.0.0.1:27042` | Critical | Any app with INTERNET |
| 2 | Preview ROMs signed with public AOSP test keys | High | Anyone who can sideload an APK |
| 3 | Home assistant provider lets `taku.control` apps do `taku.root` actions | High | An app granted `taku.control` |
| 4 | Gemini Live key can be replaced or removed by `taku.control` apps | Medium | An app granted `taku.control` |
| 5 | `taku.root` socket grants are not bound to the app's signing certificate | Medium | A reinstalled app with the same package name |
| 6 | Clock and weather widget providers have no caller check | Medium | Any app |
| 7 | An app can take the `taku-godmode` socket name; clients don't check who answers | Medium | Any app, during a boot or restart window |
| 8 | Permanent Magpie admin key passed to the browser in a URL; port 3430 has no firewall rule | Medium | The browser, or any app that learns the key |
| 9 | Network proxy chosen by package name `com.follow.clash` | Low-Medium | Any app |
| 10 | Loopback DNS resolver open to every app | Low | Any app with INTERNET |
| 11 | Denial of service: socket-name squatting, unbounded broker threads, single-threaded God Mode loop | Medium (availability) | Any app |

---

## 1. Root Frida server with no authentication on loopback TCP — Critical

**Evidence**
- `image/taku-core.mk:31-33` ships `taku-rea-pack`, `taku-rea-provision` and `taku-rea-pack-config`.
- `system/plugins/taku-godmode.rc:21-22` starts `taku_godmode` and `taku_rea_provision` at `sys.boot_completed`, both as root in `u:r:su:s0`.
- `system/plugins/taku-rea-provision:106-108` registers and **enables** `org.taku.rea` on every boot. Enabled providers start when the God Mode host loads (`system/plugins/host/org/taku/plugins/host/PluginManager.java:47-48`).
- The provider command `bin/rea-mcp` runs `bin/start-frida-server`. That script (`examples/godmode/rea-provider/bin/start-frida-server:9`) runs `frida-server -l 127.0.0.1:27042` with no `--token`.
- The published pack `rea-runtime-v5` (lock SHA-256 `19fa72d1…`, pinned in `system/plugins/rea-pack.conf`) lists `bin/start-frida-server` with SHA-256 `b9c33a2a…` and `bin/rea-mcp` with `df5ab0a7…`. Both match the in-repo files byte for byte.
- The only loopback owner-UID firewall rule covers port 3425 (`adapters/magpie-runtime/magpie:21-27`). That script's own comment says loopback "is shared by application UIDs".

**Impact**

Any app with INTERNET can connect to 27042. Through Frida's protocol it can attach to or spawn any process (system_server, the root broker, `org.agentos.assistant`) and run JavaScript inside it as root. That reads every secret on the device:
- AI provider keys under `/data/local/agentos/ai` and Magpie's `providers.json`
- the Codex `auth.json` ChatGPT sign-in
- GitHub tokens
- Fal and Gemini keys

The attacker can also call the broker as UID 0. This affects every device where the first-boot pack download succeeded, whether or not the user ever uses REA.

**Fix spec**
1. Stop auto-enabling REA at boot. `taku-rea-provision` keeps installing the pack and registering the provider, but no longer calls `godmode enable`. On the first boot after the update it disables `org.taku.rea` once (a marker file records that), and from then on leaves whatever state the user or Agent chose. Enabling stays available through `taku-plugin godmode enable org.taku.rea` and the God Mode UI.
2. Replace the pack's launcher with a ROM-shipped one, `/system_ext/bin/taku-rea-mcp`, set as the provider's `mcp.command`. Before starting Frida, it installs an owner-UID chain `taku_frida` for loopback TCP port 27042 (IPv4 and IPv6) that allows only UID 0; REA runs as root under the God Mode host. Fixing it in the ROM means no new pack release is needed.
3. Tie Frida's lifetime to REA: the launcher kills any stale `frida-server`, starts a fresh one, and a watchdog stops it when the REA process exits (the old script used `nohup setsid`, so Frida outlived REA).
4. A Frida auth token is left out: REA's Frida client (`tools/patch-rea-frida.py`) only passes `{address}`. Adding a token is a follow-up for the next REA pack release.
5. Docs: update the REA provider README and the preinstalled REA `SKILL.md` to say REA is off by default, how to enable it, and that only root can reach Frida.

## 2. Preview ROMs signed with public AOSP test keys — High

**Evidence**
- `README.md:15` discloses `userdebug` builds with `test-keys`.
- `image/build.sh:230-231` requires `userdebug`. No `sign_target_files_apks` step exists.
- `scripts/aosp-test-keys.py` fetches the public AOSP `platform.pk8`. Taku system APKs carry the well-known AOSP platform certificate `c8a2e9bc…` (`image/runtime-assets.lock.json:60`, `docs/agent-app-releases.md:16`).

**Impact**
- Every "platform-signed" trust check passes for anyone who signs with the public key. That includes `AppPermissionCatalog.isTrustedSubject` / `isTrustedEnforcementHost`, `TakuCallerAccess`, Memory and the `signature` permissions.
- An attacker can also ship an "update" of a Taku system app (for example `org.agentos.assistant`, which has `sharedUserId=android.uid.system`) that installs over it and runs as the system user.
- On a test-key build, the App Permission Center gives no protection against a deliberately crafted app.

**Fix spec**
- Release ROMs and OTAs get signed with private Taku keys (platform, shared, media, networkstack, releasekey, AVB) through `sign_target_files_apks` in the release pipeline. Developer and emulator builds may stay on test keys but must be labelled as such.
- Keys live outside the repo and CI logs (HSM, or an offline signer reached through the existing sealed cloud-builder path).
- Moving existing devices from the test platform key needs a migration plan. Changing the platform certificate breaks in-place updates of system apps. See Open Decision D1.
- Until then, Settings and the Agent docs should say that keys stored on preview builds aren't protected from deliberately crafted apps.

## 3. Home assistant provider lets `taku.control` apps do `taku.root` actions — High

**Evidence**
- `system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/HomeAssistantProvider.kt:29` gates every method with `TakuCallerAccess.isAllowed(appCtx, callerUid)`, which defaults to `taku.control` (`TakuCallerAccess.kt:32`).
- Behind that one gate:
  - `assistant/ask` (`:102`), `assistant/retry`, `assistant/reply`: submit a prompt to the agent.
  - `assistant/get` (`:77`): returns the reply and transcript.
  - `assistant/draft`: writes the composer draft.
  - `assistant/stop` (`:105`): interrupts the running turn.
  - `system/capture` (`:79`): screenshots the foreground app and sends it for analysis.
  - `assistant/voice-start` and `assistant/live-start` (`:84`, `:116`).
- The Agent gateway puts the equivalent `composer/*` writes, `capture/*`, `interrupt` and `cancelQueued` behind `taku.root` (`system/assistant/src/org/agentos/assistant/AgentOpenAccessPolicy.java:8-30`).
- Same pattern, lower impact:
  - `HomeFeedProvider` `feed/ask-taku` (writes a composer draft only).
  - `OnboardingProvider` `onboarding/cancel-sign-in`; the gateway puts `account/login/*` behind `taku.root`.

**Impact**

An app with only `taku.control` can make the root agent run any prompt and read the answer back, which gives it whatever the agent can do. It can also stop the user's tasks and trigger screen capture and analysis. Home runs as a platform-signed `AGENT_CLIENT`, so it acts on the app's behalf without the gateway's checks.

**Fix spec**
- Add a per-method scope table to `HomeAssistantProvider`, checked before `clearCallingIdentity`:
  - `taku.root`: `assistant/ask`, `retry`, `reply`, `draft`, `release`, `stop`, `system/capture`, `assistant/voice-start`, `voice-continue`, `live-start`, `live-set-mic`, `live-toggle-mic`, `app-build`, `resume`, `choose-prompt`.
  - `taku.control`: UI-only reads and navigation (`get` without transcript fields, `open`, `expand`, `collapse`, `dismiss`, `hint`, `close-input`, `open-conversation`).
  - Whether `assistant/get` returns `reply`, `userText` and `transcript` to `taku.control` callers is Open Decision D3.
- Apply the same mapping to `HomeFeedProvider` `feed/ask-taku` (`taku.root`) and `OnboardingProvider` `onboarding/cancel-sign-in` (trusted only, matching `account/login/*`).
- Extract one shared scope helper (or reuse `AgentOpenAccessPolicy.requiredScope`) so Home and the gateway can't drift apart again.
- Check on an emulator whether `voice-start` or `live-start` can open the microphone without a visible surface. If it can, the method must also require a foreground UI.

## 4. Gemini Live key can be replaced or removed by `taku.control` apps — Medium

**Evidence**
- `system/audio-engine/src/org/agentos/audio/AudioOpenAccessProvider.kt:51` refuses only `SaveFalKey` and `RemoveFalKey` to untrusted callers.
- `saveLiveKey`, `removeLiveKey` and `selectLiveProvider` (`AudioSettings.kt:63,109-110`) are open to any app granted `taku.control` (`:54`).

**Impact**

A `taku.control` app can swap in its own Gemini key and switch Live Talk to `gemini-live`. The user's live audio and history then go to the attacker's Google project. Removing the key also breaks Live Talk. The key itself is never returned (only `masked`).

**Fix spec**
- Treat every credential command as trusted-only: `SaveFalKey`, `RemoveFalKey`, `SaveLiveKey`, `RemoveLiveKey`. Prefer a single `AudioSettingsCommand.isCredential` property over listing commands one by one at the call site.
- `selectLiveProvider` stays under `taku.control`, but switching to a provider that needs a key fails with `LIVE_KEY_REQUIRED` unless the user saved that key.
- Update the preinstalled agent docs for the new `PERMISSION_DENIED` case.

## 5. `taku.root` socket grants are not bound to the app's signing certificate — Medium

**Evidence**
- `system/assistant/broker/org/agentos/lab/AppPermissionPolicy.java:518-534` (`isRootAllowedForCachedOrProbedUid`, used for the broker and God Mode sockets) looks up the grant by package name only. It skips `isGrantValidForApp` (`:188-202`), which compares `certSha256` on the provider path.
- `uidPackageCache` (`:70`, `:455`, `:526-529`) maps UID to package and is never cleared.
- `MODE_YOLO` with `allowRootInYolo` returns `true` for every UID >= 10000 (`:525`).

**Impact**

If a manual `taku.root` grant outlives the app (uninstall, then reinstall), a differently signed app with the same package name, or an app given a recycled UID, can reach the plugin operations: `plugin/install`, `pluginCatalogAdd` with any path, and plugin config writes. That ends in root code execution through an MCP server. The default `deny` mode blocks this.

**Fix spec**
- Resolve the caller's current package and signing certificate on every root-socket check, and require `isGrantValidForApp(grant, app)`.
- Drop `uidPackageCache`, or clear it on `PACKAGE_REMOVED` / `PACKAGE_REPLACED` and validate it against `getPackagesForUid` on every hit.
- Remove a grant when its package is uninstalled.
- `allowRootInYolo`: Open Decision D7.

## 6. Clock and weather widget providers have no caller check — Medium

**Evidence**
- `system/desktop-widgets/clock/src/org/taku/widgets/DataProvider.java:4` and `system/desktop-widgets/weather/src/org/taku/weather/DataProvider.java:4` are exported with no permission, clear the caller's identity and dispatch directly.
- Both apps are platform-signed (`system/desktop-widgets/Android.bp:6,15`). The clock app holds `MEDIA_CONTENT_CONTROL`.
- `WidgetActionActivity` is exported with no permission.

**Impact**

With no grant at all, any app can:
- read other apps' now-playing information (package, title, artist) and the next alarm
- send play/pause/next/previous to another app's media session
- read and change the user's weather location (latitude and longitude) and trigger network refreshes

This breaks the `AGENTS.md` rule that third-party access goes through the App Permission Center.

**Fix spec**
- Capture `Binder.getCallingUid()` before clearing identity.
- Allow UID 0/1000/2000, own UID, platform-signed callers, or a Permission Center `taku.control` grant (`check` call, failing closed). Use the same helper as `TakuCallerAccess`.
- Protect `WidgetActionActivity` with a signature permission, since only the widgets' own `PendingIntent`s should start it. The `agentCommand` strings in responses stay as they are (the shell is trusted).
- Update the agent docs for the new `PERMISSION_DENIED` responses.

## 7. An app can take the `taku-godmode` socket name; clients don't check who answers — Medium

**Evidence**
- `system/plugins/android/org/taku/plugins/host/AndroidServer.java:74` builds `PluginManager`, which starts every enabled provider (REA's health check allows up to 30 s), **before** binding the `taku-godmode` abstract socket.
- init restarts the host every 10 s after a failure (`taku-godmode.rc`).
- None of the clients calls `getPeerCredentials()`:
  - `system/assistant/src/org/agentos/assistant/PluginManagerBridge.java:18-19`
  - `system/plugins/android-ui/org/taku/plugins/ui/PluginActivity.java:25-26`
  - `system/plugins/android/org/taku/plugins/host/AndroidRootTransport.java:13-14`
  - `system/assistant/broker/org/agentos/lab/PluginCli.java:111-112`
  - `system/plugins/host/org/taku/plugins/host/McpBridge.java:285-310`
- By contrast, `NativeClient` and `AssistantAccounts` do check the responder's UID.

**Impact**

An app that binds `taku-godmode` first owns the name for as long as it runs. Clients in the permissive `su` domain (the agent's `taku-plugin godmode mcp` bridge, `PluginCli` in the broker, `AndroidRootTransport`) will connect to it. The app can then:
- feed forged tool lists and tool results to the root Agent (tool and prompt injection)
- capture tool-call arguments
- keep God Mode down

SELinux probably blocks clients in `system_app` / `platform_app` from connecting to a socket an app created. That isn't confirmed on a device.

**Fix spec**
- Every God Mode client checks that the responder's UID is 0 right after `connect()` and refuses otherwise (`GODMODE_UNAVAILABLE`).
- `AndroidServer` binds the socket before building `PluginManager`, and returns `STARTING` until providers are loaded.
- Treat failing to bind as a fatal, logged error. Longer term, use an init-reserved socket (Open Decision D8).

## 8. Permanent Magpie admin key passed to the browser in a URL; port 3430 has no firewall rule — Medium

**Evidence**
- `adapters/magpie-runtime/magpie:41-46` creates `web.key` once and reuses it forever.
- `system/assistant/broker/org/agentos/lab/ModelConnection.java:97-102` returns `http://127.0.0.1:3430/?k=<key>`.
- `system/assistant/src/org/agentos/assistant/AssistantAccounts.kt:19-23` opens that URL with an implicit `ACTION_VIEW`, so the default browser gets it and keeps it in history. Browser history may also sync off the device.
- The code comment calls this a "one-time access link". It isn't.
- Magpie admin is bound to `127.0.0.1:3430` (`taku-magpie.rc:2`), and the key is its only protection: the `taku_ai` chain covers only 3425. The admin API manages provider keys (`ByokProviders` uses `/api/provider/*` with the `magpie_web_3430` cookie).

**Impact**

Any app that learns the key (from the browser's history or sync, or a malicious browser) can read and change Magpie's provider configuration and keys through loopback, without any Permission Center check.

**Fix spec**
- Firewall 3430 to UID 0 and 1000, as is already done for 3425.
- Stop handing the admin URL to a third-party browser; options in Open Decision D4.
- Rotate `web.key` on upgrade (one time), and from then on rotate it whenever an admin session ends or Magpie restarts.
- Correct the misleading comment.

## 9. Network proxy chosen by package name `com.follow.clash` — Low-Medium

**Evidence**
- `image/runtime/start:18-22` writes `http://127.0.0.1:7890` to `/data/local/agentos/network-proxy` if **any** package named `com.follow.clash` is installed, regardless of who signed it.
- The file is written only if it doesn't exist yet, so it stays after that app is uninstalled.
- The broker (`PhoneNetwork.java:14-24`), Codex (`adapters/codex-runtime/codex:18-23`) and Magpie (`magpie:35-39`) send all their traffic through it.
- Port 7890 is unprivileged: any app can listen there whenever FlClash isn't running.

**Impact**

A local app can sit in the path of root traffic. It sees destination hosts, can block or delay requests, and reads any plain-HTTP traffic. TLS protects the content. Whether the `app_process` broker trusts CA certificates the user installed is unclear, and that decides whether the app could intercept TLS.

**Fix spec**
- Remove automatic detection, or limit it to the FlClash release certificate and re-check it at every start: Open Decision D6.
- Remove the stored proxy setting when the matching package is gone or its signer doesn't match.
- Expose the proxy as a documented setting that the user and Agent can read and write (`settings` / `content`), as `AGENTS.md` requires.
- Make sure the broker's Java TLS uses only system CAs.

## 10. Loopback DNS resolver open to every app — Low

**Evidence**

`image/runtime/src/org/agentos/lab/ResolverBridge.java:51-52` is a UDP resolver on `127.0.0.1:53`, running as root. It resolves through root's network and has a pool of 2 workers with a queue of 16. It exists for musl programs (Codex, Magpie) and accepts queries from any app.

**Impact**

It isn't reachable from off the device, so it isn't an open resolver in the internet sense. But:
- An app whose own network is blocked (per-app VPN, firewall, background restrictions) can still resolve names, and can leak data through DNS queries, using root's network.
- Flooding the small pool cuts off DNS for the agent runtime.

**Fix spec**
- Add an owner-UID chain for UDP and TCP port 53 on `lo` that allows UID 0 and 1000 only.
- Rate-limit per peer port and drop when the queue is full (already done).

## 11. Denial of service — Medium (availability only)

**Evidence**
- **Socket-name squatting.** The broker binds `taku-agent-account` and `taku-agent-native` only after user 0 unlocks (`image/runtime/start:10-12`, `TaskBroker.java:148-149`). An app can bind those abstract names first (for example on `LOCKED_BOOT_COMPLETED` / `BOOT_COMPLETED`). The bind error then exits `TaskBroker.main`, and init restarts it every 10 s indefinitely: Taku AI stays down while the app holds the name. The same applies to `taku-audio-config`, `taku-audio-engine` and `taku-godmode` (finding 7). Clients do check the responder's UID, so nothing leaks.
- **Unbounded broker threads.** `NativeBridge.java:114` starts a new thread for every connection with no limit. Each one can read up to 2 MB before checking the caller (`:140-146`), with a 45 s timeout. Any app can exhaust the broker's memory or threads.
- **Single-threaded God Mode loop.** `AndroidServer.java:75-89` handles one connection at a time. Each connection from a UID >= 10000 spawns `/system/bin/content call` with a wait of up to 5 s (`:20-56`), so any app can stall God Mode.

**Fix spec**
- Bind every broker socket before waiting for unlock (bind early, defer handling until storage is ready). Retry with backoff instead of exiting, and log a clear error when the name is taken. Longer term: Open Decision D8.
- `NativeBridge`: a bounded executor (for example 16 workers and a short queue), a per-UID limit on concurrent connections, and the caller check **before** reading the body. Callers that aren't UID 0/1000/2000 get a small pre-auth size limit (for example 64 KB) and a short read timeout.
- God Mode: handle connections on a bounded pool, check the permission directly through Binder instead of spawning `content`, or cache verdicts briefly per UID (revoked on grant change).

---

## Contract and verification requirements for every fix

- **Agent parity (`AGENTS.md`).** UID 0/1000/2000 keep direct access. Every newly restricted method keeps working for the shell and Agent and returns a documented error for third-party apps. Document the new errors and settings in the preinstalled agent docs (`system/assistant/assets/skills/taku-open-access/SKILL.md`, the REA `SKILL.md`, the audio and widget docs).
- **Emulator acceptance per finding.** Use an independently signed probe app (the repo already has `build-open-access-probes.sh` and `PluginOpenAccessProbe`). For each finding, show the probe is denied with mode `deny`, with a `taku.control` grant and, where relevant, with a `taku.root` grant, while shell and Agent still succeed. For finding 1, show that a probe connecting to 27042 is refused. For findings 7 and 11, show that the probe squatting the names no longer causes a spoofed answer or a broker crash loop.
- **Regression tests.** Add unit tests next to the existing policy tests (`AgentOpenAccessPolicy`, `AppPermissionPolicy`, `AndroidServer.isCallerAuthorized`, `NativeBridge.isCallerAuthorized`).

## Proposed order

1. Finding 1 (Frida): ship as a hotfix on its own; includes a new REA pack release.
2. Findings 3, 4, 5, 6: Permission Center scope fixes.
3. Findings 7, 8, 11: socket and loopback hardening.
4. Findings 9, 10: proxy and resolver.
5. Finding 2: release signing, with the migration plan from D1.

---

## Implementation status

Branch `vela/safe-review`. One commit per finding.

| # | Commit | Status | Differences from the fix spec above |
| --- | --- | --- | --- |
| 1 | `461a507f` | Done | No Frida token (REA can't pass one). The fixed launcher ships in the ROM (`/system_ext/bin/taku-rea-mcp`), so no new REA pack release is needed. |
| 2 | — | Split out | Moved to its own PR (`vela/release-signing`) at review request: it needs an OTA upgrade path for devices on test-key builds and outer signature verification before it can ship. Key generation, storage and the reflash notice remain a release-engineering task for the maintainers. |
| 3 | `06ae286f` | Done | — |
| 4 | `b3a2b8be` | Done | No `LIVE_KEY_REQUIRED` for `selectLiveProvider`: with key changes trusted-only, an app can only switch between the user's own providers. |
| 5 | `4a8d9d63` | Done | `allowRootInYolo` stays in the snapshot (always `false`) so the GUI and CLI protocol keep their shape. |
| 6 | `7a6c2066` | Done | `WidgetActionActivity` stays exported: it only opens public launcher intents and sends media keys any app can already send through `AudioManager.dispatchMediaKeyEvent`, and the Agent's documented `am start` path needs it. |
| 7 | `a77a30bc` | Done | Includes the God Mode part of finding 11 (bounded pools, 5 s denial cache). |
| 8 | `d21059ef` | Done | Console in TakuAgent's non-exported WebView activity (D4). TakuAgent gets a network security config that allows cleartext only to `127.0.0.1`. |
| 9 | `9d3728e8` | Done | See D6. |
| 10 | `707ec356` | Done | The guard is best-effort: if iptables fails, the resolver still starts (logged). |
| 11 | `f8719822` | Done | Root and system keep a thread per connection because session streams stay open; only shell and app connections use bounded pools. The audio app's own `taku-audio-engine` socket is not moved. |

**Initial verification (before the cloud/emulator follow-up below):**
- `system/plugins/tests/rea-provision-test.py`, extended for the boot autostart change.
- `AppPermissionPolicyTest` (with a stub `SystemAi`).
- `NativeBridgeSocketTest`, `NativeBridgeRoutingTest` and `NativeBridgeFamilyRoutingTest` (with a stub `WorkspaceTextFiles`).
- The proxy migration logic, run against a fake `pm`.
- `javac` compile checks of every changed Java file against API 36.

**Cloud build and emulator follow-up, 2026-11-30:**
- Commit `671d59523` compiled on the cloud builder for ARM64, including the Kotlin
  Home/Assistant/console code. Audio reused cloud artifacts after all 89 input hashes
  and both output hashes were verified against the checkout.
- Updated components ran on the Android 17 emulator `Taku_PR27_Fresh`. Normal root/ADB
  reads, four ungranted-app read checks, permission-center GUI, audio settings,
  widget display, Magpie's internal console, key rotation and firewall configuration
  were checked. No attack-style testing was performed, as requested.
- This was a component update with runtime mounts, not a flashed ROM. Full-image
  cold boot/before-unlock sequencing, private-key release signing and REA upgrade
  behavior with an installed pack remain unverified. The emulator has no REA pack.
- See the [acceptance report and screenshots](reviews/safe-review-671d5952-2026-11-30/README.md)
  for per-finding scope, results, four follow-up corrections and remaining limits.

**Acceptance follow-up corrections:**
- Finding 1: write the one-time REA migration marker only after disabling succeeds;
  a failed disable now reports failure and remains eligible for retry.
- Findings 7/11: enforce the permission subprocess deadline before reading its output.
  Return `STARTING` immediately during plugin loading rather than holding a worker for
  120 seconds after the client has timed out.
- Finding 9 / D6: only a marked, unchanged automatic proxy is removed. A manual
  override releases the marker. An unmarked legacy value cannot be distinguished
  from an explicit user setting and is preserved for manual inspection; matching
  the default URL alone does not establish ownership. The Agent commands now remove
  the marker when explicitly setting or clearing the proxy.
- Regression coverage uses isolated temporary files, stubbed package/provisioning
  tools and in-memory process/future fixtures. It does not run socket squatting,
  flooding, credential extraction or Frida attachment against the Mac or emulator.

**Code review follow-ups (after `8324414d`, host-verified only):**

| Finding | Commit | Fix |
| --- | --- | --- |
| 1 | `7ac72898` | A fresh install no longer starts the root frida-server during registration (God Mode starts new providers for the MCP handshake): provisioning holds Frida off until REA is switched off. A watchdog stops only the Frida server its own launcher started, so a reload or upgrade keeps the new server. |
| 5 | `bf3152e3` | The provider's `check`, which God Mode uses, applies the same certificate-bound `taku.root` rule as the broker socket. An empty certificate never matches. |
| 8 | `2b10f05d` | Release allows cleartext to `127.0.0.1` and `localhost`; debug builds keep cleartext for Metro through a debug source-set copy of the config. |
| 3 | `69b322a6` | Full Home assistant state is opt-in with `"content":true` (checked as `taku.root`) instead of a second root check, with its audit event and policy write, on every control call. |

Verified: `rea-provision-test.py` (hold during fresh registration, hold removed on failure, stale hold cleared), the launcher's hold path and own-PID cleanup with a fake runtime pack, and `AppPermissionPolicyTest` with new root-through-`check` cases that fail without the fix. Not verified: the Kotlin and resource changes have not been built, and whether the app's `debugOptimized` build type picks up the module's debug resources depends on its variant fallback.

Known limits of the broker startup change (finding 11), kept for now:
- Sockets are bound before unlock but accepted only after broker setup, so clients that connect during boot wait for their own timeout instead of failing at once.
- A failed post-unlock `broker-setup` is logged and not retried until the next boot; before, init restarted the whole service.
- Binding early narrows the squatting window but does not close it: a direct-boot-aware app can bind a name before `sys.boot_completed`. Init-reserved sockets (D8 option B) remove it.

**PR #93 build-input follow-up, 2026-12-01:**

- The Agent APK pin predates the latest security changes. After the concurrent
  main merge, TakuAgent is rebuilt as `0.5.12` / code `24` and its published APK and
  source closure are bound in `image/runtime-assets.lock.json`.
  [Published APK](https://github.com/Taku-OS/taku-os/releases/tag/agent-ui-0.5.12-code24-cb520855),
  source `cb5208558`; the downloaded bytes match the local signed build.
- The Audio source pin was already repaired in `4e1f03a42`. Its original x86_64
  cloud build receipt still matches all 89 compilation inputs. The original APK
  (`0b515a01…`) and bridge (`2b8443b4…`) match the existing lock exactly; restoring
  those cached artifacts makes full `prepare-rom.py` verification pass. The Audio
  lock is retained, rather than replaced with different local compiler output.
  The subsequent `AudioConfigBridge` change is in the Assistant broker, outside
  the Audio Engine APK/source closure, so it does not invalidate this Audio pin.
- Passing: `image/agent_ui.py check`, full Audio `prepare-rom.py`, 18 ROM input
  contract tests, five Audio runtime suites, eight secret-scan tests, Agent
  typecheck and lint. Four verified source-digest false positives have exact
  value-and-path exceptions; different values and other paths remain detected.
- This verifies component builds and the ROM input gates. It does not constitute
  a new cloud ROM build, release-key signing run or emulator security acceptance.

## Decisions

Agreed 2026-11-30. The options considered are kept below each decision for the record.

| # | Decision |
| --- | --- |
| D1 | **A**: sign release ROMs with private keys starting from the next release; preview users reflash. This needs key provisioning in the release pipeline, so it is tracked as a separate release-engineering change. |
| D2 | **A**: REA no longer starts at boot. Frida is reachable only by UID 0 (loopback firewall), and only while REA runs. |
| D3 | **A**: `taku.control` callers get UI state only from `assistant/get`; conversation content needs `taku.root`. |
| D4 | **A, adapted**: Android refuses WebView in system-UID processes, and `org.agentos.assistant` runs as `android.uid.system`. The console therefore opens in a non-exported WebView activity in `org.agentos.agent` (platform-signed, ordinary UID), reached by an explicit intent. Port 3430 is firewalled to UID 0, 1000 and `org.agentos.agent`, and `web.key` is regenerated every time Magpie starts. |
| D5 | **A**: Permission Center `taku.control`. |
| D6 | **A, adapted**: personal builds preinstall FlClash on purpose, so automatic setup stays, but only when `com.follow.clash` is a system package (no other signer can replace it). Automatic values are marked and removed when the system FlClash is gone; explicit settings are untouched. |
| D7 | **B**: remove `allowRootInYolo`; `taku.root` always needs a grant for the specific app. |
| D8 | **A** now (bind early, clients check the responder's UID); init-reserved sockets are a follow-up. |
| D9 | **B**: fix in the next regular release; release notes, no separate advisory. |

### Options considered

**D1. Release signing and migrating existing devices (finding 2)**
- **A.** Sign release ROMs with private keys from the next release on. Existing preview users must reflash with a wipe: one clean break, documented in the release notes.
- **B.** Rotate keys with APK signature scheme v3 key rotation (proof-of-rotation lineage) for system APKs, so existing devices update in place. Platform and shared-UID rotation has edge cases and needs a dedicated emulator OTA test.
- **C.** Keep test keys for previews for now. Add a visible "development build" warning in Settings and Taku AI setup, plus an Agent-readable flag, and plan private keys for 1.5.
- Recommendation: A for the next release, with C's warning shipped right away.

**D2. REA / Frida exposure (finding 1)**
- **A.** Off by default, plus a UID-0-only firewall rule and a token (as specified). REA works once enabled.
- **B.** Off by default with the firewall only; no token (simpler, but relies on `iptables` staying in place).
- **C.** Remove REA from the ROM image entirely and make it an optional plugin download.
- Recommendation: A.

**D3. What `taku.control` callers may read from `assistant/get` (finding 3)**
- **A.** Return only UI state (phase, expanded, visibility). `reply`, `userText`, `transcript` and `draft` require `taku.root`.
- **B.** Keep returning the full session to `taku.control`; only block the write and control methods.
- Recommendation: A. Conversation content is user data at the same level as `composer/read`; consider whether `composer/read` should also be tightened.

**D4. How the Magpie admin console opens (finding 8)**
- **A.** Open it in a system-UID WebView activity inside `org.agentos.assistant`, and firewall 3430 to UID 0/1000. The key never leaves system processes.
- **B.** Keep the external browser, but with a short-lived one-time code that Magpie exchanges for a session cookie. This needs an upstream Magpie change, and 3430 can't be firewalled because the browser is a third-party UID.
- **C.** Remove the "open Magpie console" entry; manage providers only through Taku's own settings and broker operations.
- Recommendation: A.

**D5. Who may use the widget providers (finding 6)**
- **A.** The Permission Center with `taku.control` (as specified).
- **B.** A signature-level permission only (trusted and platform callers; third-party apps can't get it).
- Recommendation: A, consistent with the other Taku providers.

**D6. Proxy detection (finding 9)**
- **A.** Keep auto-detection, but require the FlClash release certificate, and re-check it and its UID at every start.
- **B.** Remove auto-detection; the proxy is set only by the user or Agent through a documented setting.
- Recommendation: B. It's simpler, and auto-configuring proxy routing for root traffic is a risky default.

**D7. `allowRootInYolo` (finding 5)**
- **A.** Keep it as an explicit user choice, but require confirmation on the device (not only from the CLI) and show a persistent warning.
- **B.** Remove it: `taku.root` always needs a grant per app.
- Recommendation: B.

**D8. Long-term protection against socket squatting (findings 7 and 11)**
- **A.** Bind early in each daemon and have clients check the responder's UID (as specified). No sepolicy work.
- **B.** Move to init-reserved filesystem sockets under `/dev/socket` (`socket` lines in the `.rc` files) with owner and mode, plus Taku sepolicy for the domains allowed to connect. This removes squatting entirely, but needs new sepolicy and a decision on how granted third-party apps connect.
- Recommendation: A now, B as a follow-up when Taku gets its own SELinux domains instead of `su`.

**D9. Disclosure for users on released builds (1.4.3 and earlier)**
- **A.** Publish a GitHub Security Advisory after the hotfix ships, with a 1.4.4 hotfix release covering at least finding 1.
- **B.** Fix quietly in the next normal release, with release notes only.
- Recommendation: A. Finding 1 can be exploited by any app on current devices.
