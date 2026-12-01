// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members MossLiveDriver touches.
package okio
class ByteString(private val data: ByteArray) {
  val size get() = data.size
  fun toByteArray() = data
  companion object { fun ByteArray.toByteString() = ByteString(this) }
}
