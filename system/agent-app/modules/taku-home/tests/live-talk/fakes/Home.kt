// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members LiveTalk touches.
package org.agentos.agent.home
import android.content.Context
object ScreenState {
  var isUsable = true
  fun usable(context: Context) = isUsable
}
