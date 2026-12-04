// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject

private fun check(condition: Boolean, label: String) { if(!condition) throw AssertionError(label) }

fun main() {
    // Ring buffer keeps exactly the newest 1.5 s, oldest first.
    val ring = PcmRingBuffer(8)
    ring.write(byteArrayOf(1, 2, 3, 4))
    check(ring.snapshot().toList() == listOf<Byte>(1, 2, 3, 4), "partial fill")
    ring.write(byteArrayOf(5, 6, 7, 8, 9, 10))
    check(ring.snapshot().toList() == listOf<Byte>(3, 4, 5, 6, 7, 8, 9, 10), "wraps to the newest bytes")
    ring.write(ByteArray(20) { it.toByte() })
    check(ring.snapshot().toList() == (12..19).map { it.toByte() }, "a write larger than the ring keeps its tail")
    ring.write(byteArrayOf(99), 0)
    check(ring.size == 8, "empty write")
    ring.clear(); check(ring.snapshot().isEmpty(), "clear")
    ring.write(byteArrayOf(1, 2, 3)); check(ring.snapshot().size == 2, "whole samples only")
    check(PcmRingBuffer().capacity == 16000 * 2 * 3 / 2, "1.5 s at 16 kHz PCM16")

    // Standby timing.
    val s = AudioLiveStandby()
    val a = LiveStandbyPolicy.ACTIVE; val h = LiveStandbyPolicy.HOT; val c = LiveStandbyPolicy.COLD
    check(LiveStandbyPolicy.next(a, s, 14_999, false, false, true) == a, "active before hot timeout")
    check(LiveStandbyPolicy.next(a, s, 15_000, false, false, true) == h, "hot after 15 s")
    check(LiveStandbyPolicy.next(h, s, 74_999, false, false, true) == h, "hot until cold timeout")
    check(LiveStandbyPolicy.next(h, s, 75_000, false, false, true) == c, "cold 60 s after hot")
    check(LiveStandbyPolicy.next(h, s, 75_000, false, false, false) == h, "no wake model: never cold")
    check(LiveStandbyPolicy.next(h, s, 90_000, true, false, true) == a, "speech or playback keeps it active")
    check(LiveStandbyPolicy.next(a, s.copy(enabled = false), 999_999, false, false, true) == a, "standby off")
    check(LiveStandbyPolicy.next(a, s, 1, false, true, true) == h, "locked: hot at once")
    check(LiveStandbyPolicy.next(h, s, 10_000, false, true, true) == c, "locked: cold after 10 s")
    check(LiveStandbyPolicy.next(h, s.copy(lockScreenWakeEnabled = false), 99_000, false, true, true) == h, "locked without lock wake: no passive listening")
    check(LiveStandbyPolicy.next(c, s, 20_000, false, false, true) == c, "cold stays cold until woken")

    // Battery and saver guard.
    check(LiveStandbyPolicy.mustEnd(14, false, false), "below 15% unplugged")
    check(!LiveStandbyPolicy.mustEnd(14, true, false), "charging is fine")
    check(!LiveStandbyPolicy.mustEnd(15, false, false), "15% is fine")
    check(LiveStandbyPolicy.mustEnd(80, true, true), "battery saver ends standby")
    check(!LiveStandbyPolicy.mustEnd(-1, false, false), "unknown battery level does not end it")

    // Wake detector: 240 ms of confident, near-field speech.
    val wake = LiveStandbyPolicy.WakeDetector(32)
    repeat(7) { check(!wake.accept(0.9f, 1000.0), "not yet") }
    check(wake.accept(0.9f, 1000.0), "wakes at 256 ms")
    wake.reset()
    repeat(20) { check(!wake.accept(0.9f, 100.0), "quiet far-field speech never wakes") }
    repeat(5) { wake.accept(0.9f, 1000.0) }; wake.accept(0.2f, 1000.0)
    repeat(7) { check(!wake.accept(0.9f, 1000.0), "a gap restarts the count") }

    // Settings parsing.
    check(AudioLiveStandby.from(JSONObject().put("enabled", false).put("hotTimeoutSec", 30).put("coldTimeoutSec", 120).put("lockScreenWakeEnabled", false)) ==
        AudioLiveStandby(false, 30, 120, false), "saved standby")
    check(AudioLiveStandby.from(JSONObject().put("enabled", true).put("hotTimeoutSec", 1).put("coldTimeoutSec", 60).put("lockScreenWakeEnabled", true)) == AudioLiveStandby(), "out of range reads as defaults")
    check(AudioLiveStandby.from(null) == AudioLiveStandby(), "missing reads as defaults")
    val handoff=WakeAudioBuffer(byteArrayOf(1,2),8)
    check(handoff.append(byteArrayOf(3,4,5,6)),"post wake capture retained")
    check(handoff.take()?.toList()==listOf<Byte>(1,2,3,4,5,6) && handoff.take()==null,"handoff drains exactly once in order")
    val overflow=WakeAudioBuffer(byteArrayOf(1,2),4)
    check(!overflow.append(byteArrayOf(3,4,5,6)) && overflow.take()==null,"overflow fails closed, not incomplete command")
    val revoked=WakeAudioBuffer(byteArrayOf(1,2));revoked.invalidate()
    check(revoked.take()==null,"revocation discards wake audio")
    val gate = KeywordWindow(3)
    check(gate.next(false)==KeywordWindow.Feed.Skip,"silence never runs keyword decode")
    check(gate.next(true)==KeywordWindow.Feed.Start,"speech starts decoding with preroll")
    check(gate.next(true)==KeywordWindow.Feed.Continue,"continues during speech")
    repeat(2){check(gate.next(false)==KeywordWindow.Feed.Continue,"tail blanks remain available")}
    check(gate.next(false)==KeywordWindow.Feed.Reset,"bounded tail resets decoder")
    check(gate.next(false)==KeywordWindow.Feed.Skip,"idle again")
    gate.next(true);gate.reset()
    check(gate.next(false)==KeywordWindow.Feed.Skip,"pause clears decoder gate")
    val words = org.json.JSONArray(listOf("嘿 Taku"))
    check(WakeKeywords.parse(words)==listOf("嘿 Taku"),"single preset")
    check(WakeKeywords.parse(org.json.JSONArray(listOf("other")))==null,"reject arbitrary uncompiled phrases")
    check(WakeKeywords.parse(org.json.JSONArray(listOf("Hey Taku","Hey Taku")))==null,"reject duplicates")
    val configured = s.copy(alwaysOnWake=true,wakeMode="speech",keywords=listOf("嘿 Taku"))
    check(AudioLiveStandby.from(configured.toJson())==configured,"wake settings roundtrip")
    check(!s.alwaysOnWake,"opt-in only")
    fun block(paused:Boolean=false, visible:Boolean=true, configured:Boolean=true, enabled:Boolean=true,
        provider:Boolean=true, lockAllowed:Boolean=true, locked:Boolean=false, battery:Int=100, charger:Boolean=false,
        saver:Boolean=false, busy:Boolean=false, recording:Boolean=false, call:Boolean=false, media:Boolean=false, aec:Boolean=true) =
        AlwaysOnWakePolicy.block(paused,visible,configured,enabled,provider,lockAllowed,locked,battery,charger,saver,busy,recording,call,media,aec)
    check(AlwaysOnWakePolicy.displayState(true,false,"off")=="rearm_required","process restart must not look armed")
    check(AlwaysOnWakePolicy.displayState(true,false,"foreground_unavailable")=="rearm_required","failed FGS requires rearm")
    check(AlwaysOnWakePolicy.displayState(false,false,"configuration_unavailable")=="off","never armed with disabled preference")
    check(AlwaysOnWakePolicy.displayState(true,true,"battery")=="battery","temporary yield retains armed state")
    check(!AlwaysOnWakePolicy.canConfigure(false,false),"background enable must be rejected before persisting")
    check(AlwaysOnWakePolicy.canConfigure(false,true) && AlwaysOnWakePolicy.canConfigure(true,false),"foreground arm or existing listener")
    for(reason in listOf("CALL","MEDIA","BATTERY_LOW","DEVICE_LOCKED","WAKE_REVOKED","RECORDING"))
        check(AlwaysOnWakePolicy.retryState(reason)==null,"environmental yield must be reconciled: "+reason)
    check(AlwaysOnWakePolicy.retryState("CAPTURE_FAILED")=="capture_failed","capture failure backs off")
    check(block()==null,"armed listener can capture")
    check(block(paused=true)=="paused" && block(enabled=false)=="disabled","pause or stop disallows capture")
    check(block(visible=false)=="permission_unavailable" && block(configured=false)=="configuration_unavailable","fail closed without consent/config")
    check(block(busy=true)=="audio_busy" && block(call=true)=="call" && block(media=true)=="media","yield to active leases, calls and media")
    check(block(recording=true)=="recording","wake yields the microphone to local recording")
    check(block(paused=true,recording=true)=="paused" && block(busy=true,recording=true)=="audio_busy","explicit pause and active leases keep their own state")
    check(block(recording=true,call=true)=="recording","recording yield is reported before transient call/media yields")
    val recordingSession=RecordingSession()
    check(!recordingSession.snapshot().claimsMicrophone,"no recording, no claim")
    recordingSession.start()
    check(recordingSession.snapshot().claimsMicrophone,"active recording claims the microphone")
    recordingSession.pause()
    check(!recordingSession.snapshot().claimsMicrophone,"manual pause hands the microphone back to wake listening")
    recordingSession.resume()
    check(recordingSession.snapshot().claimsMicrophone,"resume reclaims it")
    recordingSession.stop()
    check(!recordingSession.snapshot().claimsMicrophone,"stop releases it")
    check(block(battery=14)=="battery" && block(battery=14,charger=true)==null && block(saver=true)=="battery","battery gates")
    check(block(locked=true,lockAllowed=false)=="locked" && block(locked=true)==null,"opt-in lock gate")
    check(block(aec=false)=="aec_unavailable" && block(provider=false)=="provider_unavailable","provider/AEC checks")
    check(AlwaysOnWakePolicy.claim("wake","wake",100,99,true,false,true,true),"one fresh token accepted")
    check(!AlwaysOnWakePolicy.claim("wake",null,100,99,true,false,true,true),"consumed token rejected")
    check(!AlwaysOnWakePolicy.claim("wake","wake",100,100,true,false,true,true),"expired token rejected")
    check(!AlwaysOnWakePolicy.claim("wake","wake",100,99,true,true,true,true),"new lock/resource condition rejected")
    check(!AlwaysOnWakePolicy.claim("wake","wake",100,99,true,false,false,true),"other UID rejected")
    check(!AlwaysOnWakePolicy.claim("wake","wake",100,99,true,false,true,false),"history, video or non-live rejected")
    println("PASS always-on admission: pause, stop, resource and privacy gates, expiration and claim")
    println("PASS wake/recording microphone arbitration: recording claim pauses wake; manual pause or stop releases it")
    println("PASS keyword gate: bounded speech/tail decode; bilingual preset validation and settings round-trip")
    println("PASS StandbyVadBufferTest: 1.5 s ring buffer, standby timing (incl. locked), battery guard, wake detector and settings parsing")
}
