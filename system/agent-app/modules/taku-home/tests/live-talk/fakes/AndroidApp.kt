// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members LiveTalk touches.
package android.app
class KeyguardManager { val isKeyguardLocked get() = locked; companion object { var locked = false } }
class NotificationManager {
  val currentInterruptionFilter get() = currentFilter
  companion object {
    const val INTERRUPTION_FILTER_ALL = 1
    const val INTERRUPTION_FILTER_PRIORITY = 2
    var currentFilter = INTERRUPTION_FILTER_ALL
  }
}
