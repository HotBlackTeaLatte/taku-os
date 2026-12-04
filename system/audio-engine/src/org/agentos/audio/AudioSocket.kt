// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.os.*
import android.system.Os
import android.system.OsConstants
import org.json.JSONObject
import java.io.BufferedReader
import java.io.Closeable
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets

/** CLI only: caller identity comes from Binder UID at openFile(/cli/attach), never JSON. */
class AudioSocket(private val receive: (Message) -> Unit) : Closeable {
    companion object {
        @JvmStatic
        fun isCallerAuthorized(uid: Int): Boolean = uid == 0 || uid == 2000
    }

    private val main = Handler(Looper.getMainLooper())
    private val closed = java.util.concurrent.atomic.AtomicBoolean()
    private val connections = java.util.concurrent.ConcurrentHashMap.newKeySet<ParcelFileDescriptor>()

    fun attach(serverPfd: ParcelFileDescriptor, uid: Int) {
        if (closed.get() || !isCallerAuthorized(uid)) {
            runCatching { serverPfd.close() }
            return
        }
        connections.add(serverPfd)
        if (closed.get()) {
            connections.remove(serverPfd)
            runCatching { serverPfd.close() }
            return
        }
        Thread({ serve(serverPfd, uid) }, "audio-cli-peer").apply {
            isDaemon = true
            start()
        }
    }

    private fun serve(serverPfd: ParcelFileDescriptor, uid: Int) {
        var reply: Messenger? = null
        var writer: Thread? = null
        var attached = false
        try {
            serverPfd.use { pfd ->
                if (!isCallerAuthorized(uid)) return
                main.post { AudioCliHost.attached() }; attached = true
                val output = FileOutputStream(pfd.fileDescriptor)
                val outgoing = java.util.concurrent.ArrayBlockingQueue<String>(128)
                writer = Thread({
                    try {
                        while (true) {
                            output.write((outgoing.take() + "\n").toByteArray(StandardCharsets.UTF_8))
                            output.flush()
                        }
                    } catch (_: Exception) {
                        runCatching { pfd.close() }
                    }
                }, "audio-cli-output").apply { isDaemon = true; start() }
                reply = Messenger(Handler(Looper.getMainLooper()) { message ->
                    if (!outgoing.offer(message.data.getString("json", "{}"))) runCatching { pfd.close() }
                    true
                })
                val input = BufferedReader(InputStreamReader(FileInputStream(pfd.fileDescriptor), StandardCharsets.UTF_8))
                while (!closed.get()) {
                    val line = input.readLine() ?: break
                    require(line.length <= 40000)
                    val request = JSONObject(line)
                    val message = Message.obtain(null, 1).apply {
                        sendingUid = uid; replyTo = reply
                        data = Bundle().apply {
                            putString("id", request.getString("id"))
                            putString("method", request.getString("method"))
                            putString("params", request.optJSONObject("params")?.toString() ?: "{}")
                        }
                    }
                    main.post { receive(message) }
                }
            }
        } catch (_: Exception) {
        } finally {
            writer?.interrupt()
            connections.remove(serverPfd)
            main.post {
                reply?.let { callback -> receive(Message.obtain(null, 2).apply { sendingUid = uid; replyTo = callback }) }
                if (attached) AudioCliHost.detached()
            }
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        connections.forEach { pfd ->
            runCatching { Os.shutdown(pfd.fileDescriptor, OsConstants.SHUT_RDWR) }
            runCatching { pfd.close() }
        }
        connections.clear()
    }
}
