// SPDX-License-Identifier: Apache-2.0
// Host fakes: only what LiveAudioIo touches. AudioManager can reorder callbacks, drop a device between
// reading the list and selecting it, and accept a selection before applying it.
package android.media.audiofx
object AudioEffect { const val SUCCESS=0 }
class AcousticEchoCanceler {
    companion object { fun isAvailable()=true; fun create(id:Int)=AcousticEchoCanceler() }
    val enabled=true
    fun setEnabled(value:Boolean)=0
    fun release() {}
}
