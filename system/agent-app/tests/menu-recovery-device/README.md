# Menu request recovery on an isolated emulator

This probe checks PR #58's BUSY and missing-photo recovery through the real
`AssistantSession`, OCR, shared composer, gateway and model. It creates its own
test threads and a synthetic menu image. It replays a fixed transcription at the
Audio Engine result boundary: it does **not** record the microphone or certify
speech recognition or the camera capture integration.

Use a dedicated emulator with a connected account that can use `gpt-6.1-sol`.
The control request runs `sleep 8`; the retry asks only for the soup price. It
does not request an app build. Each run may make two model requests. Do not run
while a user task is active. The probe restores the menu-scan setting and voice
adapter, removes its per-thread model overrides and stops its own active task.
Test conversations and reports remain for inspection.

The probe uses internal Kotlin methods. Build and install an **unminified
release** TakuAgent from this checkout, using the same development certificate
as Assistant. The compiler must use the release class jar, not the debug jar
(their internal method names differ).

From the repository root, after the usual Android prebuild:

```sh
system/agent-app/android/gradlew -p system/agent-app/android :app:assembleRelease \
  -Pandroid.enableMinifyInReleaseBuilds=false -PreactNativeArchitectures=arm64-v8a
# Align, development-sign and install that target APK on the explicit serial.
bash system/agent-app/tests/menu-recovery-device/build.sh
adb -s SERIAL install -r out/pr58-acceptance/probe/MenuRecoveryTests.apk
adb -s SERIAL shell am instrument -w -e mode busy-edit \
  org.agentos.pr58.tests/org.agentos.agent.home.tests.MenuRecoveryProbe
```

Repeat with `busy-retry` and `photo-missing`. A pass requires the report's
`passed: true` and instrumentation result `-1`. The edit modes launch the same
text-entry intent as the Edit action and assert the actual composer text.
Retry uses `assistant/retry`, the same session operation as the button. The
photo-loss mode removes only its generated menu JPEG.

Reports and real screenshots are in the target app's
`files/pr58-menu-acceptance/` directory. Pull them using root on the isolated
emulator and inspect the images before publishing. Restore the normal minified
APK built with `npm run build:android` afterward; never publish the diagnostic
target as the ROM's pinned APK.
