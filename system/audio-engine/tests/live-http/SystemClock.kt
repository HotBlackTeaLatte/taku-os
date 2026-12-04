// SPDX-License-Identifier: Apache-2.0
// Host-test fake: the tracker's default clock only.
package android.os
object SystemClock { fun elapsedRealtime(): Long = System.nanoTime() / 1_000_000 }
