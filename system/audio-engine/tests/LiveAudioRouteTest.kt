// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.media.AudioDeviceInfo
import org.agentos.audio.LiveAudioRoute.Device

private fun check(name: String, condition: Boolean) { if(!condition) throw AssertionError(name) }

private val earpiece = Device(1, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
private val speaker = Device(2, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
private val sco = Device(10, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
private val ble = Device(11, AudioDeviceInfo.TYPE_BLE_HEADSET)
private val usb = Device(12, AudioDeviceInfo.TYPE_USB_HEADSET)
private val wired = Device(13, AudioDeviceInfo.TYPE_WIRED_HEADSET)
private val dock = Device(14, AudioDeviceInfo.TYPE_DOCK)

fun main() {
    // Opening: the platform's current device unless it is the earpiece; otherwise headsets before the speaker.
    check("open keeps the current speaker", LiveAudioRoute.choose(listOf(earpiece, speaker), speaker.id) == speaker)
    check("open keeps a current headset", LiveAudioRoute.choose(listOf(earpiece, speaker, sco), sco.id) == sco)
    check("open never uses the earpiece", LiveAudioRoute.choose(listOf(earpiece, speaker), earpiece.id) == speaker)
    check("open prefers a connected headset over the speaker", LiveAudioRoute.choose(listOf(earpiece, speaker, sco), earpiece.id) == sco)
    check("open ranks LE Audio over classic Bluetooth", LiveAudioRoute.choose(listOf(speaker, sco, ble), 0) == ble)
    check("open never picks an unknown device kind over the speaker", LiveAudioRoute.choose(listOf(dock, speaker), 0) == speaker)
    check("no usable device", LiveAudioRoute.choose(listOf(earpiece), earpiece.id) == null)
    check("no device at all", LiveAudioRoute.choose(emptyList(), 0) == null)

    // Putting on a Bluetooth headset mid-session moves Live to it.
    val known = setOf(earpiece.id, speaker.id)
    val arrivedSco = LiveAudioRoute.arrived(known, listOf(earpiece, speaker, sco))
    check("headset arrival is detected", arrivedSco == sco)
    check("arrival switches from the speaker", LiveAudioRoute.choose(listOf(earpiece, speaker, sco), speaker.id, arrivedSco) == sco)
    check("devices already present are not arrivals", LiveAudioRoute.arrived(setOf(earpiece.id, speaker.id, sco.id), listOf(earpiece, speaker, sco)) == null)
    check("a new speaker or earpiece is not an arrival", LiveAudioRoute.arrived(emptySet(), listOf(earpiece, speaker)) == null)
    check("an unknown device kind is not an arrival", LiveAudioRoute.arrived(known, listOf(earpiece, speaker, dock)) == null)

    // Plugging USB audio while on Bluetooth: the newest headset wins.
    val arrivedUsb = LiveAudioRoute.arrived(setOf(earpiece.id, speaker.id, sco.id), listOf(earpiece, speaker, sco, usb))
    check("usb arrival is detected", arrivedUsb == usb)
    check("usb arrival switches from bluetooth", LiveAudioRoute.choose(listOf(earpiece, speaker, sco, usb), sco.id, arrivedUsb) == usb)

    // Taking the headset off: fall back to the next best device, never end the session.
    check("bluetooth removed falls back to the speaker", LiveAudioRoute.choose(listOf(earpiece, speaker), sco.id) == speaker)
    check("usb removed falls back to the remaining bluetooth", LiveAudioRoute.choose(listOf(earpiece, speaker, sco), usb.id) == sco)
    check("wired removed with bluetooth present", LiveAudioRoute.choose(listOf(earpiece, speaker, sco), wired.id) == sco)

    // The platform reports a different device.
    check("platform fallback to the earpiece is overridden", LiveAudioRoute.choose(listOf(earpiece, speaker), sco.id, earpiece) == speaker)
    check("platform earpiece while the headset is still there keeps the headset", LiveAudioRoute.choose(listOf(earpiece, speaker, sco), sco.id, earpiece) == sco)
    check("a user switch to the speaker is accepted", LiveAudioRoute.choose(listOf(earpiece, speaker, sco), sco.id, speaker) == speaker)
    check("a platform choice that is not available is ignored", LiveAudioRoute.choose(listOf(earpiece, speaker), speaker.id, sco) == speaker)
    check("a current unknown device kind is kept", LiveAudioRoute.choose(listOf(dock, speaker), dock.id) == dock)

    check("names carry no address", LiveAudioRoute.name(AudioDeviceInfo.TYPE_BLUETOOTH_SCO) == "bluetooth_sco" && LiveAudioRoute.name(999) == "type_999")
    println("LiveAudioRouteTest passed")
}
