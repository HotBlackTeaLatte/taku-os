# Live foreground-service entry point security review

Scope: `AudioEngineService.ACTION_PROMOTE_LIVE` in PR #88, reviewed against
`c75ad18c8abfc7369d3532c4e12feb84ded0a45f`. The unprotected entry needs changes.
The fix protects the existing service with the existing signature permission
`org.agentos.audio.USE_AUDIO` and requests it in TakuAgent's Home module.
This review does not certify other exported components or device acceptance.

## Findings on the unprotected entry

An ordinary app can explicitly start the exported service without passing the
Messenger `trusted(sendingUid)` check. Android background-start restrictions
are not authorization: a visible activity can attempt the start. Intent extras
are caller-controlled; `onStartCommand` cannot use Binder calling UID to recover
the original app after framework dispatch.

* **The 30-second limit is renewable.** With no `speechSession`, each successful
  dispatch to `promoteLiveForeground` removes and reposts `promotionTimeout`.
  Repeated starts before expiry can keep the notification and started FGS alive.
  If promotion fails entirely, the framework's FGS startup timeout is also a
  possible availability failure; the grace timer is not an authorization check.
* **Existing sessions are not protected from promotion.** `foreground ?: ...`
  reuses the active notification, then unconditionally sets `foregroundMicrophone`
  to true and overwrites `foregroundCamera` / `foregroundProjection` from the
  Intent. Sending both extras false redeclares a camera/projection session with
  only mediaPlayback + microphone; sending them true requests extra types. A
  failed type declaration retries without camera/projection, then without mic.
  These changes also affect a non-Live speech/media session using this service.
  The `speechSession` guard only avoids scheduling cleanup; it does not prevent
  this mutation. Losing a required active FGS type can disrupt capture; the exact
  Android 16 resource/AppOps response needs device verification.
* **No direct capture or session ownership bypass was found in this action.** It
  never calls `runtime.open` or starts camera/AudioRecord. Messenger requests
  still require `trusted(uid)`, configuration authorization and session ownership.
  Declaring an FGS type does not itself grant CAMERA/RECORD_AUDIO or capture pixels.
  This is an availability/state-integrity finding, not evidence of secret recording.
* **An Intent token alone would leave framework operations exposed.** A caller
  could still start the service with an invalid/unknown action, creating started
  state or an FGS startup deadline before application validation, and could call
  `stopService`. With a binding, stop need not destroy the service immediately;
  its effect depends on framework lifecycle. The component permission closes
  these paths before dispatch as well as protecting the known action.

These findings come from the production call paths in `AudioEngineService.kt`
(`onStartCommand`, `promoteLiveForeground`, `releaseUnclaimedPromotion`,
`foregroundTypes`, `videoForeground`, `receiveWithSnapshot`) and the manifest.
They are not a claim that an unsigned APK was run on the Pixel.

## Alternatives

| Option | Assessment |
| --- | --- |
| Signature-protected new promotion service | A service forwarding a start to the engine changes the initiating process and risks the WIU behavior this patch must preserve. Moving capture/FGS ownership into the new component is a larger lifecycle refactor. An unprotected old engine entry must still be closed. |
| One-time IPC token in the Intent | Can authenticate action handling while retaining a direct foreground start, but needs expiry, replay and session/type binding. It does not prevent unauthorized framework starts/stops or FGS timeout state before token validation. More machinery and incomplete protection on its own. |
| Signature permission on the existing engine, separate binding path | **Recommended and implemented.** Android gates starts, binds and stops. TakuAgent still directly starts the same service from its foreground process. Existing assistant already requests USE_AUDIO; Home now requests it. Shell/root already have a separate DUMP-protected receiver which binds within the engine UID, plus a peer-UID-checked socket. No new forwarding service is needed. |
| Accept 30-second cleanup | Rejected: repeatable timeout and active-session type changes exceed a short fake notification. Keep the timer only for abandoned authorized starts. |

The native IPC already accepts only trusted UIDs/signatures. Requiring the same
signature at component entry does not remove an ordinary app's previously
authorized native session path. Policy-mediated GUI/Agent providers are unchanged.
Direct clients must both share the certificate and request USE_AUDIO; update
TakuAgent together with the engine. Root/system and the supported shell CLI
retain their existing paths. Raw shell `am start-foreground-service` against the
engine is not the supported CLI path and may now be denied.

The threat model excludes apps holding the trusted platform signing key. The
reported userdebug ROM uses public AOSP test keys, so a deliberately test-key-signed
APK can join that trust domain. This permission, like the existing Messenger
signature check, is not protection against such an APK; production must use
private signing keys. App Permission Center consent does not grant USE_AUDIO.

Android documents the [service permission's start/bind/stop enforcement](https://developer.android.com/guide/topics/manifest/service-element#prmsn),
[signature permission grants](https://developer.android.com/guide/topics/permissions/defining),
and [foreground / while-in-use start restrictions](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start).
The direct caller path is preserved by this change; actual WIU success is a
device assertion, not something a manifest host test proves.

## Verification

`python3 system/audio-engine/tests/EntryPointSecurityTest.py` checks the actual
manifests: signature-only engine entry, both external native clients requesting
access, DUMP-protected shell bootstrap, and non-exported capture bridge activities.
It fails on the original engine/Home manifests and runs in `audio-engine/test.sh`.
`tests/local-socket-policy.test.py` executes the production socket UID guard on
the host. Neither test simulates Android PackageManager or ActivityManager.

Device acceptance must use an **ordinary app signed with a different key**,
even on the test-key ROM; `adb shell am ...` is not an ordinary-app negative test.

1. Install updated engine and TakuAgent together. Verify TakuAgent/assistant hold
   USE_AUDIO; the test app requests it but is denied. From a visible test activity,
   try `startService`, `startForegroundService`, `bindService`, and `stopService`
   against the explicit engine component. Try PROMOTE_LIVE with every camera /
   projection combination and an unknown action. Each call must fail before
   engine dispatch (SecurityException); no new notification, started state or
   delayed engine crash. Repeat while idle and during a live camera/screen session.
2. During the active-session attack checks, compare `dumpsys activity services`
   foreground types and `assistant/live-get`; capture and the existing session
   must continue. Repeated denied starts must not extend idle foreground lifetime.
3. From foreground TakuAgent, start Live and switch off → screen → camera → off.
   Verify mic/camera work and inspect WIU denial / FGS errors on Android 16. Cover
   the existing camera permission bridge and the MediaProjection consent path on
   a build without CAPTURE_VIDEO_OUTPUT. The permission does not bypass WIU rules.
4. Exercise native assistant binding, Home dictation/reading and the existing
   `node sdk/cli/taku.mjs call audio.capabilities --transport adb --serial SERIAL`
   shell/root CLI path. Reject an authorized Live open (e.g. missing key),
   and separately abandon a promotion before open: notification/service cleanup
   must still occur, with the abandoned case bounded by the existing 30 seconds.

No credentials, microphone data or screenshots are needed in test logs. No OTA
installation, PR readiness, merge or release is authorized by this review.
