// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members LiveTalk touches. Lines are kept so tests can read the connect log.
package android.util
object Log { val lines = mutableListOf<String>(); fun i(tag: String, msg: String): Int { lines.add("$tag $msg"); return 0 } }
