// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio
import android.content.Context
import android.os.SystemClock
import okhttp3.OkHttpClient
import okhttp3.WebSocket
import org.json.JSONObject
import java.lang.reflect.InvocationTargetException

private fun MossLiveDriver.field(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
private fun MossLiveDriver.call(name: String, vararg args: Any?): Any? = try {
  javaClass.declaredMethods.single { it.name == name }.apply { isAccessible = true }.invoke(this, *args)
} catch(error: InvocationTargetException) { throw error.cause!! }

private class Sink : AudioDriver.Sink {
  val events = mutableListOf<LiveAudioEvent>(); val failures = mutableListOf<String>()
  override fun ready() {}; override fun text(text: String, final: Boolean) {}
  override fun completed() {}; override fun failed(code: String) { failures.add(code) }; override fun released(restored: Boolean) {}
  override fun live(event: LiveAudioEvent) { events.add(event) }
  fun phases() = events.filterIsInstance<LiveAudioEvent.Connection>().map { it.phase }
}

private fun tick(ms: Long) { SystemClock.now += ms }
private fun MossLiveDriver.connect() {
  val open = javaClass.declaredClasses.first { it.simpleName == "Work" }.declaredClasses.first { it.simpleName == "Open" }
  call("handle", open.declaredConstructors.single().newInstance(field("connectionGeneration"), field("socket")))
  call("handleEvent", MossWireProtocol.Event.SessionAttached("provider-1"))
  call("handleEvent", MossWireProtocol.Event.MediaConfigured(48000, null, null))
  call("handleEvent", MossWireProtocol.Event.SessionUpdated(null))
}
/** What the OkHttp thread does when the socket of the current connection fails. */
private fun MossLiveDriver.drop(code: String = "NETWORK_FAILED") = call("socketEnded", field("connectionGeneration"), code)
private fun MossLiveDriver.attachSent() = (field("socket") as WebSocket).messages.map(::JSONObject).first { it.optString("action") == "attach_session" }

/**
 * MossLiveDriver keeps the session through drops and provider rotations (CON-477): retries inside
 * the driver with the audio route held, then cold standby or an end; hot standby that cannot go cold
 * is capped. Android, sockets and audio are fakes; the real network is never used.
 */
fun main() {
  EngineConfig.credential = "fixture-key"
  val http: OkHttpClient = LiveConnectHttp.sharedClient()
  fun driver(): Pair<MossLiveDriver, Sink> {
    val sink = Sink()
    val d = MossLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "moss-live", video = "none"), null, http)
    d.javaClass.getDeclaredField("sink").apply { isAccessible = true }.set(d, sink)
    d.call("openConnection", false); d.connect()
    check(d.field("connected") == true && d.field("link") == LiveLink.State.Connected())
    return d to sink
  }

  // A drop is retried in the driver: the audio route stays, Live Talk sees `reconnecting`, the session resumes.
  val (live, sink) = driver()
  val io = live.field("io") as LiveAudioIo
  val requests = http.requests.size
  live.drop()
  live.call("iterate")
  check(live.field("connected") == false && live.field("link") is LiveLink.State.Retrying) { "${live.field("link")}" }
  check(sink.phases().last() == "reconnecting" && sink.failures.isEmpty())
  check(io.released == 0 && live.field("io") === io) { "audio route kept during the outage" }
  live.call("iterate")
  check(http.requests.size == requests) { "no reconnect before the backoff" }
  tick(1_000); live.call("iterate")
  check(http.requests.size == requests + 1 && live.field("link") == LiveLink.State.Reconnecting(1, SystemClock.now - 1_000 + LiveLink.RETRY_BUDGET_MS))
  check(sink.phases().takeLast(2) == listOf("reconnecting", "reconnecting"))
  live.connect()
  check(live.attachSent().optString("session_id") == "provider-1") { "the replacement reattaches the provider session" }
  check(live.field("connected") == true && live.field("link") == LiveLink.State.Connected())
  check(live.field("io") === io && io.prepares == 1 && io.released == 0 && sink.phases().last() == "connected")
  println("PASS drop: retried in the driver with the audio route held, provider session reattached, Live Talk saw reconnecting")

  // A stale failure from the retired socket never counts against the new connection.
  val staleOwner = (live.field("connectionGeneration") as Long) - 1
  live.call("socketEnded", staleOwner, "NETWORK_FAILED"); live.call("iterate")
  check(live.field("link") == LiveLink.State.Connected())
  println("PASS stale socket reports are ignored")

  // R1-M1: the socket dies while a played chunk still awaits its ACK. Cleanup acknowledges it like the
  // real stopPlayback; that ACK must not throw a second NETWORK_FAILED out of the retry.
  LiveAudioIo.ackOnStop = true
  for(entry in listOf("capture", "onFailure")) {
    val dead = live.field("socket") as WebSocket
    dead.acceptSends = false
    if(entry == "capture") LiveAudioIo.captureUpload = true else live.drop()
    live.call("iterate") // capture: upload -> sendBinary=false -> NETWORK_FAILED; onFailure: the queued loss
    LiveAudioIo.captureUpload = false
    check(live.field("link") is LiveLink.State.Retrying && live.field("connected") == false) { "$entry: ${live.field("link")}" }
    check(live.field("socket") == null && io.outputs.isEmpty() && io.released == 0 && live.field("io") === io && sink.failures.isEmpty()) { entry }
    check(dead.messages.none { org.json.JSONObject(it).optString("action").startsWith("playback") }) { "$entry: nothing is sent to the retired socket" }
    tick(1_000); live.call("iterate"); live.connect()
    check(live.field("link") == LiveLink.State.Connected() && live.attachSent().optString("session_id") == "provider-1") { entry }
    println("PASS R1-M1 ($entry): pending playback ACK during cleanup is dropped, retry continues and reattaches")
  }
  LiveAudioIo.ackOnStop = false

  // session.closing{reconnect=true}: waits for a quiet moment, then switches without an outage.
  val before = http.requests.size
  live.call("handleEvent", MossWireProtocol.Event.Closing("session_rotation", true))
  check(live.field("link") is LiveLink.State.Rotating)
  live.call("conversation", MossWireProtocol.Event.SpeechStarted(true))
  live.call("iterate")
  check(http.requests.size == before) { "no switch while the user is speaking" }
  live.call("conversation", MossWireProtocol.Event.SpeechStarted(false))
  live.call("conversation", MossWireProtocol.Event.InputTranscript("i", "hello", true))
  live.call("iterate")
  check(http.requests.size == before + 1 && live.field("link") == LiveLink.State.Reconnecting(0, SystemClock.now + LiveLink.RETRY_BUDGET_MS))
  live.connect()
  check(live.field("link") == LiveLink.State.Connected() && io.released == 0 && sink.failures.isEmpty())
  // Past the grace period it switches even mid-speech.
  live.call("handleEvent", MossWireProtocol.Event.Closing("session_rotation", true))
  live.call("conversation", MossWireProtocol.Event.SpeechStarted(true))
  tick(LiveLink.ROTATE_GRACE_MS); live.call("iterate")
  check(live.field("link") is LiveLink.State.Reconnecting)
  live.connect()
  println("PASS rotation: session.closing switches at a quiet moment (or the deadline) and keeps audio and the session")

  // A connect that times out while reconnecting is another attempt, not the end.
  live.drop(); live.call("iterate"); tick(1_000); live.call("iterate")
  tick(20_001); live.call("iterate")
  check(live.field("link") is LiveLink.State.Retrying && (live.field("link") as LiveLink.State.Retrying).attempt == 2 && sink.failures.isEmpty())
  println("PASS CONNECT_TIMEOUT while reconnecting counts as one attempt")

  // Out of budget with cold standby available: cold standby, no failure, audio route released.
  while(live.field("link") is LiveLink.State.Retrying) {
    tick((live.field("link") as LiveLink.State.Retrying).retryAt - SystemClock.now); live.call("iterate")
    live.drop(); live.call("iterate")
  }
  check(live.field("link") == LiveLink.State.Cold && live.field("standbyState") == LiveStandbyPolicy.COLD) { "${live.field("link")}" }
  check(sink.failures.isEmpty() && io.released == 1 && live.field("standbyVad") != null)
  check(sink.events.filterIsInstance<LiveAudioEvent.Standby>().last() == LiveAudioEvent.Standby(LiveStandbyPolicy.COLD, LiveLink.NETWORK_LOST))
  println("PASS outage past 60 s goes to cold standby (network_lost) and releases the audio route")

  // Waking from that cold standby with the network still down retries again.
  live.call("wake", "task_event", null)
  check(live.field("link") == LiveLink.State.Connecting(true))
  live.drop(); live.call("iterate")
  check(live.field("link") is LiveLink.State.Retrying && sink.failures.isEmpty())
  println("PASS a wake while still offline retries instead of ending")

  // Without cold standby the outage ends the session with the network error.
  ModelResources.ready = false
  val (noCold, _) = driver()
  noCold.drop(); noCold.call("iterate")
  var ended: AudioFailure? = null
  while(ended == null) {
    tick((noCold.field("link") as LiveLink.State.Retrying).retryAt - SystemClock.now); noCold.call("iterate")
    noCold.drop()
    try { noCold.call("iterate") } catch(error: AudioFailure) { ended = error }
  }
  check(ended!!.code == "NETWORK_FAILED" && noCold.field("link") == LiveLink.State.Ended("NETWORK_FAILED"))
  println("PASS outage past 60 s without cold standby ends with NETWORK_FAILED")

  // Non-retryable socket errors end at once.
  val (rejected, _) = driver()
  rejected.drop("PROVIDER_REJECTED")
  check((rejected.field("failure") as java.util.concurrent.atomic.AtomicReference<*>).get() == "PROVIDER_REJECTED")
  println("PASS rejection (1008) is never retried")

  // R1-M2: hot standby keeps its limit across a drop and across a provider rotation.
  ModelResources.ready = false
  for(path in listOf("drop", "rotation")) {
    val (hr, hrSink) = driver()
    hr.call("enterHot", "quiet")
    val since = SystemClock.now
    tick(10_000)
    if(path == "drop") { hr.drop(); hr.call("iterate"); tick(1_000); hr.call("iterate") }
    else { hr.call("handleEvent", MossWireProtocol.Event.Closing("session_rotation", true)); hr.call("iterate") }
    hr.connect()
    check(hr.field("link") == LiveLink.State.Connected(since) && hr.field("standbyState") == LiveStandbyPolicy.HOT) { "$path: ${hr.field("link")}" }
    check(hrSink.events.filterIsInstance<LiveAudioEvent.Standby>().last() == LiveAudioEvent.Standby(LiveStandbyPolicy.HOT, "reconnected")) { "$path: Live Talk told it is still hot" }
    tick(since + LiveStandbyPolicy.current.coldTimeoutSec * 1000L - 1 - SystemClock.now); hr.call("checkStandby", SystemClock.now)
    try { tick(1); hr.call("checkStandby", SystemClock.now); error("$path: hot standby must stay capped") }
    catch(error: AudioFailure) { check(error.code == LiveLink.STANDBY_LIMIT) }
    println("PASS R1-M2 ($path): hot standby limit counts from its start across the reconnect; Live Talk is told it is still hot")
  }

  // Hot standby that can never turn cold ends after the cold timeout instead of uploading forever.
  val (hot, _) = driver()
  hot.call("enterHot", "quiet")
  check((hot.field("link") as LiveLink.State.Connected).hotSince == SystemClock.now)
  tick(LiveStandbyPolicy.current.coldTimeoutSec * 1000L - 1); hot.call("checkStandby", SystemClock.now)
  try { tick(1); hot.call("checkStandby", SystemClock.now); error("hot standby must be capped") }
  catch(error: AudioFailure) { check(error.code == LiveLink.STANDBY_LIMIT) }
  ModelResources.ready = true
  val (coldOk, _) = driver()
  coldOk.call("enterHot", "quiet")
  tick(LiveStandbyPolicy.current.coldTimeoutSec * 1000L + LiveStandbyPolicy.current.hotTimeoutSec * 1000L)
  coldOk.call("checkStandby", SystemClock.now)
  check(coldOk.field("standbyState") == LiveStandbyPolicy.COLD) { "cold-capable hot standby goes cold, not ended" }
  println("PASS hot standby cap: STANDBY_LIMIT only when cold standby is impossible")

  EngineConfig.credential = null
  println("PASS MossLiveReconnectTest: retries, rotation, budget, cold fallback, hot cap")
}
