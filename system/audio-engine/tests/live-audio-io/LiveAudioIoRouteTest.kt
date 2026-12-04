// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Lives in MossWireProtocol.kt, which needs org.json; LiveAudioIo only passes it through. */
internal data class PlaybackChunkAck(val runId: String, val turnId: String, val chunkId: String)

private val earpiece = AudioDeviceInfo(1, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
private val speaker = AudioDeviceInfo(2, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
private val sco = AudioDeviceInfo(10, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
private val usb = AudioDeviceInfo(12, AudioDeviceInfo.TYPE_USB_HEADSET)

private fun check(name: String, condition: Boolean) { if(!condition) throw AssertionError(name) }

/** The real LiveAudioIo over a scriptable AudioManager; callbacks are invoked by hand, in any order. */
private class Fixture(start: AudioDeviceInfo = speaker, present: List<AudioDeviceInfo> = listOf(earpiece, speaker), applyAtOnce: Boolean = true) {
    val manager = AudioManager().apply { communicationDevice = start; availableCommunicationDevices = present; autoApply = applyAtOnce }
    val failure = AtomicReference<String?>()
    val events = mutableListOf<LiveAudioEvent>()
    val io = LiveAudioIo(Context(manager), failure, AtomicBoolean(false), { true }, object : LiveAudioIo.Listener {
        override fun emit(event: LiveAudioEvent) { events.add(event) }
        override fun level(level: Float, frames: Int) {}
        override fun upload(bytes: ByteArray, count: Int) = true
        override fun localSpeechStarted() {}
    })
    init { io.prepare(); io.startCapture() }
    val routes get() = events.filterIsInstance<LiveAudioEvent.Route>().map { "${it.device}/${it.reason}" }
    fun connect(device: AudioDeviceInfo) {
        manager.availableCommunicationDevices = manager.availableCommunicationDevices + device
        manager.callback!!.onAudioDevicesAdded(arrayOf(device))
    }
    fun disconnect(device: AudioDeviceInfo) {
        manager.availableCommunicationDevices = manager.availableCommunicationDevices - device
        manager.callback!!.onAudioDevicesRemoved(arrayOf(device))
    }
    /** Delivers a (possibly stale) platform notification; it does not change the actual device. */
    fun report(device: AudioDeviceInfo?) { manager.listener!!.onCommunicationDeviceChanged(device) }
    /** The platform or the user moves the actual route, then notifies. */
    fun platformSelects(device: AudioDeviceInfo?) { manager.communicationDevice = device; report(device) }
}

fun main() {
    run {
        val f = Fixture()
        f.manager.callback!!.onAudioDevicesAdded(arrayOf(earpiece, speaker))
        check("registration replay switches nothing", f.manager.selections == listOf(2))
        f.connect(sco); f.io.capture()
        check("headset arrival moves Live to it", f.failure.get() == null && f.manager.communicationDevice == sco)
        f.manager.callback!!.onAudioDevicesAdded(arrayOf(sco))
        check("a repeated added callback does not reselect", f.manager.selections == listOf(2, 10))
        f.disconnect(sco); f.io.capture()
        check("headset removal falls back to the speaker", f.failure.get() == null && f.manager.communicationDevice == speaker)
        check("each switch is reported once", f.routes == listOf("bluetooth_sco/device_added", "speaker/device_removed"))
        check("ordinary release restores", f.io.release())
        println("PASS plug/unplug: speaker -> SCO -> speaker with one Route each, release restores")
    }
    run {
        // R1-M1: the headset disappears between reading the list and selecting it.
        val f = Fixture()
        f.manager.beforeSelect = { d -> if(d == sco) f.manager.availableCommunicationDevices = listOf(earpiece, speaker) }
        f.connect(sco); f.io.capture()
        check("a refused headset keeps the usable speaker", f.failure.get() == null && f.manager.communicationDevice == speaker)
        check("no Route for a refused switch", f.routes.isEmpty())
        f.io.release()

        val g = Fixture(sco, listOf(earpiece, speaker, sco))
        g.manager.beforeSelect = { d -> if(d == sco) g.manager.availableCommunicationDevices = listOf(earpiece, speaker) }
        g.platformSelects(earpiece)
        check("a refused current device falls back to the next candidate", g.failure.get() == null && g.manager.communicationDevice == speaker)
        g.io.release()

        val h = Fixture()
        h.manager.beforeSelect = { h.manager.availableCommunicationDevices = listOf(earpiece) }
        h.connect(usb)
        check("Live ends only when every usable device is refused", h.failure.get() == "AUDIO_ROUTE_UNAVAILABLE")
        h.io.release()
        println("PASS refused selection: falls back to a usable device; ends only when none accepts")
    }
    run {
        // R1-M2: the headset Live opened on is unplugged, then Live pauses (mute or cold standby) and resumes.
        val f = Fixture(sco, listOf(earpiece, speaker, sco))
        f.disconnect(sco)
        check("unplugged opening headset falls back", f.failure.get() == null && f.manager.communicationDevice == speaker)
        check("release succeeds although the opening device is gone", f.io.release())
        check("release hands the route back to the platform", f.manager.clearCalls == 1 && f.manager.selection == null)
        f.io.prepare(); f.io.startCapture()
        check("resume after the pause opens on the speaker", f.failure.get() == null && f.manager.communicationDevice == speaker)
        check("second release restores", f.io.release())
        println("PASS unplugged opening device: release succeeds and clears; mute/resume and cold/wake reopen")
    }
    run {
        // R1-M3: a queued report for the opening route and the added callback, in both orders.
        val f = Fixture(earpiece)
        f.manager.availableCommunicationDevices = listOf(earpiece, speaker, sco)
        f.report(speaker)
        f.manager.callback!!.onAudioDevicesAdded(arrayOf(sco))
        check("report first, then added: the new headset is still selected", f.manager.communicationDevice == sco && f.failure.get() == null)
        f.io.release()

        val g = Fixture(earpiece)
        g.connect(sco)
        g.report(speaker)
        check("added first, then the stale report: the headset stays", g.manager.communicationDevice == sco && g.manager.selections == listOf(2, 10))
        g.report(sco)
        g.platformSelects(speaker); g.io.capture()
        check("a user switch to the speaker is kept without selecting again", g.manager.communicationDevice == speaker && g.manager.selections == listOf(2, 10))
        check("the user switch is reported", g.routes.last() == "speaker/platform_changed")
        g.io.release()

        // R2-M1: an earpiece notification queued before our headset selection arrives after it took effect.
        val h = Fixture()
        h.manager.communicationDevice = earpiece
        h.connect(sco)
        h.report(earpiece); h.report(sco)
        check("a stale earpiece report does not undo an applied headset", h.manager.communicationDevice == sco && h.manager.selections == listOf(2, 10) && h.failure.get() == null)
        h.io.release()

        // R2-M2: two user switches; Android sends no extra echo, and an unrelated removal must not steal the route.
        val u = Fixture(sco, listOf(earpiece, speaker, sco, usb))
        u.platformSelects(speaker)
        u.platformSelects(sco)
        u.disconnect(usb)
        check("consecutive user switches are followed", u.manager.communicationDevice == sco && u.manager.selections == listOf(10) && u.failure.get() == null)
        u.io.release()

        // R2-M2: the opening selection completes before the listener exists; no echo is owed for it.
        val o = Fixture(earpiece, listOf(earpiece, speaker, sco, usb))
        check("opening skips the earpiece for the headset", o.manager.communicationDevice == sco)
        o.platformSelects(speaker)
        o.disconnect(usb)
        check("a user switch after opening survives an unrelated removal", o.manager.communicationDevice == speaker && o.manager.selections == listOf(10) && o.failure.get() == null)
        o.io.release()
        println("PASS callback order: stale reports never swallow a new headset or undo a switch; user switches followed")
    }
    run {
        // R1-m1: the platform accepts the selection but applies it later.
        val f = Fixture()
        f.manager.autoApply = false
        f.connect(sco); f.io.capture()
        check("no Route before the switch is in effect", f.routes.isEmpty())
        f.report(speaker); f.io.capture()
        check("an old report while the selection is pending keeps waiting", f.routes.isEmpty() && f.manager.selections == listOf(2, 10))
        f.platformSelects(sco); f.io.capture()
        check("Route once the platform reports it", f.routes == listOf("bluetooth_sco/device_added"))
        f.report(sco); f.io.capture()
        check("Route reported once", f.routes.size == 1)
        f.io.release()

        val g = Fixture()
        g.manager.autoApply = false
        g.connect(sco)
        g.platformSelects(earpiece); g.io.capture()
        check("a selection the platform drops to the earpiece falls back to the speaker",
            g.failure.get() == null && g.manager.selections == listOf(2, 10, 2) && g.manager.selection == speaker)
        g.io.release()

        // R3-M1: an accepted selection whose source is the earpiece is pending, not failed.
        val o = Fixture(earpiece, applyAtOnce = false)
        o.manager.callback!!.onAudioDevicesAdded(arrayOf(earpiece, speaker))
        o.report(earpiece)
        check("opening speaker pending on the earpiece survives the registration replay", o.failure.get() == null && o.manager.selections == listOf(2))
        o.platformSelects(speaker)
        check("and takes effect later", o.failure.get() == null && o.manager.communicationDevice == speaker)
        o.io.release()

        val u = Fixture(sco, listOf(earpiece, speaker, sco))
        u.manager.autoApply = false
        u.manager.communicationDevice = earpiece
        u.disconnect(sco); u.report(earpiece)
        check("unplug fallback pending while the platform sits on the earpiece", u.failure.get() == null && u.manager.selections == listOf(10, 2))
        u.platformSelects(speaker); u.io.capture()
        check("fallback takes effect and is reported once", u.failure.get() == null && u.routes == listOf("speaker/device_removed"))
        u.io.release()

        val r = Fixture(sco, listOf(earpiece, speaker, sco))
        r.manager.autoApply = false
        r.disconnect(sco); r.report(sco)
        check("fallback pending while the removed headset is still reported as actual", r.failure.get() == null && r.manager.selections == listOf(10, 2))
        r.io.release()
        println("PASS late apply: Route only after the platform reports the new device; pending is not failure; failed apply falls back")
    }
}
