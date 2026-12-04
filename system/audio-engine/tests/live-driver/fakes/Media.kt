// SPDX-License-Identifier: Apache-2.0
// Host-test fake: only the members MossLiveDriver touches.
package org.agentos.audio
import android.content.Context
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
internal open class LiveOutputTurn(val id: String, val inputId: String?) {
  val text = StringBuilder(); var final = false; var interrupted = false; var complete = false
  var pendingBytes = 0; var startFrame = -1L
}
internal class LiveAudioIo(context: Context, failure: AtomicReference<String?>, stopped: AtomicBoolean,
  allowed: () -> Boolean, private val listener: Listener, rate: Int) {
  interface Listener {
    fun emit(event: LiveAudioEvent); fun level(level: Float, frames: Int); fun upload(bytes: ByteArray, count: Int): Boolean
    fun localSpeechStarted(); fun localSpeechMayEnd(): Boolean; fun speechChanged(active: Boolean)
    fun remember(turn: LiveOutputTurn); fun chunkPlayed(ack: PlaybackChunkAck); fun turnPlayed(turn: LiveOutputTurn)
  }
  var active = false; var speaking = false; var prepared = false; var capturing = false
  var outputRate = rate; var prepares = 0; var reconfigures = 0; var released = 0
  var routeMs: Long? = null; var recordAecMs: Long? = null; var trackMs: Long? = null
  val outputs = ArrayDeque<LiveOutputTurn>()
  val capturedFrames = 0L; val uploadedFrames = 0L; val playbackFrames = 0L
  fun prepare() { check(!prepared) { "prepared twice" }; prepared = true; active = true; prepares++; routeMs = 5; recordAecMs = 7; trackMs = 3 }
  fun startCapture() { if(!prepared) prepare(); capturing = true }
  fun reconfigureOutputRate(rate: Int) { if(rate != outputRate) { check(!capturing) { "rate change after capture" }; outputRate = rate; reconfigures++ } }
  fun start() { if(!prepared) prepare(); startCapture() }
  /** With [captureUpload] capture hands a frame to the driver's upload, as the real recorder loop does. */
  fun resumeClock() {}; fun stopNow() {}; fun capture() { if(captureUpload) listener.upload(byteArrayOf(1, 2), 2) }; fun play() {}
  fun release(): Boolean { active = false; prepared = false; capturing = false; released++; return true }; fun clear() { outputs.clear() }
  fun setSpeech(value: Boolean) { speaking = value; listener.speechChanged(value) }
  /** Like the real one, a fully played chunk is acknowledged (chunkPlayed) before local playback is cleared. */
  fun stopPlayback(reason: String, turn: LiveOutputTurn?): Long {
    if(ackOnStop) listener.chunkPlayed(PlaybackChunkAck("run", "turn", "chunk"))
    outputs.clear(); return 0L
  }
  companion object { var captureUpload = false; var ackOnStop = false }
  fun enqueue(turn: LiveOutputTurn, data: ByteArray, ack: PlaybackChunkAck?) { turn.pendingBytes += data.size }
}
internal class LiveVideoIo(context: Context, private val listener: Listener) {
  interface Listener {
    fun started(source: String); fun frame(source: String, us: Long, key: Boolean, data: ByteArray)
    fun masked(source: String, value: Boolean, reason: String); fun stopped(source: String, reason: String)
  }
  fun start(source: String, codec: String) { listener.started(source) }
  fun requestKeyframe() {}; fun stop() {}; fun release() {}
  companion object { const val CAPTURE_VIDEO_OUTPUT = "android.permission.CAPTURE_VIDEO_OUTPUT"; var hash: Long? = 0L; fun screenHash(context: Context): Long? = hash }
}
internal object EngineConfig {
  /** A fixture key lets openConnection() run; no network is used (newWebSocket is a fake). */
  var credential: String? = null
  class Control(value: JSONObject): AutoCloseable {
    fun execute(): JSONObject = credential?.let { JSONObject().put("key", it) } ?: error("No credentials or network are used by this harness")
    override fun close() {}
  }
}
internal object ModelResources { var ready = true; fun kwsReady(root: String) = ready; fun vadReady(root: String) = ready; fun root(context: Context) = ""; fun vadModel(root: String) = "" }
internal class StandbyVadEngine(context: Context, model: String, onWake: (ByteArray) -> Unit, onPaused: (String?) -> Unit, keywords: List<String>? = null) {
  var taken=false; var expired=false; var blocked: String?=null
  fun yieldReason(): String? = blocked
  fun start() {}; fun stop() {}; fun takeWakeAudio(): ByteArray { check(!taken);taken=true;if(expired)throw AudioFailure("WAKE_CAPTURE_EXPIRED","expired");return byteArrayOf(1,2,3,4) }
}
/** The real hooks need the OkHttp jar; LiveConnectHttpTest exercises them. */
internal object LiveConnectHttp { fun sharedClient() = okhttp3.OkHttpClient.Builder().build() }
