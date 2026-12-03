// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members MossLiveDriver touches.
package android.os
object SystemClock { @JvmStatic var now = 100_000L; fun elapsedRealtime(): Long = now }
class PowerManager { val isInteractive = true; val isPowerSaveMode get() = saver; companion object { var saver = false } }
class ParcelFileDescriptor { fun close() {} }
class BatteryManager { val isCharging get() = charging; fun getIntProperty(id: Int) = level
  companion object { const val BATTERY_PROPERTY_CAPACITY = 4; var level = 100; var charging = true } }
class Looper
/** Tasks posted with a delay run only when a test calls [runDue]. */
class Handler(looper: Looper) {
  fun postDelayed(task: Runnable, delay: Long): Boolean { pending.add(SystemClock.now + delay to task); return true }
  fun removeCallbacks(task: Runnable) { pending.removeAll { it.second === task } }
  companion object {
    val pending = mutableListOf<Pair<Long, Runnable>>()
    fun runDue() { while(true) { val due = pending.filter { it.first <= SystemClock.now }.minByOrNull { it.first } ?: break; pending.remove(due); due.second.run() } }
  }
}
class HandlerThread(name: String) { val looper = Looper(); fun start() {}; fun quitSafely() = true }
