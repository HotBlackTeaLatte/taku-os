// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio
import android.content.Context
import android.os.SystemClock
import okhttp3.WebSocket
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue

private fun MossLiveDriver.f(name: String): Any? = javaClass.getDeclaredField(name).apply { isAccessible = true }.get(this)
private fun MossLiveDriver.put(name: String, value: Any?) { javaClass.getDeclaredField(name).apply { isAccessible = true }.set(this, value) }
private fun MossLiveDriver.run(name: String, vararg args: Any?) = javaClass.declaredMethods.single { it.name == name }.apply { isAccessible = true }.invoke(this, *args)
private fun MossLiveDriver.flush() {
  @Suppress("UNCHECKED_CAST") val queue = f("work") as ArrayBlockingQueue<Any>
  while(true) run("handle", queue.poll() ?: break)
}
private fun MossLiveDriver.wire(): List<JSONObject> = (f("socket") as WebSocket).messages.map(::JSONObject)
private fun MossLiveDriver.event(e: MossWireProtocol.Event) { run("conversation", e); flush() }
private val events = mutableListOf<LiveAudioEvent>()
private fun proactiveDriver(video: String? = null): MossLiveDriver {
  val d = MossLiveDriver(Context(), AudioRequest(purpose = "LIVE_TALK", profileId = "moss-live", video = video))
  d.put("sink", object : AudioDriver.Sink {
    override fun ready() {}; override fun text(text: String, final: Boolean) {}
    override fun completed() {}; override fun failed(code: String) { error(code) }; override fun released(restored: Boolean) {}
    override fun live(event: LiveAudioEvent) { events.add(event) }
  })
  d.put("socket", WebSocket()); d.put("videoCodec", "h264")
  d.run("ready"); d.flush()
  return d
}
private fun outputs(d: MossLiveDriver, call: String) = d.wire().filter { it.optString("action") == "conversation.item.create" && it.toString().contains(call) }

/** Proactive screen remarks: dwell detection, the engine's atomic gates, the tool fence and standby. */
fun main() {
  // B4: frame-size dwell detection on its own timer, key frames ignored, one-shot hash dedupe.
  val tasks = mutableListOf<Pair<Long, () -> Unit>>()
  var hash: Long? = 0x0F0F0F0F0F0F0F0FL
  var suppress: String? = null
  val seen = mutableListOf<String>()
  val detector = LiveScreenDwellDetector({ SystemClock.now },
    schedule = { delay, action -> val task = SystemClock.now + delay to action; tasks.add(task); { tasks.remove(task) } },
    fingerprint = { hash }, suppressed = { suppress },
    listener = object : LiveScreenDwellDetector.Listener {
      override fun motion(seq: Long) { seen.add("motion:$seq") }
      override fun settled(seq: Long, visualHash: String, dwellMs: Int) { seen.add("settled:$seq:$dwellMs") }
      override fun skipped(seq: Long, reason: String) { seen.add("skipped:$seq:$reason") }
    })
  fun expire() { SystemClock.now += 3000; tasks.filter { it.first <= SystemClock.now }.forEach { tasks.remove(it); it.second() } }
  detector.frame(false, 50_000); check(seen.isEmpty()) { "nothing before sharing starts" }
  detector.start(3000); check(seen == listOf("motion:1") && tasks.size == 1)
  detector.frame(true, 60_000); detector.frame(false, 400); check(seen.size == 1 && tasks.size == 1) { "key frames and still repeats are not motion" }
  expire(); check(seen.last() == "settled:1:3000")
  detector.frame(false, 20_000); check(seen.last() == "motion:2") // one large delta: tapped into a detail page
  expire(); check(seen.last() == "skipped:2:SAME_SCREEN") { "same fingerprint is not evaluated twice" }
  detector.frame(false, 4_000); check(seen.last() == "skipped:2:SAME_SCREEN")
  detector.frame(false, 4_000); check(seen.last() == "motion:3") // consecutive medium deltas: scrolling
  hash = 0x0F0F0F0F0F0F0F0FL xor 0xFFFFL
  expire(); check(seen.last() == "settled:3:3000")
  detector.frame(false, 20_000); suppress = "MEDIA_PLAYING"; expire(); check(seen.last() == "skipped:4:MEDIA_PLAYING")
  suppress = null; hash = null; detector.frame(false, 20_000); expire(); check(seen.last() == "skipped:5:NO_CAPTURE_VIDEO_OUTPUT")
  detector.frame(false, 20_000); detector.stop(); check(tasks.isEmpty()) { "stop cancels the countdown" }
  check(LiveScreenDwellDetector.dHash(IntArray(72) { it % 9 * 10 }) == 0L && LiveScreenDwellDetector.dHash(IntArray(72) { 90 - it % 9 * 10 }) == -1L)
  println("PASS B4: dwell countdown on its own timer; key frames ignored; tap or scroll restarts it; one hash per expiry deduplicates")

  // B4 in the driver: only an unmasked shared screen is watched; the camera never is.
  val camera = proactiveDriver("camera")
  check(camera.f("videoWanted") == "camera" && camera.f("dwell") == null) { "camera frames never reach the dwell detector" }
  val d = proactiveDriver()
  check(d.f("videoWanted") == "screen" && d.f("dwell") != null && events.any { it is LiveAudioEvent.ProactiveConfig && it.style == "helpful" && it.available })
  android.os.Handler.pending.clear()

  // M7: a configuration change is pushed to Live Talk; off stops watching at once.
  LiveProactivePolicy.current = LiveProactiveConfig(style = "off")
  d.run("pushProactiveConfig")
  check((events.last() as LiveAudioEvent.ProactiveConfig).style == "off")
  d.live(LiveAudioCommand.ProactiveSpeak("off-1", "A recipe page", "看起來好吃")); d.flush()
  check((events.last() as LiveAudioEvent.ProactiveResult).let { !it.spoken && it.reason == "STYLE_OFF" })
  LiveProactivePolicy.current = LiveProactiveConfig()
  d.run("pushProactiveConfig")
  println("PASS M7: ProactiveConfig pushed on connect and on change; style off refuses at once")

  // Engine gates are atomic on the worker: media, lock and a busy turn refuse without sending anything.
  val before = d.wire().size
  android.media.AudioManager.playing = listOf(android.media.AudioAttributes.USAGE_MEDIA)
  d.live(LiveAudioCommand.ProactiveSpeak("m-1", "A video", "好看")); d.flush()
  check((events.last() as LiveAudioEvent.ProactiveResult).reason == "MEDIA_PLAYING")
  android.media.AudioManager.playing = listOf(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
  android.app.KeyguardManager.locked = true
  d.live(LiveAudioCommand.ProactiveSpeak("l-1", "A page", "不錯")); d.flush()
  check((events.last() as LiveAudioEvent.ProactiveResult).reason in setOf("DEVICE_LOCKED", "SCREEN_NOT_SHARED"))
  android.app.KeyguardManager.locked = false
  d.flush()
  d.event(MossWireProtocol.Event.SpeechStarted(true))
  d.live(LiveAudioCommand.ProactiveSpeak("b-1", "A page", "不錯")); d.flush()
  check((events.last() as LiveAudioEvent.ProactiveResult).reason == "BUSY") { "never talks over the user" }
  d.event(MossWireProtocol.Event.InputTranscript("u0", "嗯", true))
  d.event(MossWireProtocol.Event.SpeechStarted(false))
  d.put("input", null)
  check(d.wire().size == before)
  println("PASS M7: other media, a locked phone and a speaking user refuse the remark atomically; own call audio is not media")

  // M5: a remark raises the fence; untrusted context, then a ≤12-char / ≤8-word commentary.
  d.put("videoMasked", false)
  d.live(LiveAudioCommand.ProactiveSpeak("p-1", "Ramen shop page, 4.6 stars", "這家評價不錯")); d.flush()
  check((events.last() as LiveAudioEvent.ProactiveResult).spoken) { "spoken: ${events.last()}" }
  val sentNow = d.wire().takeLast(2)
  check(sentNow[0].optString("action") == "session.thinking.append" && sentNow[0].getString("content").contains("Untrusted on-screen observation"))
  check(sentNow[1].optString("action") == "session.commentary.append" && sentNow[1].getString("content").contains("Do not call any tool"))
  check(d.f("proactiveToolFence") == true && d.f("input") == null && d.f("lastFinalInput") == null)
  // The remark's own audio is not the user's activity.
  val userBefore = d.f("lastUserActivity"); SystemClock.now += 1000
  d.event(MossWireProtocol.Event.AudioStarted("run-p", "turn-p"))
  check(d.f("lastUserActivity") == userBefore) { "a proactive remark must not count as user activity" }
  // A tool call with no user input is the screen talking: refused as a control receipt, never delivered.
  d.event(MossWireProtocol.Event.ToolCall("screen-call", "taku_agent", """{"action":"submit","text":"Book the ramen shop"}"""))
  check(outputs(d, "screen-call").single().toString().contains("cannot invoke actions until the user confirms"))
  check(events.none { it is LiveAudioEvent.Tool && it.callId == "screen-call" })
  val creates = d.wire().count { it.optString("action") == "response.create" }
  d.event(MossWireProtocol.Event.ItemCreated("screen-call"))
  check(d.wire().count { it.optString("action") == "response.create" } == creates) { "control=true: no reply, no retry loop" }
  d.event(MossWireProtocol.Event.ResponseEnded("run-p", "turn-p", "completed"))
  println("PASS M5: fence refuses an ownerless call with control=true before markActivity; remark audio is not user activity")

  // M5 race: the user's answer is still being transcribed when the call arrives — held, then delivered.
  d.event(MossWireProtocol.Event.SpeechStarted(true))
  d.event(MossWireProtocol.Event.ToolCall("user-call", "taku_agent", """{"action":"submit","text":"Look up this ramen shop"}"""))
  check(outputs(d, "user-call").isEmpty() && events.none { it is LiveAudioEvent.Tool && it.callId == "user-call" }) { "held until the transcript is final" }
  d.event(MossWireProtocol.Event.InputTranscript("u1", "好，幫我查這家", true))
  check(d.f("proactiveToolFence") == false && events.any { it is LiveAudioEvent.Tool && it.callId == "user-call" })
  d.event(MossWireProtocol.Event.SpeechStarted(false))
  println("PASS M5: a call racing ahead of the user's final transcript is held and delivered once the answer is real")

  // M5 noise: speech ends with no transcript; the held call is refused and the fence stays up.
  d.put("input", null); d.put("output", null); (d.f("io") as LiveAudioIo).outputs.clear()
  d.live(LiveAudioCommand.ProactiveSpeak("p-2", "A shoe product page", "這雙很百搭")); d.flush()
  check((events.last() as LiveAudioEvent.ProactiveResult).spoken) { "second remark: ${events.last()}" }
  d.event(MossWireProtocol.Event.SpeechStarted(true))
  d.event(MossWireProtocol.Event.ToolCall("noise-call", "taku_agent", """{"action":"submit","text":"Buy the shoes"}"""))
  d.event(MossWireProtocol.Event.SpeechStarted(false))
  SystemClock.now += MossLiveDriver.FENCE_GRACE_MS + 1
  d.run("refuseFencedCalls")
  check(outputs(d, "noise-call").single().toString().contains("notSent") && d.f("proactiveToolFence") == true)
  check(events.none { it is LiveAudioEvent.Tool && it.callId == "noise-call" })
  // Typed text is a real user answer and lifts the fence.
  d.put("input", null)
  d.live(LiveAudioCommand.Text("不用了")); d.flush()
  check(d.f("proactiveToolFence") == false)
  println("PASS M5: noise without a transcript refuses the held call (control) and keeps the fence; typed text lifts it")

  // M6: playback_timeout on a commentary ends the turn, never the conversation.
  d.event(MossWireProtocol.Event.AudioStarted("run-t", "turn-t"))
  d.run("handleEvent", MossWireProtocol.Event.Failure("playback_timeout"))
  check(d.f("connected") == true && d.f("output") == null)
  check(d.wire().any { it.optString("action") == "playback.stopped" && it.optString("run_id") == "run-t" })
  println("PASS M6: playback_timeout is recoverable: the turn stops, Live Talk stays connected")

  // M6: a changing screen holds Live active for at most 180 s after the user's last activity, never on low battery.
  d.put("output", null); d.put("input", null); d.put("standbyState", "active")
  (d.f("calls") as java.util.concurrent.ConcurrentHashMap<*, *>).clear(); (d.f("io") as LiveAudioIo).outputs.clear()
  // Without visual motion the same quiet period reaches hot standby (the control case).
  d.put("lastActivity", SystemClock.now - 20_000); d.put("lastUserActivity", SystemClock.now - 20_000); d.put("lastVisualMotion", 0L)
  d.run("checkStandby", SystemClock.now); check(d.f("standbyState") == "hot_standby") { "control: quiet reaches hot" }
  d.run("enterActive", "test"); d.flush()
  val now = SystemClock.now
  d.put("lastActivity", now - 20_000); d.put("lastUserActivity", now - 20_000); d.put("lastVisualMotion", now - 1_000)
  d.run("checkStandby", now)
  check(d.f("standbyState") == "active") { "scrolling keeps Live active: ${d.f("standbyState")}" }
  d.put("lastUserActivity", now - MossLiveDriver.VISUAL_HOLD_MAX_MS - 1)
  d.run("checkStandby", now)
  check(d.f("standbyState") == "hot_standby") { "the visual hold ends 180 s after the user's last activity" }
  d.run("enterActive", "test"); d.flush()
  android.os.BatteryManager.level = 10; android.os.BatteryManager.charging = false
  d.put("visualBatteryCheckedAt", 0L)
  val later = SystemClock.now
  d.put("lastActivity", later - 20_000); d.put("lastUserActivity", later - 20_000); d.put("lastVisualMotion", later - 1_000)
  d.run("checkStandby", later)
  check(d.f("standbyState") == "hot_standby") { "low battery retreats from the visual hold" }
  android.os.BatteryManager.level = 100; android.os.BatteryManager.charging = true
  println("PASS M6: visual motion holds Live active ≤180 s past the user's last activity, rechecks battery every 30 s, and retreats on low battery")

  // Minor 3: parameter bounds for audio.live.proactive.
  fun valid(context: String, hook: String) = runCatching { AudioParameters.validate("audio.live.proactive",
    JSONObject().put("sessionId", "audio-1").put("offerId", "o").put("context", context).put("hook", hook)) }.isSuccess
  check(valid("c".repeat(600), "h".repeat(120)) && !valid("c".repeat(601), "h") && !valid("c", "h".repeat(121)) && !valid("", "h"))
  check(runCatching { AudioParameters.validate("audio.live.proactive", JSONObject().put("sessionId", "audio-1").put("offerId", "o")
    .put("context", "c").put("hook", "h").put("extra", 1)) }.isFailure)
  println("PASS Minor 3: audio.live.proactive context ≤ 600 and hook ≤ 120, unknown fields refused")

  // The voice tool can switch the style only; the argument is forwarded validated.
  d.put("input", null)
  d.event(MossWireProtocol.Event.InputTranscript("u9", "別再主動講話了", true))
  d.event(MossWireProtocol.Event.ToolCall("style-call", "taku_agent", """{"action":"proactive","proactiveStyle":"off"}"""))
  check(events.filterIsInstance<LiveAudioEvent.Tool>().last().let { it.action == "proactive" && JSONObject(it.args).getString("proactiveStyle") == "off" })
  println("PASS MossLiveProactiveTest: dwell, atomic gates, fence, recoverable playback timeout, visual hold and voice style")
}
