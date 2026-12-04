// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members MossLiveDriver touches.
package android.app
class KeyguardManager { val isKeyguardLocked get() = locked; companion object { var locked = false } }
class NotificationManager { val currentInterruptionFilter = 1; companion object { const val INTERRUPTION_FILTER_ALL = 1 } }
