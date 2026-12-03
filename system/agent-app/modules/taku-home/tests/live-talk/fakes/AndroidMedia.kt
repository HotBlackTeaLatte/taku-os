// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members LiveTalk touches.
package android.media
class AudioManager {
  val ringerMode get() = currentMode
  val isMusicActive get() = musicActive
  companion object {
    var musicActive = false
    const val RINGER_MODE_SILENT = 0
    const val RINGER_MODE_VIBRATE = 1
    const val RINGER_MODE_NORMAL = 2
    var currentMode = RINGER_MODE_NORMAL
  }
}
