# Power-key Live: development verification

Source change: `e368ddd1` on `feat/live-mode-moss-live`. The separate wake-settings
parser fix is `21c51e90` on `feat/always-on-kws-wake`. Both are intended for the
Pixel acceptance branch, without merging either feature to main.

## Android 17 while-in-use microphone prerequisite

The disposable `CON448_API37_FIXED` AVD used SDK Emulator 37.3.10, hardware GPU
(`-gpu host`, AMD RADV RENOIR), and Google APIs x86_64 API 37. Fingerprint:
`google/sdk_gphone64_x86_64/emu64xa:17/CE2A.260420.051.A3/16571990:userdebug/dev-keys`.

The probe under `system/agent-app/modules/taku-home/tests/system-live-device`
was selected through the standard assistant role. `power_button_long_press=5`
and `input keyevent --duration 1500 KEYCODE_POWER` dispatched invocation type 6.
The initial nonvisual VoiceInteractionSession probe started a separate microphone
FGS before hiding. That result alone did not cover production admission timing;
the delayed follow-up below supersedes that timing claim. Neither package has a shared/system UID or privileged microphone exemption.
Only normal RECORD_AUDIO runtime permission was granted; no appops/WIU bypass
was applied. The locked case used a disposable test PIN and real keyguard.

| Case | Invocation | Engine UID | Recording state | Samples | Peak | Active config | Silenced |
| --- | --- | --- | --- | --- | --- | --- | --- |
| Unlocked, Settings opened | 6 | 10234 | 3 | 32000 | 8 | true | false |
| Locked | 6 | 10234 | 3 | 32000 | 8 | true | false |

Raw observations are in `wiu.log`. The corrected AVD's crash buffer contained
two earlier startup failures (SystemUI telephony `DeadObjectException` at 16:44
and Google Play service disconnection at 16:45), before the 16:47 probe runs.
No probe-process failure was present; SurfaceFlinger remained PID 505. The first AVD was invalid: command-line tools
19.0 wrote `target=android-0` for API 37.0 and the guest crashed in
`RegionSampling / mapper.ranchu / hasReadColorBufferDma`. Recreating with tools
22.0 produced `target=android-37.0` and removed the crash, without graphics
workarounds or changing Android permission behavior. Test AVD and its dedicated
Xwayland process were stopped after collecting the result.

This demonstrates platform admission and readable, unsilenced microphone PCM.
The tiny peak is not speech-quality or acoustic-AEC evidence. The probe does not
include the Taku broker, real Live provider, capsule, screen sharing, or full
AssistantSession path, so it is not full Taku end-to-end acceptance.

## Local checks

- Wake-settings host test: real `AudioConfigBridge` validates Boolean/array input,
  round-trips settings to disk, and leaves stored bytes unchanged after malformed
  types, unsupported keywords and empty arrays are rejected.
- Five `SystemAssistantRouteTest` JUnit cases passed against the actual compiled
  release module: power type 6, ordinary hardware, navigation precedence, menu
  hold and permission routing. The Gradle debug test attempt was cancelled during
  a slow debug-artifact download; it is not counted as a passing test run.
- LiveTalk host suite and added policy/fresh-session/video/late-callback/promotion
  rejection tests passed on the feature branch; capsule payload tests passed,
  including locked caption/task redaction and Stop-only actions.
- Agent lint/typecheck and x86_64 release assembly passed. The signing step was
  rerun successfully with JDK explicitly on PATH after the local Java shim failed.

Per the approved review plan, full Taku acceptance will run on Pixel 9 after
review and OTA packaging; no additional ARM64 emulator image is being built.
Outstanding acceptance includes: actual
SystemAssistantSession/AssistantSession start/stop, pending-start cancellation,
capsule/Open/Stop, glow, automatic provider screen sharing, locked D3/unlock,
provider and policy rejection, and navigation gesture regression. Android 17
stock-emulator results above do not substitute for those checks. Pixel OTA
packaging still requires the requested independent 0 Blocker / 0 Major review.

## Review follow-up: hidden session and delayed promotion

Source fix: `3cac103b` on the Live feature; integrated as `c3219401`.
The corrected probe calls `hide()` first, then schedules the separate-UID FGS
after 3000 ms. This models the production ordering around asynchronous settings,
thread creation and voice release, without keeping a visible session or Activity.
All four runs used real power-button invocation 6 on the same API 37/hardware-GPU
isolated AVD described above. `dumpsys voiceinteraction` confirmed `mShown=false`;
the ordinary engine UID remained 10234. No permission/appops bypass was used.

| State | Measured delay after hide | Samples | Recording | Silenced |
| --- | --- | --- | --- | --- |
| Unlocked / Settings, run 1 | 3429 ms | 32000 | state=3, config=true | false |
| Unlocked / Settings, run 2 | 4107 ms | 32000 | state=3, config=true | false |
| PIN-locked, run 1 | 3438 ms | 32000 | state=3, config=true | false |
| PIN-locked, run 2 | 3424 ms | 32000 | state=3, config=true | false |

Raw output: `wiu-delayed.log`. The final crash buffer recorded a separate Google
Android System Intelligence (`ogle.android.as`, PID 2452) CameraManagerGl SIGABRT
at 19:17:26; it was not either probe process (assistant 2437, engine 3084).
Both locked recordings completed, including the second after that crash. The
AVD and its dedicated Xwayland were stopped after collection. Peak 8 is only admission/PCM evidence, not speech
quality, provider connectivity or acoustic AEC. The test PIN was cleared using
its known credential to unlock this disposable AVD after boot, then configured
again for the locked cases. Keyguard was showing for the locked observations.

`SystemLiveEntryTest` now exercises the same toggle dispatch used by
`AssistantSession`: terminal admission/connection failures create a different
session ID on the next toggle, and pending/active sessions still stop. It also
lets the actual 1500 ms automatic-reconnect job run while locked with foreground
re-promotion refused: bind/open proceeds, video remains `none`, and the response
returns the session to active. First-connection refusal still fails visibly
before bind. Feature and integrated host suites passed. These are controller
regressions with fake Android/engine IPC, not device end-to-end tests.

The follow-up also preserves gateway error codes, limits glow to the detached
capsule, removes unused one-shot grant construction, and documents the possible
empty conversation after late admission failure.
