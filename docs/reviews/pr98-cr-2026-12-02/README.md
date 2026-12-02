# PR #98 review follow-up — 2026-12-02

Review: [6131464180](https://github.com/Taku-OS/taku-os/pull/98#pullrequestreview-6131464180).
Source: `5aeaaa76a4d0f18221d3ac42445b9944407f8efb`, including main `3ffeecc8`.

## Connection switch and send reservation

`ComposerOptions.switchConnection()` now holds the same monitor used by
`ComposerState.reserveSubmission()` and `SubmissionOptions.apply()` across the
broker selection RPC and preference update. The generation and catalog are
invalidated before the RPC. A send that reserved first finishes its reservation
before selection starts; a send waiting behind a selection rejects its old snapshot
and prepares again. The lock order remains connection lock, then preference monitor.

A lost selection response may still mean the broker changed mode. That leaves
connection state uncertain: old snapshots are rejected, and the next options read
or send must reconcile the authoritative broker state before proceeding. If that
read fails, no send is accepted. The existing draft and retry behavior are retained.

The new host test runs the production coordinator with a controlled broker transport.
It covers send-first ordering, the exact remote-changed/response-pending window,
stale snapshots, a lost response, unavailable reconciliation and successful recovery.
The response-pending test was run against the pre-fix coordinator and failed with
`send used old preferences while broker select was in flight`; it passes with the fix.
These are deterministic host concurrency tests, not live service or device tests.

## APK source lock

TakuAgent was rebuilt as **0.5.18 / code 30**, above main's 0.5.16 and the already
published 0.5.17. The release uses the public AOSP development platform certificate.

- [Published APK](https://github.com/Taku-OS/taku-os/releases/tag/agent-ui-0.5.18-code30-5aeaaa76)
- SHA-256: `a31920b4661834c1611df15785dff1aeca7b8ac805554d4f01444c1957a9e5cf`
- Size: 65,540,707 bytes
- [Source and artifact receipt](verification.json)

`image/runtime-assets.lock.json` records the release URL, source input hashes,
source commit, version, certificate and APK digest. `python3 image/agent_ui.py check`
passes against the rebuilt APK and merged sources. The published APK was downloaded
again from GitHub and compared byte-for-byte with the local build; they match.

## Verification

| Check | Result |
| --- | --- |
| TakuAgent ARM64 release Gradle build | Passed, including Home Kotlin compilation |
| Assistant APK and Broker build | Passed; Android API check: zero missing references |
| App lint and typecheck | Passed |
| App JS tests | 623 passed |
| Gateway tests | Passed: protocol (201 assertions), composer state, durable submission, Panel context (333 assertions), options, dining send and the new connection regression |
| Native routing tests | Passed: routing 148, family 54, socket 17, task ownership 223; dining broker suite passed |
| Native turn/skills test | 123 checks passed |
| Cross-component task message codes | 3 passed |
| Agent APK lock tests | 8 passed |
| Audio source lock tests | 10 passed; no Audio rebuild was needed |
| Structure and diff checks | Passed |

Two host TaskBroker fixtures were updated for the task-message constants introduced
by this PR, so routing/ownership/skills regressions compile with the production code.

## Scope

No device or full-ROM acceptance was rerun for this review follow-up. The earlier
[emulator report](../1130-bugfix-acceptance-2026-11-30/README.md) and its stated partial
coverage remain historical evidence, not final-head coverage. Deploy the Assistant,
Broker and pinned Agent together to exercise all changes. No account or device data
was included in the release or this report.
