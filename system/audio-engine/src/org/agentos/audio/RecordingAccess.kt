// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

/** A single archive and command path for the local UI and trusted provider. */
internal object RecordingAccess {
    private var archive: RecordingIndex? = null
    @Synchronized fun index(context: Context): RecordingIndex =
        archive ?: RecordingIndex(context.filesDir.resolve("recordings")).also { it.recover(); archive = it }

    fun decode(raw: String?): JSONObject {
        try {
            require(raw == null || raw.length <= 16_000)
            val tokener = JSONTokener(raw ?: "{}")
            val args = tokener.nextValue() as JSONObject
            require(tokener.nextClean() == '\u0000')
            return args
        } catch (_: Exception) { throw AudioFailure("INVALID_ARGUMENT", "Invalid recording arguments") }
    }

    fun execute(context: Context, method: String, args: JSONObject, trusted: Boolean): JSONObject {
        RecordingPolicy.accessError(trusted, RecordingArchive.unlocked(context), method)?.let {
            throw AudioFailure(it, if (it == "UNLOCK_REQUIRED") "Unlock the device first" else "Recording access denied")
        }
        val allowed = when (method) {
            "recording/list" -> setOf("from", "until", "offset", "limit")
            "recording/read", "recording/delete" -> setOf("segmentId")
            "recording/transcribe" -> setOf("segmentId", "language")
            "recording/configure" -> setOf("segmentSeconds", "maxBytes", "vad", "autoTranscribe")
            else -> emptySet()
        }
        if (args.keys().asSequence().any { it !in allowed }) throw AudioFailure("INVALID_ARGUMENT", "Unknown recording parameter")
        for (key in allowed) {
            if (!args.has(key)) continue
            val value = args.opt(key)
            val valid = when (key) {
                "segmentId", "language" -> value is String
                "vad", "autoTranscribe" -> value is Boolean
                "offset", "limit", "segmentSeconds" -> value is Int
                else -> value is Int || value is Long
            }
            if (!valid) throw AudioFailure("INVALID_ARGUMENT", "Invalid recording parameter")
        }
        if (method in setOf("recording/read", "recording/delete", "recording/transcribe") && !args.has("segmentId"))
            throw AudioFailure("INVALID_ARGUMENT", "A segment ID is required")
        return try { when (method) {
            "recording/status" -> RecordingCapture.status()
            "recording/start" -> {
                // The public interface opens the same visible user confirmation as the GUI.
                context.startActivity(Intent(context, RecordingActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                JSONObject().put("state", "CONFIRM_ON_DEVICE")
            }
            "recording/stop", "recording/pause", "recording/resume" -> {
                RecordingCapture.command(method.substringAfter('/'))
                RecordingCapture.status()
            }
            "recording/list" -> {
                val entries = index(context).list(args.optLong("from", 0), args.optLong("until", Long.MAX_VALUE),
                    args.optInt("offset", 0), args.optInt("limit", 50))
                val result = JSONObject().put("segments", JSONArray(entries.map { it.copy(transcript = null).json() }))
                checkUnlocked(context)
                result
            }
            "recording/read" -> {
                val entry = index(context).read(args.getString("segmentId"))
                    ?: throw AudioFailure("NOT_FOUND", "Recording not found")
                val result = entry.json()
                checkUnlocked(context)
                result
            }
            "recording/transcribe" -> {
                RecordingArchive.transcribe(context, index(context), args.getString("segmentId"), args.optString("language", "zh-CN"))
                JSONObject().put("state", "transcribing")
            }
            "recording/delete" -> JSONObject().put("deleted", index(context).delete(args.getString("segmentId")))
            "recording/configure" -> {
                val current = RecordingCapture.settings()
                val config = RecordingConfig(args.optInt("segmentSeconds", current.segmentSeconds), args.optLong("maxBytes", current.maxBytes), args.optBoolean("vad", current.vad))
                require(!args.optBoolean("autoTranscribe"))
                if (config.vad && !ModelResources.vadReady(ModelResources.root(context))) throw AudioFailure("MODEL_UNAVAILABLE", "Local VAD is unavailable")
                checkUnlocked(context)
                if (!index(context).rotate(config.maxBytes)) throw AudioFailure("STORAGE_UNAVAILABLE", "Could not enforce recording limit")
                RecordingCapture.configure(config)
                RecordingCapture.status()
            }
            else -> throw AudioFailure("UNSUPPORTED_OPERATION", "Unknown recording operation")
        } } catch (_: IllegalArgumentException) {
            throw AudioFailure("INVALID_ARGUMENT", "Invalid recording parameter")
        }
    }
    private fun checkUnlocked(context: Context) {
        if (!RecordingArchive.unlocked(context)) throw AudioFailure("UNLOCK_REQUIRED", "Unlock the device first")
    }
}
