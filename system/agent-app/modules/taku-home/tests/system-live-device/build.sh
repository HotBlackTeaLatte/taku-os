#!/bin/bash
# Build a platform WIU probe, not a replacement Taku runtime or acceptance APK.
set -euo pipefail
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../../../../../.." && pwd)
source "$ROOT/scripts/android-env.sh"
export PATH="$JDK/bin:$PATH"
OUT="$ROOT/out/system-live-device"
mkdir -p "$OUT/classes" "$OUT/dex" "$OUT/res/xml"
cat > "$OUT/res/xml/voice.xml" <<'XML'
<voice-interaction-service xmlns:android="http://schemas.android.com/apk/res/android" android:sessionService="org.taku.wiu.AssistantProbe$Sessions" android:recognitionService="org.taku.wiu.AssistantProbe$Recognition" android:supportsAssist="true" android:supportsLaunchVoiceAssistFromKeyguard="true" />
XML
cat > "$OUT/assistant.xml" <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.taku.wiu.assistant"><uses-sdk android:minSdkVersion="36" android:targetSdkVersion="36"/><uses-permission android:name="org.taku.wiu.USE_AUDIO"/><application android:label="Taku WIU probe"><service android:name="org.taku.wiu.AssistantProbe" android:exported="true" android:permission="android.permission.BIND_VOICE_INTERACTION"><intent-filter><action android:name="android.service.voice.VoiceInteractionService"/></intent-filter><meta-data android:name="android.voice_interaction" android:resource="@xml/voice"/></service><service android:name="org.taku.wiu.AssistantProbe$Sessions" android:exported="true" android:permission="android.permission.BIND_VOICE_INTERACTION"/><service android:name="org.taku.wiu.AssistantProbe$Recognition" android:exported="true" android:permission="android.permission.BIND_SPEECH_RECOGNITION"><intent-filter><action android:name="android.speech.RecognitionService"/></intent-filter></service></application></manifest>
XML
cat > "$OUT/engine.xml" <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.taku.wiu.engine"><uses-sdk android:minSdkVersion="36" android:targetSdkVersion="36"/><permission android:name="org.taku.wiu.USE_AUDIO" android:protectionLevel="signature"/><uses-permission android:name="android.permission.RECORD_AUDIO"/><uses-permission android:name="android.permission.FOREGROUND_SERVICE"/><uses-permission android:name="android.permission.FOREGROUND_SERVICE_MICROPHONE"/><application android:label="Taku WIU audio probe"><service android:name="org.taku.wiu.EngineProbe" android:exported="true" android:permission="org.taku.wiu.USE_AUDIO" android:foregroundServiceType="microphone"/></application></manifest>
XML
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR" -d "$OUT/classes" "$HERE/AssistantProbe.java" "$HERE/EngineProbe.java"
"$JDK/bin/jar" cf "$OUT/classes.jar" -C "$OUT/classes" .
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output "$OUT/dex" "$OUT/classes.jar"
"$TOOLS/aapt2" compile --dir "$OUT/res" -o "$OUT/resources.zip"
python3 "$ROOT/scripts/aosp-test-keys.py" "$ROOT/out/development-signing"
for kind in engine assistant; do
  "$TOOLS/aapt2" link -I "$ANDROID_JAR" --manifest "$OUT/$kind.xml" "$OUT/resources.zip" -o "$OUT/$kind-unsigned.apk"
  python3 - "$OUT/$kind-unsigned.apk" "$OUT/dex/classes.dex" <<'PY'
import sys,zipfile
with zipfile.ZipFile(sys.argv[1],'a') as apk: apk.write(sys.argv[2],'classes.dex')
PY
  "$TOOLS/zipalign" -f -P 16 4 "$OUT/$kind-unsigned.apk" "$OUT/$kind-aligned.apk"
  "$TOOLS/apksigner" sign --key "$ROOT/out/development-signing/platform.pk8" --cert "$ROOT/out/development-signing/platform.x509.pem" --out "$OUT/$kind.apk" "$OUT/$kind-aligned.apk"
done
echo "Built platform-only WIU probes in $OUT"
