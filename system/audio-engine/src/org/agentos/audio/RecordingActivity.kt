// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject

/** Visible local consent and history screen. Never displays archive content on keyguard. */
class RecordingActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var status: TextView
    private lateinit var list: LinearLayout
    private var dialog: AlertDialog? = null
    private var player: android.media.MediaPlayer? = null
    private val tick = object : Runnable {
        override fun run() {
            if (!RecordingArchive.unlocked(this@RecordingActivity)) { finish(); return }
            status.text = RecordingCapture.status().let {
                when {
                    !it.optBoolean("enabled") -> if (it.isNull("lastStopReason")) "Recording off" else "Recording stopped: " + it.getString("lastStopReason")
                    it.optBoolean("recording") -> "Microphone recording"
                    else -> "Paused: " + (if (it.isNull("reason")) "pending" else it.getString("reason"))
                }
            }
            main.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }
        setContentView(ScrollView(this).apply { addView(root) })
        status = TextView(this).also(root::addView)
        root.addView(TextView(this).apply { text = "Record only when everyone present agrees. Audio is stored on this device, including while the screen is locked. Stop at any time from the persistent notification." })
        button(root, "Start recording") {
            dialog = AlertDialog.Builder(this).setTitle("Start recording?")
                .setMessage("Microphone recording continues in the background and on the lock screen until stopped. Confirm everyone present consents.")
                .setNegativeButton("Cancel", null).setPositiveButton("Start") { _, _ ->
                    perform { RecordingCapture.start(this); JSONObject() }
                }.show().also { it.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        }
        for ((label, action) in listOf("Pause" to "pause", "Resume" to "resume", "Stop" to "stop")) {
            button(root, label) { perform { call("recording/$action") } }
        }
        button(root, "Recording limits") {
            val fields = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val settings = RecordingCapture.status()
            val seconds = android.widget.EditText(this).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER; hint = "Segment seconds (60–900)"; setText(settings.getInt("segmentSeconds").toString()) }
            val mb = android.widget.EditText(this).apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER; hint = "Storage MiB (10–2048)"; setText((settings.getLong("maxBytes") / 1048576).toString()) }
            val vad = android.widget.CheckBox(this).apply { text = "Skip silence (local VAD)"; isChecked = settings.optBoolean("vad") }
            fields.addView(seconds); fields.addView(mb); fields.addView(vad)
            dialog = AlertDialog.Builder(this).setTitle("Recording limits").setView(fields)
                .setNegativeButton("Cancel", null).setPositiveButton("Save") { _, _ ->
                    perform { call("recording/configure", JSONObject().put("segmentSeconds", seconds.text.toString().toInt()).put("maxBytes", mb.text.toString().toInt().toLong() * 1048576).put("vad", vad.isChecked)) }
                }.show().also { it.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
        }
        button(root, "Stop playback") { stopPlayback() }
        button(root, "Refresh recordings") { reload() }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }.also(root::addView)
    }
    override fun onResume() {
        super.onResume()
        if (!RecordingArchive.unlocked(this)) { finish(); return }
        main.post(tick)
        reload()
    }
    override fun onPause() {
        main.removeCallbacks(tick)
        dialog?.dismiss()
        stopPlayback()
        list.removeAllViews()
        super.onPause()
    }
    private fun call(method: String, args: JSONObject = JSONObject()) =
        RecordingAccess.execute(this, method, args, true)
    private fun perform(action: () -> JSONObject) {
        try { action() } catch (e: AudioFailure) {
            android.widget.Toast.makeText(this, e.message, android.widget.Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            android.widget.Toast.makeText(this, "Recording operation unavailable", android.widget.Toast.LENGTH_LONG).show()
        }
    }
    private fun reload() {
        list.removeAllViews()
        perform {
            val entries = call("recording/list").getJSONArray("segments")
            for (i in 0 until entries.length()) {
                val entry = entries.getJSONObject(i)
                val id = entry.getString("segmentId")
                val args = JSONObject().put("segmentId", id)
                button(list, "Play " + java.text.DateFormat.getDateTimeInstance().format(java.util.Date(entry.getLong("startedAt")))) {
                    perform { play(id); JSONObject() }
                }
                button(list, java.text.DateFormat.getDateTimeInstance().format(java.util.Date(entry.getLong("startedAt")))) {
                    perform {
                        val detail = call("recording/read", args)
                        if (!RecordingArchive.unlocked(this)) return@perform JSONObject()
                        dialog = AlertDialog.Builder(this).setTitle("Recording")
                            .setMessage(detail.optString("transcript", "Not transcribed"))
                            .setPositiveButton("Close", null)
                            .setNeutralButton("Transcribe") { _, _ -> perform { call("recording/transcribe", args) } }
                            .setNegativeButton("Delete") { _, _ ->
                                dialog = AlertDialog.Builder(this).setTitle("Delete this recording?")
                                    .setNegativeButton("Cancel", null).setPositiveButton("Delete") { _, _ ->
                                        perform { call("recording/delete", args) }; reload()
                                    }.show().also { it.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
                            }.show().also { it.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE) }
                        JSONObject()
                    }
                }
            }
            JSONObject()
        }
    }
    private fun stopPlayback() {
        player?.release()
        player = null
        RecordingCapture.setBusy(this, false)
    }
    private fun play(id: String) {
        if (!RecordingArchive.unlocked(this)) throw AudioFailure("UNLOCK_REQUIRED", "Unlock the device first")
        stopPlayback()
        val file = RecordingAccess.index(this).sealedAudio(id) ?: throw AudioFailure("NOT_FOUND", "Recording not found")
        RecordingCapture.setBusy(this, true)
        try {
            val next = android.media.MediaPlayer()
            player = next
            next.setDataSource(file.path)
            next.setOnPreparedListener {
                if (RecordingArchive.unlocked(this) && player === it) it.start() else stopPlayback()
            }
            next.setOnCompletionListener { stopPlayback() }
            next.setOnErrorListener { _, _, _ -> stopPlayback(); true }
            next.prepareAsync()
        } catch (error: Exception) { stopPlayback(); throw error }
    }
    private fun button(parent: LinearLayout, label: String, click: () -> Unit) {
        parent.addView(Button(this).apply { text = label; setOnClickListener { click() } })
    }
}
