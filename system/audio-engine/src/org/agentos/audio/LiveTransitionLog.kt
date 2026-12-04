// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/**
 * Durable record of Live Talk, always-on wake and engine lifecycle state changes, kept as a
 * bounded JSONL file so it survives the engine process being stopped or killed. Only state names
 * and reasons are recorded: never transcripts, audio, tool text or credentials.
 *
 * [subject] is `live`, `wake` or `engine`; [aspect] separates independent state machines of one
 * subject (Live `connection` and `standby`). A repeated state for the same subject, aspect and
 * session is dropped, so periodic updates (connection quality, wake polling) do not flood the log.
 */
class LiveTransitionLog(private val file: File, private val capacity: Int = 200,
    private val clock: () -> Long = System::currentTimeMillis) {
    private val entries = ArrayDeque<JSONObject>()
    private val latest = HashMap<String, String>()
    private var lines = 0

    init { load() }

    @Synchronized
    fun record(subject: String, state: String, reason: String = "", session: String = "", aspect: String = ""): Boolean {
        val key = "$subject\n$aspect\n$session"
        val value = "$state\n$reason"
        if (latest[key] == value) return false
        latest[key] = value
        // An ended session reports nothing more; forget its states so the map stays small.
        if (state == "ended" && session.isNotEmpty()) latest.keys.removeAll { it.endsWith("\n$session") }
        val entry = JSONObject().put("at", clock()).put("subject", subject).put("state", state)
        if (aspect.isNotEmpty()) entry.put("aspect", aspect)
        if (reason.isNotEmpty()) entry.put("reason", reason)
        if (session.isNotEmpty()) entry.put("session", session)
        entries.addLast(entry)
        while (entries.size > capacity) entries.removeFirst()
        try {
            file.parentFile?.mkdirs()
            if (lines + 1 > capacity * 2) compact() else {
                file.appendText(entry.toString() + "\n")
                lines++
            }
        } catch (_: Exception) {
            // Diagnostics never break audio; the in-memory copy still answers reads.
        }
        return true
    }

    /** The most recent Live Talk end, or null when none is on record. */
    @Synchronized
    fun lastEndReason(): JSONObject? = entries.lastOrNull { it.optString("subject") == "live" && it.optString("state") == "ended" }
        ?.let { JSONObject(it.toString()) }

    @Synchronized
    fun read(limit: Int = capacity): JSONObject {
        val list = JSONArray()
        entries.toList().takeLast(limit.coerceIn(1, capacity)).forEach { list.put(JSONObject(it.toString())) }
        return JSONObject().put("transitions", list).put("lastEndReason", lastEndReason() ?: JSONObject.NULL)
    }

    private fun load() {
        if (!file.isFile) return
        try {
            file.forEachLine { line ->
                lines++
                val entry = try { JSONObject(line) } catch (_: Exception) { return@forEachLine }
                if (entry.optString("subject").isEmpty() || entry.optString("state").isEmpty()) return@forEachLine
                entries.addLast(entry)
                if (entries.size > capacity) entries.removeFirst()
            }
        } catch (_: Exception) {
            // An unreadable file starts a fresh log on the next compaction.
        }
        // A new process starts a new run: the first state after restart is always recorded.
    }

    private fun compact() {
        val temporary = File(file.path + ".tmp")
        temporary.writeText(entries.joinToString("") { it.toString() + "\n" })
        if (!temporary.renameTo(file)) throw IllegalStateException("compaction failed")
        lines = entries.size
    }

    companion object {
        @Volatile private var shared: LiveTransitionLog? = null

        fun shared(context: android.content.Context): LiveTransitionLog = shared ?: synchronized(this) {
            shared ?: LiveTransitionLog(File(context.applicationContext.filesDir, "live-transitions.jsonl")).also { shared = it }
        }
    }
}
