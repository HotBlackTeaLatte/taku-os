// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members MossLiveDriver touches.
package android.media
class AudioAttributes(val usage: Int) { companion object { const val USAGE_UNKNOWN = 0; const val USAGE_MEDIA = 1; const val USAGE_VOICE_COMMUNICATION = 2; const val USAGE_GAME = 14 } }
class AudioPlaybackConfiguration(val audioAttributes: AudioAttributes)
class AudioManager {
  val activePlaybackConfigurations get() = playing.map { AudioPlaybackConfiguration(AudioAttributes(it)) }
  val isMusicActive get() = musicActive
  companion object { var playing = listOf<Int>(); var musicActive = false }
}
