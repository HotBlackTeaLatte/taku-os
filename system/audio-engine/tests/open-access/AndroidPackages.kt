// SPDX-License-Identifier: Apache-2.0
package android.content.pm

/** Packages per UID and the set of packages signed with the platform key. */
class PackageManager {
    val packages = HashMap<Int, Array<String>>()
    val platformSigned = HashSet<String>()
    fun getPackagesForUid(uid: Int): Array<String>? = packages[uid]
    fun checkSignatures(first: String, second: String): Int =
        if (first == "android" && second in platformSigned) SIGNATURE_MATCH else SIGNATURE_NO_MATCH
    companion object {
        const val SIGNATURE_MATCH = 0
        const val SIGNATURE_NO_MATCH = -3
    }
}
