// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio
import android.content.Context
import android.os.SystemClock
import okhttp3.WebSocket
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue

private fun MossLiveDriver.set(name: String, value: Any?) {
  javaClass.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
}
private fun MossLiveDriver.get(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
private fun MossLiveDriver.invoke(name: String, vararg args: Any?) = javaClass.declaredMethods.single { it.name == name }.apply { isAccessible = true }.invoke(this, *args)
private fun MossLiveDriver.drain() {
  @Suppress("UNCHECKED_CAST") val queue = get("work") as ArrayBlockingQueue<Any>
  while(true) invoke("handle", queue.poll() ?: break)
}
private fun MossLiveDriver.sent(): List<JSONObject> = (get("socket") as WebSocket).messages.map(::JSONObject)
/** Live events every test driver emitted, in order. */
private val liveEvents = mutableListOf<LiveAudioEvent>()
private fun readyDriver(video: String? = null, capture: StandbyVadEngine? = null): MossLiveDriver {
  val driver = MossLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "moss-live", video = video), capture)
  driver.set("sink", object : AudioDriver.Sink {
    override fun ready() {}; override fun text(text: String, final: Boolean) {}
    override fun completed() {}; override fun failed(code: String) { error(code) }; override fun released(restored: Boolean) {}
    override fun live(event: LiveAudioEvent) { liveEvents.add(event) }
  })
  driver.set("socket", WebSocket())
  driver.set("videoCodec", "h264")
  driver.invoke("ready")
  driver.drain()
  return driver
}
private fun MossLiveDriver.standbyCall(id: String, mode: String) {
  invoke("conversation", MossWireProtocol.Event.InputTranscript("input-$id", "Please enter standby", true))
  invoke("conversation", MossWireProtocol.Event.ToolCall(id, "taku_agent", """{"action":"standby","standbyMode":"$mode"}"""))
  live(LiveAudioCommand.SetStandby(mode, id)); drain()
}
private fun List<JSONObject>.outputsFor(call: String) = filter { it.optString("action") == "conversation.item.create" && it.toString().contains(call) }
private fun List<JSONObject>.responseCreates() = filter { it.optString("action") == "response.create" }

/**
 * Host regression for MossLiveDriver's control flow (CON-373 review R1): standby receipts, video
 * restored on replacement connections, ping/pong pairing and the empty-id audio path. Android media,
 * sockets and audio hardware are fakes under fakes/; this does not exercise real capture or playback.
 */
fun main() {
  val handoff=StandbyVadEngine(Context(),"",{}, {})
  val wake=readyDriver("none",handoff)
  check(handoff.taken && wake.get("standbyVad")==null)
  check((wake.get("socket") as WebSocket).binary.single().toList()==listOf<Byte>(0,1,2,3,4))
  check(wake.get("videoSending")==false)
  val expired=StandbyVadEngine(Context(),"",{}, {}).apply{this.expired=true}
  try { readyDriver("none",expired);error("expired wake buffer must not open audio") }
  catch(error: java.lang.reflect.InvocationTargetException){check((error.cause as? AudioFailure)?.code=="WAKE_CAPTURE_EXPIRED")}
  val resumed=readyDriver("none")
  resumed.invoke("enterHot","manual");resumed.invoke("enterCold","manual")
  val coldCapture=resumed.get("standbyVad") as StandbyVadEngine
  coldCapture.expired=true
  try { resumed.invoke("wake","speech_wake",byteArrayOf(1,2));error("fixture must not use real credentials") }
  catch(error: java.lang.reflect.InvocationTargetException) {
    check(error.cause?.message=="No credentials or network are used by this harness")
  }
  resumed.set("socket",WebSocket())
  resumed.invoke("ready")
  check(resumed.get("connected")==true && resumed.get("standbyState")=="active")
  check((resumed.get("socket") as WebSocket).binary.isEmpty())
  resumed.invoke("enterHot","manual");resumed.invoke("enterCold","manual")
  (resumed.get("standbyVad") as StandbyVadEngine).apply { this.expired=true;blocked="CALL" }
  try { resumed.invoke("wake","speech_wake",byteArrayOf(1,2));error("fixture must not use real credentials") }
  catch(error: java.lang.reflect.InvocationTargetException) {
    check(error.cause?.message=="No credentials or network are used by this harness")
  }
  resumed.set("socket",WebSocket())
  resumed.invoke("ready")
  check(resumed.get("connected")==false && resumed.get("standbyState")=="cold_standby")
  println("PASS cold standby: expired preroll does not end the existing conversation")
  println("PASS wake handoff: drains local buffer once, sends audio first, fails on interrupted/expired capture")

  // M1 hot: receipt first, exactly once, standby reached; confirmation and reply tails never wake it.
  val hot = readyDriver()
  check(hot.get("videoSending") == true)
  hot.standbyCall("hot-call", "hot")
  check(hot.get("standbyState") == "hot_standby") { "hot reached: ${hot.get("standbyState")}" }
  check(hot.get("videoSending") == false)
  check(hot.sent().outputsFor("hot-call").size == 1)
  val creates = hot.sent().responseCreates().size
  hot.invoke("conversation", MossWireProtocol.Event.ItemCreated("hot-call"))
  hot.invoke("conversation", MossWireProtocol.Event.ResponseEnded("run-x", "", "completed"))
  hot.invoke("conversation", MossWireProtocol.Event.AudioDone("run-x", ""))
  hot.drain()
  check(hot.get("standbyState") == "hot_standby" && hot.get("videoSending") == false) { "tails woke hot standby" }
  check(hot.sent().responseCreates().size == creates) { "control receipt asked for a spoken reply" }
  try { hot.live(LiveAudioCommand.ToolResult("hot-call", """{"state":"applied"}""")); error("second receipt accepted") }
  catch(e: AudioFailure) { check(e.code == "SESSION_CHANGED" || e.code == "REQUEST_CONFLICT") }
  // R2-M1: response.done repeats the standby call; a repeated call is not new activity.
  hot.invoke("conversation", MossWireProtocol.Event.ToolCalls(listOf(MossWireProtocol.Event.ToolCall("hot-call", "taku_agent",
    """{"action":"standby","standbyMode":"hot"}"""))))
  hot.drain()
  check(hot.get("standbyState") == "hot_standby" && hot.get("videoSending") == false) { "repeated response.done call woke hot standby" }
  hot.invoke("conversation", MossWireProtocol.Event.SpeechStarted(true))
  check(hot.get("standbyState") == "active") { "user speech wakes" }
  println("PASS M1 hot: receipt sent once before hot standby; item.created/reply tails keep it; user speech wakes it")

  // M1: a regular tool receipt while hot does not wake either.
  val receipt = readyDriver()
  receipt.invoke("conversation", MossWireProtocol.Event.InputTranscript("input-r", "status", true))
  receipt.invoke("conversation", MossWireProtocol.Event.ToolCall("status-call", "taku_agent", """{"action":"status"}"""))
  receipt.invoke("setStandby", "hot", null)
  receipt.live(LiveAudioCommand.ToolResult("status-call", """{"state":"status"}""")); receipt.drain()
  check(receipt.get("standbyState") == "hot_standby") { "tool receipt woke hot standby" }
  println("PASS M1: GUI hot standby followed by an ordinary tool receipt stays in hot standby")

  // M1 cold: receipt sent, hot at once, cold only after the provider confirms the receipt.
  val cold = readyDriver()
  cold.standbyCall("cold-call", "cold")
  check(cold.get("standbyState") == "hot_standby" && cold.get("pendingColdCall") == "cold-call")
  check(cold.sent().outputsFor("cold-call").size == 1)
  val coldSocket = cold.get("socket") as WebSocket
  cold.invoke("conversation", MossWireProtocol.Event.ItemCreated("cold-call"))
  check(cold.get("standbyState") == "cold_standby") { "cold after confirmation: ${cold.get("standbyState")}" }
  check(coldSocket.messages.map(::JSONObject).responseCreates().isEmpty())
  println("PASS M1 cold: receipt confirmed before the connection closed; no spoken reply requested")

  // R2-M1: a repeated call in response.done does not cancel a pending cold standby; a genuinely new call does wake.
  val repeat = readyDriver()
  repeat.standbyCall("repeat-call", "cold")
  repeat.invoke("conversation", MossWireProtocol.Event.ToolCalls(listOf(MossWireProtocol.Event.ToolCall("repeat-call", "taku_agent",
    """{"action":"standby","standbyMode":"cold"}"""))))
  check(repeat.get("standbyState") == "hot_standby" && repeat.get("pendingColdCall") == "repeat-call") { "repeat cancelled pending cold" }
  repeat.invoke("conversation", MossWireProtocol.Event.ItemCreated("repeat-call"))
  check(repeat.get("standbyState") == "cold_standby")
  val fresh = readyDriver()
  fresh.invoke("setStandby", "hot", null)
  fresh.invoke("conversation", MossWireProtocol.Event.InputTranscript("input-f", "what time is it", true))
  check(fresh.get("standbyState") == "active")
  fresh.invoke("setStandby", "hot", null)
  fresh.invoke("conversation", MossWireProtocol.Event.ToolCalls(listOf(MossWireProtocol.Event.ToolCall("new-call", "taku_agent", """{"action":"status"}"""))))
  check(fresh.get("standbyState") == "active") { "a new tool call should wake" }
  println("PASS R2-M1: repeated response.done calls keep hot/pending cold; a new call still wakes")

  // R2-m1: a newer hot request withdraws a cold standby still waiting for its receipt confirmation.
  for(viaTool in listOf(false, true)) {
    val withdraw = readyDriver()
    withdraw.standbyCall("old-cold", "cold")
    if(viaTool) withdraw.standbyCall("new-hot", "hot") else withdraw.invoke("setStandby", "hot", null)
    check(withdraw.get("pendingColdCall") == null) { "hot did not withdraw pending cold" }
    if(viaTool) check(withdraw.sent().outputsFor("new-hot").single().toString().contains("applied"))
    withdraw.invoke("conversation", MossWireProtocol.Event.ItemCreated("old-cold"))
    withdraw.invoke("applyPendingCold")
    check(withdraw.get("standbyState") == "hot_standby") { "old cold receipt overrode newer hot: ${withdraw.get("standbyState")}" }
  }
  println("PASS R2-m1: a newer hot request (GUI or model) withdraws the pending cold; late ACK/deadline stay hot")

  // M1 cold without confirmation: the deadline still completes it; user speech meanwhile cancels it.
  val late = readyDriver()
  late.standbyCall("late-call", "cold")
  late.invoke("conversation", MossWireProtocol.Event.SpeechStarted(true))
  check(late.get("standbyState") == "active" && late.get("pendingColdCall") == null) { "speech cancels pending cold" }
  late.invoke("conversation", MossWireProtocol.Event.SpeechStarted(false))
  val timed = readyDriver()
  timed.standbyCall("timed-call", "cold")
  timed.invoke("applyPendingCold")
  check(timed.get("standbyState") == "cold_standby")
  println("PASS M1 cold: user speech cancels a pending cold standby; the receipt deadline completes it otherwise")

  // M1 cold unavailable: actual result reported, stays active.
  ModelResources.ready = false
  val novad = readyDriver()
  novad.standbyCall("novad-call", "cold")
  val out = novad.sent().outputsFor("novad-call").single()
  check(novad.get("standbyState") == "active" && out.toString().contains("COLD_UNAVAILABLE")) { out.toString() }
  ModelResources.ready = true
  println("PASS M1: no VAD model => receipt failed/COLD_UNAVAILABLE, session stays active")

  // M3: the replacement connection restores the conversation's video choice.
  check(readyDriver().get("videoWanted") == "screen")
  val none = readyDriver("none")
  check(none.get("videoWanted") == "none" && none.get("videoSending") == false)
  val camera = readyDriver("camera")
  check(camera.get("videoWanted") == "camera" && camera.get("videoSending") == true)
  check(readyDriver("screen").get("videoWanted") == "screen")
  println("PASS M3: replacement driver keeps none/camera/screen; only a new conversation defaults to screen")

  // Real payload regression kept from the review: empty turn_id/chunk_id plays without sending invalid empty-id acks.
  val driver = readyDriver()
  driver.invoke("conversation", MossWireProtocol.Event.AudioStarted("actual-run", ""))
  driver.invoke("conversation", MossWireProtocol.Event.AudioContext("actual-run", "", ""))
  driver.invoke("handleAudio", ByteArray(960))
  val activeTurn = driver.get("output") as LiveOutputTurn
  check(activeTurn.pendingBytes == 960)
  val audioListener = driver.get("listener") as LiveAudioIo.Listener
  audioListener.chunkPlayed(PlaybackChunkAck("actual-run", "", ""))
  audioListener.turnPlayed(activeTurn)
  check(driver.sent().none { it.optString("action") == "playback.chunk.completed" || it.optString("action") == "playback.completed" }) {
    "empty turn_id/chunk_id must not emit invalid_public_request playback acks"
  }
  println("PASS real-payload path: empty turn_id/chunk_id followed by PCM reaches enqueue (960 bytes) and skips empty-id acks")

  // m2: the documented pong is measured against the ping it echoes.
  val pings = driver.get("pings") as MossPingClock
  pings.sent(94_900L); pings.sent(99_950L)
  SystemClock.now = 100_000L
  driver.invoke("handleEvent", MossWireProtocol.parse("""{"action":"pong","data":{"client_timestamp":94900,"server_recv_timestamp":123456789}}"""))
  check(driver.get("lastRttMs") == 5_100) { "rtt ${driver.get("lastRttMs")}" }
  driver.set("lastRttMs", null)
  driver.invoke("handleEvent", MossWireProtocol.parse("""{"action":"pong","data":{"server_recv_timestamp":123456789}}"""))
  check(driver.get("lastRttMs") == null)
  println("PASS m2: delayed pong measured as 5100 ms; a pong without client_timestamp is not a measurement")

  // Task completion commentary wakes hot_standby and instructs spoken delivery without dropping payload.
  val announcer = readyDriver()
  announcer.invoke("setStandby", "hot", null)
  check(announcer.get("standbyState") == "hot_standby")
  announcer.live(LiveAudioCommand.Result("offer-1", "in-1", "Xiaohongshu is now open."))
  announcer.drain()
  check(announcer.get("standbyState") == "active") { "task result did not wake hot standby" }
  val thinking = announcer.sent().lastOrNull { it.optString("action") == "session.thinking.append" }
  check(thinking != null && thinking.getString("content").contains("Xiaohongshu is now open.")) { "thinking=$thinking" }
  val commentary = announcer.sent().lastOrNull { it.optString("action") == "session.commentary.append" }
  check(commentary != null && commentary.getString("content").contains("4 to 8 words") &&
    commentary.getString("content").contains("Xiaohongshu is now open.")) { "commentary=$commentary" }
  println("PASS taskResult: completion persists full result to thinking, wakes hot_standby, and prompts concise spoken outcome")

  // R9-M2/M3: a task result goes out as complete silent context plus a neutral short cue.
  for(body in listOf("Found three quiet cafes. None has failed its safety inspection.",
      "Verified research detail. ".repeat(80) + " FINAL_CONCLUSION_42")) {
    val resultDriver = readyDriver()
    resultDriver.live(LiveAudioCommand.Result("result-${body.length}", "a", body)); resultDriver.drain()
    val thinking = resultDriver.sent().filter { it.optString("action") == "session.thinking.append" }.map { it.getString("content") }
    val cue = resultDriver.sent().last { it.optString("action") == "session.commentary.append" }.getString("content")
    check(thinking.all { it.length <= MossWireProtocol.APPEND_CHARS })
    check(thinking.joinToString("").contains(body.takeLast(40))) { "thinking lost the end of a ${body.length}-char result" }
    check(!cue.contains("did not finish") && !cue.contains(body)) { "cue guessed failure or carried the long body: $cue" }
  }
  println("PASS R9-M2/M3: task results keep their full text in context and get a neutral cue, regardless of wording")
  // R10-M1: only the provider's conversation.item.created confirms a tool output (ToolDelivered); a reply
  // queued and then dropped by a mute before it was sent is never confirmed.
  liveEvents.clear()
  val delivered = readyDriver()
  delivered.invoke("conversation", MossWireProtocol.Event.InputTranscript("s1", "How is it going?", true))
  delivered.invoke("conversation", MossWireProtocol.Event.ToolCall("status-ok", "taku_agent", """{"action":"status"}"""))
  delivered.live(LiveAudioCommand.ToolResult("status-ok", """{"state":"status"}""")); delivered.drain()
  check(liveEvents.none { it is LiveAudioEvent.ToolDelivered }) { "delivery confirmed before the provider acknowledged it" }
  delivered.invoke("conversation", MossWireProtocol.Event.ItemCreated("status-ok")); delivered.drain()
  check(liveEvents.filterIsInstance<LiveAudioEvent.ToolDelivered>().map { it.callId } == listOf("status-ok"))
  liveEvents.clear()
  val dropped = readyDriver()
  dropped.invoke("conversation", MossWireProtocol.Event.InputTranscript("s2", "How is it going?", true))
  dropped.invoke("conversation", MossWireProtocol.Event.ToolCall("status-dropped", "taku_agent", """{"action":"status"}"""))
  val droppedSocket = dropped.get("socket") as WebSocket
  dropped.live(LiveAudioCommand.ToolResult("status-dropped", """{"state":"status"}"""))
  dropped.live(LiveAudioCommand.Mute(true)); dropped.drain()
  check(droppedSocket.messages.map(::JSONObject).none { it.toString().contains("status-dropped") && it.optString("action") == "conversation.item.create" })
  dropped.invoke("conversation", MossWireProtocol.Event.ItemCreated("status-dropped")); dropped.drain()
  check(liveEvents.none { it is LiveAudioEvent.ToolDelivered }) { "a dropped reply was confirmed" }
  println("PASS R10-M1: ToolDelivered only after the provider confirms a sent tool output; never for one dropped by a mute")
  println("PASS MossLiveDriverTest: standby receipts, video restore on reconnect, pong pairing, empty-id audio, task completion commentary")
}
