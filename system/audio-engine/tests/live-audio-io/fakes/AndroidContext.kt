// SPDX-License-Identifier: Apache-2.0
// Host fakes: only what LiveAudioIo touches. AudioManager can reorder callbacks, drop a device between
// reading the list and selecting it, and accept a selection before applying it.
package android.content
import android.media.AudioManager
import java.util.concurrent.Executor
class Context(val audio:AudioManager) {
    fun <T> getSystemService(type:Class<T>):T=type.cast(audio)
    val mainExecutor=Executor { it.run() }
}
