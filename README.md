# Taku OS — Live Mode Personal Showcase

> This repository is a personal fork of [Taku-OS/taku-os](https://github.com/Taku-OS/taku-os) created to showcase the **Live Mode** architecture and source code (based on `feat/live-mode-moss-live`, synced with upstream `main`).

## About This Case

This case focuses solely on demonstrating system-level **Live Mode** capabilities on Android — an always-available, full-duplex multimodal voice and vision session integrated directly into the OS audio engine, system assistant, and Dynamic Island, rather than an isolated in-app chat screen.

No prebuilt ROM images or signed APK releases are published in this fork; it is intended as a source-code and design showcase. For the full Taku OS project, releases, and general documentation, see the upstream repository [Taku-OS/taku-os](https://github.com/Taku-OS/taku-os).

## Live Mode Capabilities Highlighted

- **Full-Duplex Real-Time Voice (`MOSS-Live`)**
  - Adds `moss-live-1.0` alongside `fal-grok` and `gemini-live`, supporting session resume (`attach_session`), tagged media transport, 48 kHz / 24 kHz PCM16 playback, chunk-level playback acknowledgements, server-driven barge-in (`response.audio.stop` / `playback.stopped` with `played_audio_ms`), and provider-confirmed tool receipts.
- **Live Screen & Camera Vision**
  - Hardware-encoded H.264 / VP8 streaming (up to 720 px on the long side, adaptive frame rate up to 2 fps on visual change and ~1 frame / 3 s when static) from either the display or back camera.
  - Mirrors the default display into a non-secure virtual display so `FLAG_SECURE` windows remain masked, stops frames on lock / screen-off, and throttles video ahead of audio under network backpressure.
- **Detached Live Sessions, Power-Key Entry & Dynamic Island**
  - Live Talk stays active outside its chat thread across apps and conversation switches with a dedicated Dynamic Island capsule (status, captions, mute/resume, open conversation, and end).
  - Long-pressing the power button toggles a detached Live Talk session in place, including policy-gated, video-free lock-screen operation with redacted capsule privacy boundaries.
- **Parallel Task Delegation by Voice**
  - Delegates work to the background system agent without pausing the voice conversation, attaches the shared screen to delegated tasks, streams real-time task progress back into Live Talk, and supports voice-driven status checks, task steering, replacement, and confirmation prompts.
- **Two-Level Standby, Bilingual Keyword Wake & Opt-In Local Recording**
  - Transitions between active, hot standby, and cold standby using on-device Silero VAD and a bilingual Sherpa-ONNX keyword spotter (`Hey Taku` / wake phrases) with a bounded pre-handshake audio ring handoff.
  - Includes an opt-in continuous local recording pipeline with explicit consent UI, AAC/M4A archive retention, and automatic microphone coordination with Live Talk and wake listening.

## Where to Look in the Code

| Area | Key Files |
| --- | --- |
| Audio Engine & MOSS-Live Protocol | [MossLiveDriver.kt](system/audio-engine/src/org/agentos/audio/MossLiveDriver.kt), [MossWireProtocol.kt](system/audio-engine/src/org/agentos/audio/MossWireProtocol.kt), [LiveAudioIo.kt](system/audio-engine/src/org/agentos/audio/LiveAudioIo.kt), [AudioEngineService.kt](system/audio-engine/src/org/agentos/audio/AudioEngineService.kt) |
| Live Video Capture & Encoding | [LiveVideoIo.kt](system/audio-engine/src/org/agentos/audio/LiveVideoIo.kt) |
| Standby, VAD, Keyword Wake & Recording | [LiveStandbyPolicy.kt](system/audio-engine/src/org/agentos/audio/LiveStandbyPolicy.kt), [StandbyVadEngine.kt](system/audio-engine/src/org/agentos/audio/StandbyVadEngine.kt), [StandbyKeywordSpotter.kt](system/audio-engine/src/org/agentos/audio/StandbyKeywordSpotter.kt), [AlwaysOnWake.kt](system/audio-engine/src/org/agentos/audio/AlwaysOnWake.kt), [RecordingSession.kt](system/audio-engine/src/org/agentos/audio/RecordingSession.kt) |
| Settings & Credential Guards | [AudioSettings.kt](system/audio-engine/src/org/agentos/audio/AudioSettings.kt), [AudioOpenAccessProvider.kt](system/audio-engine/src/org/agentos/audio/AudioOpenAccessProvider.kt) |
| Home Session, Detached Entry & Parallel Tasks | [LiveTalk.kt](system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/LiveTalk.kt), [LiveTalkDelivery.kt](system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/LiveTalkDelivery.kt), [LiveVoiceAnswer.kt](system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/LiveVoiceAnswer.kt), [SystemLivePolicy.kt](system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/assistant/SystemLivePolicy.kt) |
| Dynamic Island & UI Hooks | [LiveIslandCard.kt](system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/island/LiveIslandCard.kt), [useLiveTalk.ts](system/agent-app/src/chat/useLiveTalk.ts), [liveVideo.ts](system/agent-app/src/chat/liveVideo.ts) |
| Task Broker Progress Bridge | [LiveTaskProgress.java](system/assistant/broker/org/agentos/lab/LiveTaskProgress.java) |
| Design & Security Notes | [audio-engine-spec.md](docs/audio-engine-spec.md), [audio-live-promotion-security.md](docs/audio-live-promotion-security.md), [power-live-2026-12-03](docs/reviews/power-live-2026-12-03/README.md) |

## License

Same as upstream [Taku-OS/taku-os](https://github.com/Taku-OS/taku-os) — see [LICENSE](LICENSE).
