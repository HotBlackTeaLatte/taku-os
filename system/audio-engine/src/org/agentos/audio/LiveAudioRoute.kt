// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.media.AudioDeviceInfo

/**
 * Which communication device Live Talk plays and records through. Pure rules over device ids and
 * types so they run on the host; [LiveAudioIo] feeds them from `AudioManager`.
 *
 * Live Talk is hands-free: the earpiece is never used. A headset the user just connected wins, a
 * device the platform or user switched to is accepted, otherwise the current device stays, and when
 * it disappears the best remaining device (headsets first, then the speaker) takes over.
 */
internal object LiveAudioRoute {
    data class Device(val id: Int, val type: Int)

    /** Headsets and hearing aids, in the order picked when nothing else decides. */
    private val headsets = listOf(
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_HEARING_AID,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_DEVICE,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
    )

    fun usable(type: Int): Boolean = type != AudioDeviceInfo.TYPE_BUILTIN_EARPIECE

    fun headset(type: Int): Boolean = type in headsets

    /** Lower is preferred; unknown device kinds rank after the speaker so they are never picked by default. */
    private fun rank(type: Int): Int = when {
        headset(type) -> headsets.indexOf(type)
        type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> headsets.size
        else -> headsets.size + 1
    }

    /**
     * The device to route to, or null when no usable communication device exists. [prefer] (a
     * newly connected headset or the device the platform just switched to) wins when it is usable
     * and available; then the [current] device; then the best ranked one.
     */
    fun choose(available: List<Device>, current: Int, prefer: Device? = null): Device? {
        val usable = available.filter { usable(it.type) }
        prefer?.let { wanted -> usable.firstOrNull { it.id == wanted.id }?.let { return it } }
        usable.firstOrNull { it.id == current }?.let { return it }
        return usable.minByOrNull { rank(it.type) }
    }

    /** The best headset among devices whose ids were not in [known]; null when none arrived. */
    fun arrived(known: Set<Int>, available: List<Device>): Device? =
        available.filter { it.id !in known && headset(it.type) }.minByOrNull { rank(it.type) }

    /** Stable lowercase name for logs and the transition log; never an address or product name. */
    fun name(type: Int): String = when(type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "ble_headset"
        AudioDeviceInfo.TYPE_BLE_SPEAKER -> "ble_speaker"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth_sco"
        AudioDeviceInfo.TYPE_HEARING_AID -> "hearing_aid"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "usb_headset"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "usb_device"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "wired_headset"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "wired_headphones"
        else -> "type_$type"
    }
}
