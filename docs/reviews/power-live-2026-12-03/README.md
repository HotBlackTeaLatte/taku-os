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
Its nonvisual VoiceInteractionSession started a separate microphone FGS, then
hid. Neither package has a shared/system UID or privileged microphone exemption.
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

Outstanding acceptance must use the integrated Taku image: actual
SystemAssistantSession/AssistantSession start/stop, pending-start cancellation,
capsule/Open/Stop, glow, automatic provider screen sharing, locked D3/unlock,
provider and policy rejection, and navigation gesture regression. Android 17
stock-emulator results above do not substitute for those checks. Pixel OTA
packaging still requires the requested independent 0 Blocker / 0 Major review.
