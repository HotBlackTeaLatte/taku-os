# PR #58: menu recovery and APK verification

Source: `c63b38f7e`, based on the other agent's `dd0e26c9c` merge.
Device: Android 17 ARM64, `emulator-5596`.

## Result

The earlier fixes retained `failedText`, but Edit reads the shared composer
draft. On `dd0e26c9c`, the input was still empty after both BUSY rejection and
photo loss. The follow-up uses the existing shared-draft recovery path in both
places, preserving an existing edit or nonempty saved draft.

| Device check | Result |
| --- | --- |
| Speak a menu request while a real model turn is running; open Edit | Pass: the input contains the original transcription. |
| Wait for the active turn to finish; retry the saved menu request | Pass: a new conversation receives the image and request; the actual model replies `$8.00`, matching the menu. |
| Remove the test photo before retry; open Edit after `ATTACHMENT_UNAVAILABLE` | Pass: the original transcription remains editable. |

214 Kotlin unit tests and 602 JS tests passed. Typecheck and lint passed.
The matching Assistant service compiled and was installed without clearing data.

## Published APK

- TakuAgent **0.5.10 / code 22**, normal minified ARM64 release.
- [Download release](https://github.com/Taku-OS/taku-os/releases/tag/agent-ui-0.5.10-code22-c63b38f7).
- Source: `c63b38f7e3be01eaa52fe220e96ae2afd46a8881`.
- SHA-256: `b7beaf46b8f65910f727fac1b15695cebb66b6d999b41b5e433eb424cf39355a`.
- `python3 image/agent_ui.py check` passes. The downloaded release and installed
  APK hashes match the local build. The normal APK replaced the diagnostic target
  without resetting app data; opening the test conversation and reading menu
  settings through the on-device provider both succeed.

## Scope

The device probe uses a generated menu image and **replayed transcription** at
the Audio Engine result boundary. OCR, menu review, session state, shared draft,
gateway submission and model reply are real. The edit cases use the same intent
as Edit; retry calls the same `assistant/retry` operation as the UI button.
The photo-loss case deletes only the generated test image.

These checks use an unminified release target so instrumentation can exercise
internal Kotlin APIs. They do not certify live microphone recognition, Aperture
camera integration, creation/installation of a generated ordering app, a full ROM,
or a physical device. The normal minified APK is built and pinned separately.

The retry screenshot also shows “Reply updates stopped” after the completed
answer. Delivery and the final answer succeeded; this run does not establish
the cause of that separate stream-status message.

## Screenshots

### Real OCR of the test menu

<img src="screenshots/busy-edit-menu.png" width="300" alt="OCR highlights three menu items and their prices" />

### BUSY → Edit restores the spoken request

<img src="screenshots/busy-edit-edit.png" width="300" alt="The native editor contains the failed spoken request" />

### Retry delivers the menu image and receives the price

<img src="screenshots/busy-retry-reply.png" width="300" alt="New conversation shows Image attached and the actual $8.00 answer" />

### Expired photo → Edit retains the request

<img src="screenshots/photo-missing-edit.png" width="300" alt="The spoken request remains in the editor after attachment loss" />

### Normal published APK reopens the test conversation

<img src="screenshots/production-apk.png" width="300" alt="Published minified APK displays the delivered image request and answer" />

Machine-readable outcomes: [results.json](results.json).
Reproduction: [device probe](../../../system/agent-app/tests/menu-recovery-device/README.md).
