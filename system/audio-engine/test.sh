#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
python3 system/audio-engine/tests/EntryPointSecurityTest.py
source scripts/android-env.sh
source scripts/kotlin-env.sh
mkdir -p system/audio-engine/out/tests
"$KOTLINC" system/audio-engine/contract/org/agentos/audio/*.kt system/audio-engine/client/org/agentos/audio/SpeechChunks.kt system/audio-engine/src/org/agentos/audio/FileSpeechSegments.kt system/audio-engine/src/org/agentos/audio/RouteGate.kt system/audio-engine/src/org/agentos/audio/FeedGate.kt system/audio-engine/src/org/agentos/audio/Uninterruptible.kt system/audio-engine/src/org/agentos/audio/DictationPolicy.kt system/audio-engine/src/org/agentos/audio/PcmLevelMeter.kt system/audio-engine/src/org/agentos/audio/WhisperPcmRanges.kt system/audio-engine/src/org/agentos/audio/WhisperSignalGate.kt system/audio-engine/tests/RuntimeTest.kt system/audio-engine/tests/ConcurrencyTest.kt system/audio-engine/tests/DictationRuntimeTest.kt system/audio-engine/tests/DictationPolicyTest.kt system/audio-engine/tests/FalDictationRealtimeTest.kt -include-runtime -jvm-target 17 -d system/audio-engine/out/tests/runtime.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/runtime.jar org.agentos.audio.RuntimeTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/runtime.jar org.agentos.audio.ConcurrencyTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/runtime.jar org.agentos.audio.DictationRuntimeTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/runtime.jar org.agentos.audio.DictationPolicyTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/runtime.jar org.agentos.audio.FalDictationRealtimeTestKt
# Recording limits and eviction policy are host-testable without a microphone.
"$KOTLINC" system/audio-engine/src/org/agentos/audio/RecordingPolicy.kt system/audio-engine/src/org/agentos/audio/RecordingSession.kt system/audio-engine/tests/RecordingPolicyTest.kt system/audio-engine/tests/RecordingRunControllerTest.kt -include-runtime -jvm-target 17 -d system/audio-engine/out/tests/recording-policy.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/recording-policy.jar org.agentos.audio.RecordingPolicyTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/recording-policy.jar org.agentos.audio.RecordingRunControllerTestKt
# MOSS-Live wire format uses org.json; host runs pin the same JSON jar as the assistant host tests.
python3 - system/audio-engine/out/tests <<'PY'
import hashlib,pathlib,sys,urllib.request
p=pathlib.Path(sys.argv[1])/'json-20240303.jar'
digest='3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed'
if not p.exists() or hashlib.sha256(p.read_bytes()).hexdigest()!=digest:
 b=urllib.request.urlopen('https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar',timeout=30).read()
 assert hashlib.sha256(b).hexdigest()==digest
 p.write_bytes(b)
PY
"$KOTLINC" system/audio-engine/src/org/agentos/audio/RecordingPolicy.kt system/audio-engine/src/org/agentos/audio/RecordingIndex.kt system/audio-engine/tests/RecordingIndexTest.kt -classpath system/audio-engine/out/tests/json-20240303.jar -include-runtime -jvm-target 17 -d system/audio-engine/out/tests/recording-index.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/recording-index.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.RecordingIndexTestKt
# Execute the real recording dispatch and index against fake lock-state and capture controls.
"$KOTLINC" system/audio-engine/contract/org/agentos/audio/AudioContract.kt system/audio-engine/src/org/agentos/audio/RecordingPolicy.kt system/audio-engine/src/org/agentos/audio/RecordingIndex.kt system/audio-engine/src/org/agentos/audio/RecordingAccess.kt system/audio-engine/tests/recording-access/*.kt -classpath system/audio-engine/out/tests/json-20240303.jar -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/recording-access.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/recording-access.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.RecordingAccessTestKt
"$KOTLINC" system/audio-engine/contract/org/agentos/audio/*.kt system/audio-engine/src/org/agentos/audio/MossWireProtocol.kt system/audio-engine/src/org/agentos/audio/AudioParameters.kt system/audio-engine/client/org/agentos/audio/AudioOpenParams.kt system/audio-engine/src/org/agentos/audio/LiveStandbyPolicy.kt system/audio-engine/src/org/agentos/audio/RecordingPolicy.kt system/audio-engine/src/org/agentos/audio/RecordingSession.kt system/audio-engine/tests/MossWireProtocolTest.kt system/audio-engine/tests/AudioParametersLiveTest.kt system/audio-engine/tests/StandbyVadBufferTest.kt -classpath system/audio-engine/out/tests/json-20240303.jar -include-runtime -jvm-target 17 -d system/audio-engine/out/tests/moss.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/moss.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.MossWireProtocolTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/moss.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.AudioParametersLiveTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/moss.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.StandbyVadBufferTestKt
# Ear: reader/inference queue, restore decision, hit cue, front-end counters, presets and wake attach.
"$KOTLINC" system/audio-engine/contract/org/agentos/audio/*.kt system/audio-engine/src/org/agentos/audio/Ear.kt \
  system/audio-engine/src/org/agentos/audio/LiveStandbyPolicy.kt system/audio-engine/tests/EarTest.kt \
  -classpath system/audio-engine/out/tests/json-20240303.jar -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/ear.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/ear.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.EarTestKt
# Live/wake transition log: ring, dedupe, restart readback (Context is linked, never called).
"$KOTLINC" system/audio-engine/src/org/agentos/audio/LiveTransitionLog.kt system/audio-engine/tests/LiveTransitionLogTest.kt \
  -classpath system/audio-engine/out/tests/json-20240303.jar:"$ANDROID_JAR" -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/transition-log.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/transition-log.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.LiveTransitionLogTestKt
# Live communication-route rules: headset arrival, removal fallback, platform switches (device types only).
"$KOTLINC" system/audio-engine/src/org/agentos/audio/LiveAudioRoute.kt system/audio-engine/tests/LiveAudioRouteTest.kt \
  -classpath "$ANDROID_JAR" -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/live-route.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/live-route.jar org.agentos.audio.LiveAudioRouteTestKt
# The real LiveAudioIo route handling against a scriptable AudioManager: callback order, refused
# selections, late apply, and release after the opening device was unplugged.
"$KOTLINC" system/audio-engine/tests/live-audio-io/fakes/*.kt system/audio-engine/tests/live-audio-io/LiveAudioIoRouteTest.kt \
  system/audio-engine/contract/org/agentos/audio/AudioContract.kt system/audio-engine/src/org/agentos/audio/LiveAudioIo.kt \
  system/audio-engine/src/org/agentos/audio/LiveAudioRoute.kt -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/live-audio-io.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/live-audio-io.jar org.agentos.audio.LiveAudioIoRouteTestKt
# Live connect timing hooks against the real OkHttp 4.12 jar (WebSocket calls ignore EventListener).
python3 system/audio-engine/network/prepare.py
LIVE_HTTP_CP="system/audio-engine/out/network/okhttp-4.12.0.jar:system/audio-engine/out/network/okio-jvm-3.6.0.jar"
"$KOTLINC" system/audio-engine/tests/live-http/*.kt system/audio-engine/src/org/agentos/audio/LiveConnectTiming.kt \
  system/audio-engine/src/org/agentos/audio/LiveConnectHttp.kt -classpath "$LIVE_HTTP_CP" -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/live-http.jar
"$JDK/bin/java" -cp "system/audio-engine/out/tests/live-http.jar:$LIVE_HTTP_CP" org.agentos.audio.LiveConnectHttpTestKt
# MossLiveDriver control flow against Android/socket/media fakes (CON-373 R1 regressions).
"$KOTLINC" system/audio-engine/tests/live-driver/fakes/*.kt system/audio-engine/tests/live-driver/MossLiveDriverTest.kt system/audio-engine/tests/live-driver/MossLiveConnectTest.kt \
  system/audio-engine/contract/org/agentos/audio/*.kt system/audio-engine/src/org/agentos/audio/MossWireProtocol.kt \
  system/audio-engine/src/org/agentos/audio/MossLiveDriver.kt system/audio-engine/src/org/agentos/audio/LiveStandbyPolicy.kt \
  system/audio-engine/src/org/agentos/audio/LiveLink.kt system/audio-engine/tests/live-driver/MossLiveReconnectTest.kt \
  system/audio-engine/src/org/agentos/audio/LiveConnectTiming.kt system/audio-engine/src/org/agentos/audio/LiveProactivePolicy.kt \
  system/audio-engine/src/org/agentos/audio/LiveScreenDwellDetector.kt system/audio-engine/tests/live-driver/MossLiveProactiveTest.kt \
  system/audio-engine/src/org/agentos/audio/AudioParameters.kt \
  -classpath system/audio-engine/out/tests/json-20240303.jar -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/moss-driver.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/moss-driver.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.MossLiveDriverTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/moss-driver.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.MossLiveConnectTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/moss-driver.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.MossLiveProactiveTestKt
"$JDK/bin/java" -cp system/audio-engine/out/tests/moss-driver.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.MossLiveReconnectTestKt
# MOSS-Live connection state machine (pure reducer).
"$KOTLINC" system/audio-engine/src/org/agentos/audio/LiveLink.kt system/audio-engine/tests/LiveLinkTest.kt -include-runtime -jvm-target 17 -d system/audio-engine/out/tests/live-link.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/live-link.jar org.agentos.audio.LiveLinkTestKt
# Open-access provider gate and settings decode (configureLiveProactive) against Android/broker fakes.
"$KOTLINC" system/audio-engine/tests/open-access/*.kt \
  system/audio-engine/contract/org/agentos/audio/AudioContract.kt system/audio-engine/src/org/agentos/audio/AudioOpenAccessProvider.kt \
  system/audio-engine/src/org/agentos/audio/AudioSettings.kt system/audio-engine/src/org/agentos/audio/LiveStandbyPolicy.kt \
  system/audio-engine/src/org/agentos/audio/LiveProactivePolicy.kt system/audio-engine/src/org/agentos/audio/DictationPolicy.kt system/audio-engine/src/org/agentos/audio/Ear.kt \
  -classpath system/audio-engine/out/tests/json-20240303.jar -include-runtime -jvm-target 17 -nowarn -d system/audio-engine/out/tests/open-access.jar
"$JDK/bin/java" -cp system/audio-engine/out/tests/open-access.jar:system/audio-engine/out/tests/json-20240303.jar org.agentos.audio.AudioOpenAccessProviderTestKt
