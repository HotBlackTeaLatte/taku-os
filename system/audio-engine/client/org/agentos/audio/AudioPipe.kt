// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.AttributionSource
import android.net.Uri
import android.os.Binder
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import java.io.FileInputStream
import java.io.FileOutputStream

/** Authorized adb/device transport using an anonymous Binder-transferred socketpair. */
object AudioPipe {
    private const val AUTHORITY = "org.agentos.audio.open-access"

    private fun openPipe(): ParcelFileDescriptor {
        val am = Class.forName("android.app.ActivityManager").getDeclaredMethod("getService").invoke(null)
            ?: error("ActivityManager unavailable")
        val token = Binder()
        val holder = am.javaClass.getMethod(
            "getContentProviderExternal",
            String::class.java,
            Int::class.javaPrimitiveType,
            IBinder::class.java,
            String::class.java,
        ).invoke(am, AUTHORITY, 0, token, "*audio-pipe*")
            ?: error("Audio provider unavailable")
        var provider: Any? = null
        try {
            provider = holder.javaClass.getField("provider").get(holder)
                ?: error("Audio provider binder unavailable")
            val pkg = when (Process.myUid()) {
                0 -> "root"
                Process.SHELL_UID -> "com.android.shell"
                else -> null
            }
            val source = AttributionSource.Builder(Process.myUid())
                .apply { if (pkg != null) setPackageName(pkg) }
                .build()
            val openFile = provider.javaClass.methods.first {
                it.name == "openFile" && it.parameterTypes.size == 4 &&
                    it.parameterTypes[0] == AttributionSource::class.java &&
                    it.parameterTypes[1] == Uri::class.java &&
                    it.parameterTypes[2] == String::class.java
            }
            val uri = Uri.parse("content://$AUTHORITY/cli/attach")
            return openFile.invoke(provider, source, uri, "rw", null) as? ParcelFileDescriptor
                ?: error("Audio provider returned no pipe")
        } finally {
            if (provider != null) {
                runCatching {
                    am.javaClass.getMethod(
                        "removeContentProviderExternalAsUser",
                        String::class.java,
                        IBinder::class.java,
                        Int::class.javaPrimitiveType,
                    ).invoke(am, AUTHORITY, token, 0)
                }
            }
        }
    }

    @JvmStatic fun main(args: Array<String>) {
        try {
            openPipe().use { pfd ->
                val fd = pfd.fileDescriptor
                val output = FileOutputStream(fd)
                Thread({
                    try {
                        System.`in`.copyTo(output)
                        output.flush()
                        Os.shutdown(fd, OsConstants.SHUT_WR)
                    } catch (_: Exception) {
                        runCatching { pfd.close() }
                    }
                }, "audio-pipe-input").apply { isDaemon = true; start() }
                FileInputStream(fd).copyTo(System.out)
                System.out.flush()
            }
        } catch (error: Exception) {
            System.err.println("AudioPipe: " + error.javaClass.simpleName + ": " + error.message)
            println(JSONObject().put("type", "transportError").put("message", "Audio bridge unavailable").toString())
        }
    }
}
