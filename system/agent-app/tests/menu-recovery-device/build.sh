#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../../../.."
source scripts/android-env.sh
source scripts/kotlin-env.sh
PROBE_OUT=out/pr58-acceptance/probe
HOME_CLASSES=system/agent-app/modules/taku-home/android/build/intermediates/compile_library_classes_jar/release/bundleLibCompileToJarRelease/classes.jar
COROUTINES=$(python3 - <<'PY'
from pathlib import Path
print(next((Path.home()/'.gradle/caches/modules-2/files-2.1/org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/1.10.2').glob('*/*.jar')))
PY
)
mkdir -p "$PROBE_OUT/dex"
"$KOTLINC" system/agent-app/tests/menu-recovery-device/MenuRecoveryProbe.kt -jvm-target 17 -Xfriend-paths="$HOME_CLASSES" -classpath "$ANDROID_JAR:$HOME_CLASSES:$COROUTINES" -d "$PROBE_OUT/classes.jar"
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --classpath "$HOME_CLASSES" --classpath "$COROUTINES" --classpath "$KOTLIN_LIB/kotlin-stdlib.jar" --output "$PROBE_OUT/dex" "$PROBE_OUT/classes.jar"
cat > "$PROBE_OUT/AndroidManifest.xml" <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="org.agentos.pr58.tests">
<uses-sdk android:minSdkVersion="36" android:targetSdkVersion="36" />
<application android:label="PR58 isolated acceptance" />
<instrumentation android:name="org.agentos.agent.home.tests.MenuRecoveryProbe" android:targetPackage="org.agentos.agent" />
</manifest>
XML
"$TOOLS/aapt2" link -o "$PROBE_OUT/unsigned.apk" -I "$ANDROID_JAR" --manifest "$PROBE_OUT/AndroidManifest.xml"
(cd "$PROBE_OUT/dex" && zip -q ../unsigned.apk classes.dex)
"$TOOLS/zipalign" -f 4 "$PROBE_OUT/unsigned.apk" "$PROBE_OUT/aligned.apk"
"$TOOLS/apksigner" sign --key out/development-signing/platform.pk8 --cert out/development-signing/platform.x509.pem --out "$PROBE_OUT/MenuRecoveryTests.apk" "$PROBE_OUT/aligned.apk"
