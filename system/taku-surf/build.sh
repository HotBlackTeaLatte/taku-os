#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
repo=../..
: "${TAKU_ANDROID_API:=37.0}"
source "$repo/scripts/android-env.sh"
source "$repo/scripts/compile-jvm.sh"

python3 "$repo/scripts/prepare-image-assets.py" \
    --asset system/taku-surf/downloads/webkit-1.16.0.aar \
    --asset system/taku-surf/downloads/core-1.1.0.aar \
    --asset system/taku-surf/downloads/annotation-experimental-1.3.0.aar \
    --asset system/taku-surf/downloads/annotation-jvm-1.8.1.jar \
    --asset system/taku-surf/downloads/jspecify-1.0.0.jar
signing=${TAKU_SURF_SIGNING_DIR:-$repo/out/development-signing}
if [ -z "${TAKU_SURF_SIGNING_DIR:-}" ]; then
    python3 "$repo/scripts/aosp-test-keys.py" "$signing"
fi

mkdir -p out
work=$(mktemp -d out/.surf-build.XXXXXXXX)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/dex"
libraries=()
for library in webkit-1.16.0 core-1.1.0 annotation-experimental-1.3.0; do
    unzip -p "downloads/$library.aar" classes.jar > "$work/$library.jar"
    libraries+=("$work/$library.jar")
done
libraries+=(downloads/annotation-jvm-1.8.1.jar downloads/jspecify-1.0.0.jar)
classpath=$ANDROID_JAR
for library in "${libraries[@]}"; do classpath="$classpath:$library"; done

"$TOOLS/aapt2" compile --dir res -o "$work/resources.zip"
"$TOOLS/aapt2" link -o "$work/unsigned.apk" -I "$ANDROID_JAR" --manifest AndroidManifest.xml \
    --java "$work/generated" -A assets "$work/resources.zip"
compile_jvm "$work/classes" "$classpath" src/org/taku/surf/*.kt "$work/generated/org/taku/surf/R.java"
"$JDK/bin/jar" --create --file "$work/classes.jar" -C "$work/classes" .
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output "$work/dex" "$work/classes.jar" \
    "$KOTLIN_LIB/kotlin-stdlib.jar" "${libraries[@]}"
(cd "$work/dex" && zip -q ../unsigned.apk classes*.dex)
"$TOOLS/zipalign" -f 4 "$work/unsigned.apk" "$work/aligned.apk"
"$TOOLS/apksigner" sign --key "$signing/platform.pk8" --cert "$signing/platform.x509.pem" \
    --out "$work/TakuSurf.apk" "$work/aligned.apk"
"$TOOLS/apksigner" verify "$work/TakuSurf.apk"
mv -f "$work/TakuSurf.apk" out/TakuSurf.apk
printf '%s\n' 'Built system/taku-surf/out/TakuSurf.apk.'
