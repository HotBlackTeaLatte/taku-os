// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members MossLiveDriver touches.
package android.content
open class Context {
  fun <T> getSystemService(type: Class<T>): T = type.getDeclaredConstructor().newInstance()
  fun checkSelfPermission(name: String): Int = 0
}
