#!/system/bin/sh
set -eu

if [ "$#" -ne 1 ] || { [ "$1" != --check-env ] && [ ! -f "$1" ]; }; then
  echo "Usage: sh $0 --check-env | PATH_TO_MENU_JSON" >&2
  exit 2
fi

LAB=/data/local/agentos/light-app-lab
KIT=$(CDPATH= cd "$(dirname "$0")" && pwd)
BUILDER="$KIT/../build-native.sh"
export APP_KIT_TOOLCHAIN_DIR="${APP_KIT_TOOLCHAIN_DIR:-$LAB/toolchain}"
export APP_KIT_NATIVE_DIR="${APP_KIT_NATIVE_DIR:-$LAB/native}"
for directory in "$APP_KIT_TOOLCHAIN_DIR" "$APP_KIT_NATIVE_DIR"; do
  case "$directory" in /*) ;; *) echo "Expected absolute app-kit directory: $directory" >&2; exit 2;; esac
done

missing=false
missing_path() {
  printf 'APP_KIT_MISSING=%s PATH=%s\n' "$1" "$2" >&2
  missing=true
}

for prerequisite in "$KIT/AndroidManifest.xml" "$KIT/template/index.html" \
  "$KIT/src/MenuData.java" "$KIT/src/MenuDishArtwork.java" \
  "$KIT/src/MainActivity.java" "$KIT/src/RecommendationLinks.java" \
  "$KIT/template/menu.css" "$KIT/template/menu.js" \
  "$KIT/template/fonts/SpaceGrotesk.woff2" "$KIT/template/fonts/HankenGrotesk.woff2" \
  "$BUILDER"; do
  [ -f "$prerequisite" ] && [ -r "$prerequisite" ] || missing_path rom_file "$prerequisite"
done
for file in ecj.jar d8.dex android.jar android.classes.jar apksigner.dex debug.pk8 debug.x509.pem; do
  path="$APP_KIT_TOOLCHAIN_DIR/$file"
  [ -f "$path" ] && [ -r "$path" ] || missing_path toolchain_file "$path"
done
for native in aapt aapt2 zipalign; do
  path="$APP_KIT_NATIVE_DIR/$native"
  [ -f "$path" ] && [ -x "$path" ] || missing_path executable "$path"
done
[ -d "$APP_KIT_NATIVE_DIR/lib" ] && [ -x "$APP_KIT_NATIVE_DIR/lib" ] || missing_path library_dir "$APP_KIT_NATIVE_DIR/lib"
if [ "$missing" = true ]; then
  echo 'APP_KIT_STATUS=missing_files' >&2
  echo 'Use the development ROM menu template and provision the separate Android build tools. Set APP_KIT_TOOLCHAIN_DIR and APP_KIT_NATIVE_DIR for custom locations.' >&2
  exit 69
fi
if [ "$1" = --check-env ]; then
  echo 'APP_KIT_STATUS=files_present'
  exit 0
fi

case "$1" in
  /*) INPUT="$1" ;;
  *) INPUT="$PWD/$1" ;;
esac
export PATH="/apex/com.android.art/bin:/system/bin:/system_ext/bin"
for command in dalvikvm app_process; do
  command -v "$command" >/dev/null || { echo "Missing Android build tool: $command" >&2; exit 1; }
done

TARGET_SDK=$(getprop ro.build.version.sdk)
case "$TARGET_SDK" in
  ''|*[!0-9]*) echo 'Could not read the device Android API level' >&2; exit 1;;
esac
if [ "$TARGET_SDK" -lt 36 ]; then
  echo 'The Menu App requires Android API 36 or later' >&2
  exit 1
fi

ID=$(od -An -N16 -v -tx1 /dev/urandom | tr -d '[:space:]')
case "$ID" in ''|*[!0-9a-f]*) echo 'Could not generate a valid menu ID' >&2; exit 1;; esac
if [ "${#ID}" -ne 32 ]; then
  echo 'Could not generate a 128-bit menu ID' >&2
  exit 1
fi
PACKAGE="org.agentos.generated.menu.m$ID"
umask 077
mkdir -p "$LAB/generated"
PROJECT="$LAB/generated/$PACKAGE"
mkdir "$PROJECT"
CLEANUP_INSTALL=false
cleanup() {
  if [ "$CLEANUP_INSTALL" = true ]; then
    pm uninstall --user current "$PACKAGE" >&2 || true
  fi
  rm -rf "$PROJECT"
}
trap cleanup EXIT
trap 'exit 1' HUP INT TERM

mkdir -p "$PROJECT/assets" "$PROJECT/src" "$PROJECT/validation/classes" "$PROJECT/validation/dex"
cp -R "$KIT/template/." "$PROJECT/assets/"
dalvikvm -Xmx512m -Djava.io.tmpdir="$PROJECT/validation" \
  -cp "$APP_KIT_TOOLCHAIN_DIR/ecj.jar" org.eclipse.jdt.internal.compiler.batch.Main -proc:none -16 \
  -cp "$APP_KIT_TOOLCHAIN_DIR/android.classes.jar" -d "$PROJECT/validation/classes" \
  "$KIT/src/MenuData.java" "$KIT/src/MenuDishArtwork.java" "$KIT/src/RecommendationLinks.java" >&2
dalvikvm -Xmx512m -cp "$APP_KIT_TOOLCHAIN_DIR/d8.dex" com.android.tools.r8.D8 --lib "$APP_KIT_TOOLCHAIN_DIR/android.jar" \
  --min-api 36 --output "$PROJECT/validation/dex" \
  $(find "$PROJECT/validation/classes" -name '*.class') >&2
chmod a-w "$PROJECT/validation/dex/classes.dex"
CLASSPATH="$PROJECT/validation/dex/classes.dex" app_process /system/bin \
  org.agentos.generated.menu.MenuData "$INPUT" "$PROJECT" >&2

sed -e "s/package=\"org\.agentos\.generated\.menu\"/package=\"$PACKAGE\"/" \
  -e "s/android:targetSdkVersion=\"[0-9][0-9]*\"/android:targetSdkVersion=\"$TARGET_SDK\"/" \
  "$KIT/AndroidManifest.xml" > "$PROJECT/AndroidManifest.xml"
for source in MainActivity RecommendationLinks; do
  sed "s/^package org\.agentos\.generated\.menu;/package $PACKAGE;/" \
    "$KIT/src/$source.java" > "$PROJECT/src/$source.java"
done
sh "$BUILDER" --install-only "$PROJECT" >&2
CLEANUP_INSTALL=true

APK_PACKAGE=$(LD_LIBRARY_PATH="$APP_KIT_NATIVE_DIR/lib" "$APP_KIT_NATIVE_DIR/aapt" dump badging "$PROJECT/build/app.apk" | \
  sed -n "s/^package: name='\([^']*\)'.*/\1/p")
if [ "$APK_PACKAGE" != "$PACKAGE" ]; then
  echo 'The generated APK package does not match' >&2
  exit 1
fi
pm list packages --user current "$PACKAGE" | grep -Fxq "package:$PACKAGE" || {
  echo 'The generated menu APK was not found after installation' >&2
  exit 1
}
RESOLVED=$(cmd package resolve-activity --brief --user current \
  -a org.agentos.generated.menu.OPEN -c android.intent.category.DEFAULT -p "$PACKAGE" | tail -n 1)
case "$RESOLVED" in
  "$PACKAGE/.MainActivity"|"$PACKAGE/$PACKAGE.MainActivity") ;;
  *) echo 'The installed menu cannot be opened from Chat' >&2; exit 1;;
esac
CLEANUP_INSTALL=false
printf 'taku-menu-app:%s\n' "$PACKAGE"
