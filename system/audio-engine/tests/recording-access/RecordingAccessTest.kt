// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import org.json.JSONObject
import java.nio.file.Files

fun main() {
    val dir = Files.createTempDirectory("recording-access-test").toFile()
    try {
        val context = Context(dir)
        val secret = "test-private-transcript"
        val index = RecordingAccess.index(context)
        val pending = index.begin(10)
        pending.file.writeBytes(byteArrayOf(1, 2, 3))
        val segment = index.seal(pending, 20, 10)
        index.updateTranscript(segment.id, "transcribing")
        index.updateTranscript(segment.id, "transcribed", secret)
        val args = JSONObject().put("segmentId", segment.id)
        fun call(method: String, input: JSONObject = JSONObject(), trusted: Boolean = true) =
            RecordingAccess.execute(context, "recording/$method", input, trusted)
        fun denied(code: String, operation: () -> Unit) =
            check((runCatching(operation).exceptionOrNull() as? AudioFailure)?.code == code)
        for (method in listOf("list", "read", "transcribe", "delete", "start", "resume", "configure")) {
            RecordingArchive.unlocked = false
            denied("UNLOCK_REQUIRED") { call(method, args) }
            RecordingArchive.unlocked = true
            denied("PERMISSION_DENIED") { call(method, args, false) }
        }
        check(index.read(segment.id)?.transcript == secret)
        check(RecordingArchive.transcriptions == 0 && context.activityStarts == 0)
        check(!call("list").toString().contains(secret))
        check(call("read", args).getString("transcript") == secret)
        RecordingArchive.calls = 0; RecordingArchive.lockOnSecondCheck = true
        denied("UNLOCK_REQUIRED") { call("read", args) }
        RecordingArchive.calls = 0
        denied("UNLOCK_REQUIRED") { call("list") }
        RecordingArchive.lockOnSecondCheck = false
        RecordingArchive.unlocked = false
        check(!call("status").toString().contains(secret))
        call("pause"); check(RecordingCapture.command == "pause")
        call("stop"); check(RecordingCapture.command == "stop")
        RecordingArchive.unlocked = true
        check(call("start").getString("state") == "CONFIRM_ON_DEVICE")
        check(context.activityStarts == 1)
        check(!call("status").getBoolean("enabled")) // merely opening UI cannot start capture
        denied("INVALID_ARGUMENT") { call("read", JSONObject().put("segmentId", "../secret")) }
        denied("INVALID_ARGUMENT") { call("configure", JSONObject().put("segmentSeconds", "300")) }
        denied("INVALID_ARGUMENT") { call("configure", JSONObject().put("autoTranscribe", true)) }
        call("transcribe", args); check(RecordingArchive.transcriptions == 1)
        call("delete", args)
        check(index.read(segment.id) == null)
        println("RecordingAccessTest passed: D3 on dispatch and response, third-party denial, explicit confirmation, metadata only list, local transcript and mutation")
    } finally { dir.deleteRecursively() }
}
