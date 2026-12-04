// SPDX-License-Identifier: Apache-2.0
package android.net

class Uri private constructor(val value: String) {
    override fun toString() = value
    companion object { fun parse(value: String) = Uri(value) }
}
