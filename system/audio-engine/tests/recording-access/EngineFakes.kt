// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.content.Context
import java.io.File
import org.json.JSONObject

class RecordingActivity
internal object RecordingCapture {
    var command: String? = null
    var config = RecordingConfig()
    fun settings() = config
    fun status() = JSONObject().put("enabled", false)
    fun command(action: String) { command = action }
    fun configure(next: RecordingConfig) { config = next }
}
internal object RecordingArchive {
    var unlocked = true
    var lockOnSecondCheck = false
    var calls = 0
    var transcriptions = 0
    fun unlocked(context: Context): Boolean {
        calls++
        return unlocked && !(lockOnSecondCheck && calls >= 2)
    }
    fun transcribe(context: Context, index: RecordingIndex, id: String, language: String) { transcriptions++ }
}
internal object ModelResources {
    fun root(context: Context): File = context.filesDir
    fun vadReady(root: File) = true
}
