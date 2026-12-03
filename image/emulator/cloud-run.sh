#!/usr/bin/env bash
# Host driver for one isolated emulator build on the cloud builder (taku-os-builder).
# It mounts a fresh OverlayFS upper over the pinned platform source, runs build.sh in the
# pinned builder image without network, and records the exit code. Run it detached as root:
#
#   sudo env TAKU_RUN=/mnt/taku-build/runs/<name> TAKU_EMULATOR_ARCH=x86_64 \
#       TAKU_EMULATOR_BUILD_NUMBER=$(date -u +%Y%m%d%H%M%S) \
#       nohup setsid bash /mnt/taku-build/runs/<name>/input/image/emulator/cloud-run.sh \
#       > /mnt/taku-build/runs/<name>/driver.log 2>&1 < /dev/null &
#
# $TAKU_RUN/input is the sealed prepare-input.py snapshot (optionally $TAKU_RUN/input.tar.sha256
# for its upload). It refuses to start while another build owns worker.lock or runs a taku-*
# container, or when the work disk lacks room for a fresh target tree.
set -Eeuo pipefail
run=${TAKU_RUN:?Set TAKU_RUN=/mnt/taku-build/runs/<name>}
arch=${TAKU_EMULATOR_ARCH:-arm64}
case "$arch" in
    arm64) default_google_apps=true ;;
    x86_64) default_google_apps=false ;;
    *) echo "Invalid TAKU_EMULATOR_ARCH=$arch (expected arm64 or x86_64)" >&2; exit 2 ;;
esac
google_apps=${TAKU_INCLUDE_GOOGLE_APPS:-$default_google_apps}
number=${TAKU_EMULATOR_BUILD_NUMBER:?Set a unique emulator build number}
work=${TAKU_WORK:-/mnt/taku-build}
source_root=${TAKU_SOURCE:-$work/source}
builder=${TAKU_BUILDER_IMAGE:-sha256:18ff84bfc1ef1bb13e4e8bfb708cc433c082a5f806711510594cc38d1b99ff3a}
jobs=${TAKU_EMULATOR_JOBS:-56}
# The first full ARM64 emulator build left a ~118 GB upper.
min_free_gb=${TAKU_MIN_FREE_GB:-180}
container=taku-$(basename "$run")
google_mounts=()
if [ "$google_apps" = true ]; then
    : "${TAKU_GAPPS_DIR:?Google apps need TAKU_GAPPS_DIR (locked google-services stage)}"
    : "${TAKU_GOOGLE_APPS_DIR:?Google apps need TAKU_GOOGLE_APPS_DIR (locked google-apps stage)}"
    google_mounts=(--mount "type=bind,source=$TAKU_GAPPS_DIR,target=/src/vendor/gapps,readonly"
        --mount "type=bind,source=$TAKU_GOOGLE_APPS_DIR,target=/src/vendor/taku-google-apps,readonly")
fi

exec 9<>"$work/worker.lock"
flock -n 9 || { echo 'Build worker busy (worker.lock held)'; exit 75; }
if docker ps --format '{{.Names}}' | grep -E '^taku-'; then
    echo 'Another taku-* build container is running; not starting'; exit 75
fi
free_gb=$(( $(df --output=avail -B1 "$work" | tail -1) / 1024 / 1024 / 1024 ))
[ "$free_gb" -ge "$min_free_gb" ] || { echo "Only ${free_gb} GiB free on $work (need ${min_free_gb})"; exit 75; }
test ! -e "$run/results/build.exit"
if [ -f "$run/input.tar.sha256" ]; then (cd "$run" && sha256sum -c input.tar.sha256); fi
python3 - "$run/input" <<'PY'
import hashlib, json, sys
from pathlib import Path
root = Path(sys.argv[1])
manifest = json.loads((root / 'emulator-input.json').read_text())
declared = {r['path'] for r in manifest['files']} | {'emulator-input.json'}
actual = {str(p.relative_to(root)) for p in root.rglob('*') if p.is_file()}
assert actual == declared, sorted(actual ^ declared)[:20]
for r in manifest['files']:
    assert hashlib.sha256((root / r['path']).read_bytes()).hexdigest() == r['sha256'], r['path']
print('Cloud input verified:', len(manifest['files']), 'files, commit', manifest['source']['commit'], flush=True)
PY

mkdir -p "$run/results" "$run/source/upper" "$run/source/work" "$run/source/merged"
finish() {
    code=$?
    docker inspect "$container" > "$run/results/container.json" 2>/dev/null || true
    mountpoint -q "$run/source/merged" && umount "$run/source/merged" || true
    printf '%s\n' "$code" > "$run/results/build.exit"
}
trap finish EXIT
# Pristine pinned source with its host-tool out/; build.sh applies all Taku patches itself.
mount -t overlay overlay \
    -o "lowerdir=$source_root,upperdir=$run/source/upper,workdir=$run/source/work,redirect_dir=on,metacopy=on" \
    "$run/source/merged"
date -u +%FT%TZ > "$run/results/started-at"
printf '{"arch":"%s","includeGoogleApps":%s,"buildNumber":"%s","builder":"%s"}\n' \
    "$arch" "$google_apps" "$number" "$builder" > "$run/results/run.json"
docker run --name "$container" --platform linux/amd64 --network none --cpus="$jobs" --memory=210g --memory-swap=210g \
    --mount "type=bind,source=$run/source/merged,target=/src" \
    "${google_mounts[@]}" \
    --mount "type=bind,source=$run/input,target=/taku,readonly" \
    --mount "type=bind,source=$run/results,target=/results" \
    -e TAKU_EMULATOR_ARCH="$arch" -e TAKU_INCLUDE_GOOGLE_APPS="$google_apps" \
    -e TAKU_EMULATOR_BUILD_NUMBER="$number" -e TAKU_EMULATOR_JOBS="$jobs" \
    "$builder" bash /taku/image/emulator/build.sh > "$run/results/build.log" 2>&1
sha256sum "$run/results/images.tar.gz" > "$run/results/images.tar.gz.sha256"
date -u +%FT%TZ > "$run/results/finished-at"
