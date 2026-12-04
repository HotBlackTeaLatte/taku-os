// SPDX-License-Identifier: Apache-2.0
// Minimal host stand-ins for the Android types AudioOpenAccessProvider touches; behaviour is scripted by the test.
package android.os

class Bundle {
    private val strings = HashMap<String, String?>()
    val isEmpty get() = strings.isEmpty()
    fun putString(key: String, value: String?) { strings[key] = value }
    fun getString(key: String): String? = strings[key]
}
class Binder {
    companion object {
        var caller = 0
        fun getCallingUid() = caller
        fun clearCallingIdentity() = 7L
        fun restoreCallingIdentity(token: Long) { check(token == 7L) }
    }
}
class Process {
    companion object {
        const val SYSTEM_UID = 1000
        const val SHELL_UID = 2000
        fun myUid() = 10_050
    }
}
