// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members MossLiveDriver touches.
package android.util
object Log { fun i(tag: String, msg: String) = 0; fun w(tag: String, msg: String) = 0 }
