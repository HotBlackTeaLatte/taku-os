// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * One atomic metadata sidecar per closed segment. Only fully sealed audio is published.
 * All files are in an engine-owned private directory. The index never creates an absolute
 * pathname from a caller-supplied identifier.
 */
internal class RecordingIndex(private val root: File) {
    data class Segment(val id: String, val startedAt: Long, val endedAt: Long,
                       val durationMs: Long, val sizeBytes: Long, val state: String = "saved",
                       val transcript: String? = null) {
        fun json() = JSONObject().put("segmentId", id).put("startedAt", startedAt)
            .put("endedAt", endedAt).put("durationMs", durationMs).put("sizeBytes", sizeBytes)
            .put("state", state).apply { transcript?.let { put("transcript", it) } }
    }
    data class Pending(val id: String, val startedAt: Long, val file: File)

    init { check(root.isDirectory || root.mkdirs()) }

    @Synchronized
    fun begin(startedAt: Long): Pending {
        val id = UUID.randomUUID().toString()
        return Pending(id, startedAt, file(id, ".partial"))
    }

    @Synchronized
    fun seal(pending: Pending, endedAt: Long, durationMs: Long): Segment {
        require(durationMs > 0)
        require(endedAt >= pending.startedAt)
        require(pending.file == file(pending.id, ".partial"))
        require(pending.file.isFile && pending.file.length() > 0)
        val segment = Segment(pending.id, pending.startedAt, endedAt, durationMs, pending.file.length())
        // Commit metadata first: if interrupted before the media rename, recovery removes
        // the unpublished entry rather than returning an incomplete audio file.
        FileOutputStream(pending.file, true).use { it.fd.sync() }
        write(segment)
        try {
            Files.move(pending.file.toPath(), audioFile(pending.id).toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (error: Exception) {
            metadata(pending.id).delete()
            throw error
        }
        return segment
    }

    @Synchronized
    fun recover() {
        // A process restart has no active encoder or transcription jobs.
        root.listFiles().orEmpty().forEach { f ->
            if (f.name.endsWith(".partial") || f.name.endsWith(".json.tmp")) f.delete()
            else if (f.name.endsWith(".json")) {
                val id = f.name.removeSuffix(".json")
                val entry = runCatching { read(id) }.getOrNull()
                if (entry == null) {
                    f.delete()
                    runCatching { audioFile(id).delete() }
                } else if (entry.state == "transcribing") {
                    write(entry.copy(state = "failed"))
                }
            } else if (f.name.endsWith(".m4a")) {
                val id = f.name.removeSuffix(".m4a")
                if (runCatching { !metadata(id).isFile }.getOrDefault(true)) f.delete()
            }
        }
    }

    @Synchronized
    fun read(id: String): Segment? {
        val meta = metadata(id)
        val audio = audioFile(id)
        if (!meta.isFile || !audio.isFile) return null
        val value = JSONObject(meta.readText())
        if (value.getString("segmentId") != id || value.getLong("sizeBytes") != audio.length()) return null
        return Segment(id, value.getLong("startedAt"), value.getLong("endedAt"),
            value.getLong("durationMs"), value.getLong("sizeBytes"), value.getString("state"),
            if (value.has("transcript")) value.getString("transcript") else null)
    }

    @Synchronized
    fun list(from: Long = 0L, until: Long = Long.MAX_VALUE, offset: Int = 0, limit: Int = 50): List<Segment> {
        require(from <= until && offset >= 0 && limit in 1..100)
        return all().filter { it.startedAt < until && it.endedAt >= from }
            .sortedWith(compareByDescending<Segment> { it.startedAt }.thenBy { it.id })
            .drop(offset).take(limit)
    }

    @Synchronized
    fun updateTranscript(id: String, state: String, transcript: String? = null): Segment? {
        require(state in listOf("transcribing", "transcribed", "failed"))
        require((state == "transcribed") == (transcript != null))
        val current = read(id) ?: return null
        if (state == "transcribing" && current.state == "transcribing") return null
        if (state != "transcribing" && current.state != "transcribing") return null
        val next = current.copy(state = state, transcript = transcript)
        write(next)
        return next
    }

    @Synchronized
    fun delete(id: String): Boolean {
        val audio = audioFile(id)
        if (audio.exists() && !audio.delete()) return false
        return !metadata(id).exists() || metadata(id).delete()
    }

    @Synchronized
    fun rotate(maxBytes: Long): Boolean {
        val entries = all()
        // Account for sidecars, including transcriptions, as well as media bytes.
        val stored = entries.map { RecordingPolicy.Stored(it.id, it.startedAt, it.sizeBytes + metadata(it.id).length()) }
        return RecordingPolicy.evictions(stored, maxBytes).all { delete(it) }
    }

    @Synchronized
    fun sealedAudio(id: String): File? = read(id)?.let { audioFile(id) }

    private fun all() = root.listFiles().orEmpty().filter { it.name.endsWith(".json") }
        .mapNotNull { runCatching { read(it.name.removeSuffix(".json")) }.getOrNull() }

    private fun write(segment: Segment) {
        val temp = file(segment.id, ".json.tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(segment.json().toString().toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            Files.move(temp.toPath(), metadata(segment.id).toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temp.delete() }
    }

    private fun file(id: String, suffix: String): File {
        require(runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false))
        return File(root, id + suffix)
    }
    private fun metadata(id: String) = file(id, ".json")
    private fun audioFile(id: String) = file(id, ".m4a")
}
