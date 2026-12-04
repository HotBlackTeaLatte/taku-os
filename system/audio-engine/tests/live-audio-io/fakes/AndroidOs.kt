// SPDX-License-Identifier: Apache-2.0
// Host fakes: only what LiveAudioIo touches. AudioManager can reorder callbacks, drop a device between
// reading the list and selecting it, and accept a selection before applying it.
package android.os
class Looper { companion object { fun getMainLooper()=Looper() } }
class Handler(looper:Looper)
object SystemClock { fun elapsedRealtime()=1000L }
