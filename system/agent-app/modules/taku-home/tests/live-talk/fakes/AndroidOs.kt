// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members LiveTalk touches.
package android.os
object SystemClock { @JvmStatic var now = 100_000L; fun elapsedRealtime(): Long = now }
class PowerManager { val isInteractive = true; val isPowerSaveMode = false }
class ParcelFileDescriptor { var closed = false; fun close() { closed = true } }
class BatteryManager { val isCharging = true; fun getIntProperty(id: Int) = 100; companion object { const val BATTERY_PROPERTY_CAPACITY = 4 } }
