// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.*
import android.os.*
import java.io.FileNotFoundException

/** Shell/root bootstrap only; the manifest requires DUMP and CLI pipes require Binder UID check. */
class AudioBridgeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) { AudioCliHost.start(context.applicationContext) }
}

/** The CLI binding lives only while a socketpair attaches or remains connected. */
internal object AudioCliHost {
    private val main = Handler(Looper.getMainLooper())
    private val readyLock = Object()
    private var activeSocket: AudioSocket? = null
    private var context: Context? = null
    private var bound = false
    private var peers = 0
    private val pending = java.util.ArrayDeque<Runnable>()
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {}
        override fun onServiceDisconnected(name: ComponentName) { release() }
        override fun onBindingDied(name: ComponentName) { release() }
        override fun onNullBinding(name: ComponentName) { release() }
    }

    fun register(socket: AudioSocket) {
        synchronized(readyLock) {
            activeSocket = socket
            readyLock.notifyAll()
        }
    }

    fun unregister(socket: AudioSocket) {
        synchronized(readyLock) {
            if (activeSocket === socket) activeSocket = null
            readyLock.notifyAll()
        }
    }

    fun attachPipe(context: Context, callerUid: Int): ParcelFileDescriptor {
        if (!AudioSocket.isCallerAuthorized(callerUid)) throw SecurityException("PERMISSION_DENIED")
        if (Looper.myLooper() == Looper.getMainLooper()) throw FileNotFoundException("Audio pipe must attach off main thread")
        main.post { start(context.applicationContext) }
        val deadline = SystemClock.uptimeMillis() + 5000
        val socket = synchronized(readyLock) {
            while (activeSocket == null) {
                val remaining = deadline - SystemClock.uptimeMillis()
                if (remaining <= 0) break
                try {
                    readyLock.wait(remaining)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            activeSocket
        } ?: throw FileNotFoundException("Audio service unavailable")
        val pair = ParcelFileDescriptor.createSocketPair()
        try {
            socket.attach(pair[0], callerUid)
            return pair[1]
        } catch (error: Throwable) {
            runCatching { pair[0].close() }
            runCatching { pair[1].close() }
            throw error
        }
    }

    fun start(context: Context) {
        if (!bound) {
            this.context = context
            bound = context.bindService(Intent().setComponent(ComponentName(context, AudioEngineService::class.java)), connection, Context.BIND_AUTO_CREATE)
            if (!bound) { this.context = null; return }
        }
        val expiry = object : Runnable { override fun run() { pending.remove(this); releaseIfIdle() } }
        pending.addLast(expiry); main.postDelayed(expiry, 7000)
    }

    fun attached() {
        peers++
        pending.pollFirst()?.let { main.removeCallbacks(it) }
    }

    fun detached() { peers--; releaseIfIdle() }
    private fun releaseIfIdle() { if (peers == 0 && pending.isEmpty()) release() }
    private fun release() {
        pending.forEach { main.removeCallbacks(it) }; pending.clear()
        if (bound) context?.let { runCatching { it.unbindService(connection) } }
        bound = false; context = null
    }
}
