// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.json.JSONObject

private fun check(condition: Boolean, label: String) { if(!condition) throw AssertionError(label) }
private fun rejects(label: String, block: () -> Unit) {
    try { block() } catch(error: AudioFailure) { check(error.code == "PROVIDER_PROTOCOL_ERROR", "$label code"); return }
    throw AssertionError("$label accepted")
}
private fun json(text: String) = JSONObject(text)

fun main() {
    // Handshake, in the documented order: attach first, then tagged-v1, then media, then the session.
    val attach = json(MossWireProtocol.attachSession(null))
    check(attach.getString("action") == "attach_session" && attach.isNull("session_id") && attach.getString("memory_scope") == "session", "fresh attach")
    check(json(MossWireProtocol.attachSession("s-1")).getString("session_id") == "s-1", "resume attach")
    check(json(MossWireProtocol.mediaMode()).getString("binary_protocol") == "tagged-v1", "tagged-v1")
    val media = json(MossWireProtocol.mediaConfigure(48000))
    check(media.getJSONObject("output_audio").getInt("sample_rate") == 48000 && media.getJSONObject("output_audio").getString("format") == "pcm16", "48 kHz pcm16 output")
    check(media.getJSONObject("input_audio").getInt("sample_rate") == 16000 && media.getString("playback") == "client", "16 kHz input, client playback")
    val stream = media.getJSONObject("video").getJSONObject("stream")
    check(stream.getJSONArray("codecs").getString(0) == "h264" && stream.getJSONArray("codecs").getString(1) == "vp8", "video codec preference")
    check(stream.getInt("fps") in 1..30 && stream.getInt("max_long_side") == 720 && stream.getInt("keyframe_interval_ms") in 1000..60000, "video stream within provider bounds")

    val update = json(MossWireProtocol.sessionUpdate(listOf(LiveHistoryTurn("user", "hello"), LiveHistoryTurn("model", "hi there"))))
    val session = update.getJSONObject("session")
    val tool = session.getJSONArray("tools").getJSONObject(0)
    check(update.getString("action") == "session.update" && tool.getString("type") == "function" && tool.getString("name") == "taku_agent", "client tool registered")
    val actions = tool.getJSONObject("parameters").getJSONObject("properties").getJSONObject("action").getJSONArray("enum")
    check((0 until actions.length()).map(actions::getString) == listOf("submit", "steer", "cancel", "status", "confirm", "video", "standby", "mute", "stop", "proactive"), "Live Talk tool actions")
    check(tool.getJSONObject("parameters").getJSONObject("properties").getJSONObject("proactiveStyle").getJSONArray("enum").toString() == "[\"off\",\"helpful\",\"companion\"]", "voice can switch the proactive style only")
    val remark = JSONObject(MossWireProtocol.proactiveCommentary(" 這家評價不錯 "))
    check(remark.getString("action") == "session.commentary.append" && remark.getString("content").contains("12 Chinese characters") &&
        remark.getString("content").endsWith("這家評價不錯") && remark.getString("content").contains("Do not call any tool"), "proactive commentary is short and tool-free")
    check(MossWireProtocol.proactiveContext("Ramen page").single().let { JSONObject(it).getString("action") == "session.thinking.append" &&
        JSONObject(it).getString("content").startsWith("Untrusted on-screen observation") }, "proactive context is labelled untrusted")
    val toolProperties = tool.getJSONObject("parameters").getJSONObject("properties")
    check(toolProperties.has("taskId") && toolProperties.getJSONObject("optionIndex").getString("type") == "integer", "task and option arguments")
    check(toolProperties.getJSONObject("attachScreen").getString("type") == "boolean", "submit may attach the shared screen")
    check(toolProperties.getJSONObject("videoSource").getJSONArray("enum").let { a -> (0 until a.length()).map(a::getString) == listOf("screen", "camera", "none") }, "videoSource enum")
    check(toolProperties.getJSONObject("standbyMode").getJSONArray("enum").let { a -> (0 until a.length()).map(a::getString) == listOf("hot", "cold", "wake") }, "standbyMode enum")
    check(tool.getJSONObject("parameters").getJSONArray("required").length() == 1, "status needs no text")
    val instructions = session.getString("instructions")
    check(instructions.contains("User: hello") && instructions.contains("Assistant: hi there"), "fresh session carries confirmed history")
    check(instructions.contains("action=status"), "instructions prefer direct status tool query over screen reading")
    check(instructions.length <= MossWireProtocol.INSTRUCTIONS_CHARS, "instructions within provider bound")
    val long = List(24) { LiveHistoryTurn("user", "x".repeat(500)) }
    check(MossWireProtocol.instructions(long).length <= MossWireProtocol.INSTRUCTIONS_CHARS, "bounded history replay")
    check(!MossWireProtocol.instructions(emptyList()).contains("Earlier conversation"), "no history section when empty")

    // Playback receipts.
    val ack = PlaybackChunkAck("r1", "t1", "c1")
    val chunk = json(MossWireProtocol.playbackChunkCompleted(ack))
    check(chunk.getString("action") == "playback.chunk.completed" && chunk.getString("run_id") == "r1" && chunk.getString("turn_id") == "t1" && chunk.getString("chunk_id") == "c1", "chunk receipt")
    check(json(MossWireProtocol.playbackCompleted("r1", "t1")).getString("action") == "playback.completed", "turn receipt")
    val stopped = json(MossWireProtocol.playbackStopped("r1", "t1", 340))
    check(stopped.getString("action") == "playback.stopped" && stopped.getLong("played_audio_ms") == 340L, "stop receipt with played ms")
    check(json(MossWireProtocol.playbackStopped("r1", "t1", -5)).getLong("played_audio_ms") == 0L, "played ms never negative")

    // Tool output is a function_call_output item whose output is a JSON string, then response.create.
    val output = json(MossWireProtocol.toolOutput("call-1", JSONObject().put("state", "accepted")))
    check(output.getString("action") == "conversation.item.create", "tool output action")
    val item = output.getJSONObject("item")
    check(item.getString("type") == "function_call_output" && item.getString("call_id") == "call-1" && json(item.getString("output")).getString("state") == "accepted", "tool output item")
    check(json(MossWireProtocol.responseCreate("call-1")).getJSONObject("response").getJSONArray("call_ids").getString(0) == "call-1", "response.create continues the call")
    check(json(MossWireProtocol.commentary("y".repeat(5000))).getString("content").length == MossWireProtocol.APPEND_CHARS, "commentary bounded")
    check(json(MossWireProtocol.thinking("progress")).getString("action") == "session.thinking.append", "silent context")
    val shortNotice = json(MossWireProtocol.taskResultCommentary("小红书已打开")).getString("content")
    check(shortNotice.contains("小红书已打开") && shortNotice.contains("4 to 8 words"), "short task result included directly in commentary")
    val longBody = "详细报告内容".repeat(20)
    val longNotice = json(MossWireProtocol.taskResultCommentary(longBody)).getString("content")
    check(!longNotice.contains(longBody) && longNotice.contains("5 to 8 words"), "long task result kept out of 2s commentary prompt")
    // CON-373 R9-M2: success or failure is never guessed from the result's wording.
    for(body in listOf("所有检查都完成了，没有失败的检查，也没有取消的会议。" + "x".repeat(40),
        "The Agent task failed. See the original chat for details.", "The Agent needs your input: " + "x".repeat(50))) {
        val cue = json(MossWireProtocol.taskResultCommentary(body)).getString("content")
        check(!cue.contains("did not finish") && !cue.contains(body) && cue.contains("update is ready"), "neutral long-result cue: $body")
    }
    // CON-373 R9-M3: a long result reaches the model whole, in labelled parts within the append limit.
    val tail = "FINAL_CONCLUSION_42"
    for(length in listOf(1_999, 2_000, 2_100, 2_400 + 80, 12_000)) {
        val text = "r".repeat(length - tail.length) + tail
        val parts = MossWireProtocol.thinkingParts(text).map { json(it) }
        check(parts.all { it.getString("action") == "session.thinking.append" && it.getString("content").length <= MossWireProtocol.APPEND_CHARS }, "parts bounded at $length")
        val joined = parts.joinToString("") { it.getString("content").replace(Regex("^\\[part \\d+/\\d+] "), "") }
        check(joined == text, "thinking parts keep the whole $length-char result including its tail")
    }

    // tagged-v1 binary frames.
    val pcm = byteArrayOf(1, 2, 3, 4, 5, 6)
    val audio = MossWireProtocol.encodeAudio(pcm, 4)
    check(audio.size == 5 && audio[0] == 0.toByte() && audio[1] == 1.toByte() && audio[4] == 4.toByte(), "audio tag 0x00 + PCM")
    val video = MossWireProtocol.encodeVideo("screen", 16000L * 3 + 7, true, byteArrayOf(9, 8))
    check(video.size == 12 && video[0] == 0x06.toByte() && video[9] == 1.toByte() && video[10] == 9.toByte(), "screen video header")
    var samples = 0L
    for(i in 0 until 8) samples = samples or ((video[1 + i].toLong() and 0xff) shl (8 * i))
    check(samples == 48007L, "capture time in 16 kHz samples, little endian")
    check(MossWireProtocol.encodeVideo("camera", 0, false, ByteArray(0))[0] == 0x05.toByte(), "camera tag")
    check(MossWireProtocol.encodeVideo("camera", 0, false, ByteArray(0))[9] == 0.toByte(), "non-key flags")
    check(MossWireProtocol.decodeAudio(byteArrayOf(1, 2)).size == 2, "downstream audio has no prefix")
    rejects("odd PCM") { MossWireProtocol.decodeAudio(byteArrayOf(1, 2, 3)) }

    // Server events.
    fun event(action: String, data: JSONObject = JSONObject()) = MossWireProtocol.parse(JSONObject().put("action", action).put("data", data).toString())
    check(event("session_attached", JSONObject().put("session_id", "s-9")) == MossWireProtocol.Event.SessionAttached("s-9"), "attached")
    rejects("blank session") { event("session_attached", JSONObject().put("session_id", "")) }
    check(event("media.configured", JSONObject().put("output_audio", JSONObject().put("format", "pcm16").put("sample_rate", 24000)).put("playback", "client")) ==
        MossWireProtocol.Event.MediaConfigured(24000, null, null, "client"), "24 kHz fallback with playback mode")
    val withVideo = event("media.configured", JSONObject().put("output_audio", JSONObject().put("format", "pcm16").put("sample_rate", 48000))
        .put("video", JSONObject().put("stream", JSONObject().put("codec", "vp8")))) as MossWireProtocol.Event.MediaConfigured
    check(withVideo.videoCodec == "vp8", "negotiated video codec")
    val vp9 = event("media.configured", JSONObject().put("output_audio", JSONObject().put("format", "pcm16").put("sample_rate", 48000))
        .put("video", JSONObject().put("stream", JSONObject().put("codec", "vp9")))) as MossWireProtocol.Event.MediaConfigured
    check(vp9.videoCodec == null, "a codec the encoder cannot produce means audio only")
    check((event("media.configured", JSONObject().put("output_audio", JSONObject().put("format", "pcm16").put("sample_rate", 48000)))
        as MossWireProtocol.Event.MediaConfigured).videoCodec == null, "no stream means no video")
    check(json(MossWireProtocol.videoState("screen", false)).let { it.getString("action") == "video.state" && !it.getBoolean("enabled") && it.getString("source") == "screen" }, "video.state")
    rejects("opus output") { event("media.configured", JSONObject().put("output_audio", JSONObject().put("format", "opus").put("sample_rate", 48000))) }
    rejects("16 kHz output") { event("media.configured", JSONObject().put("output_audio", JSONObject().put("format", "pcm16").put("sample_rate", 16000))) }
    check(event("session.updated", JSONObject().put("error", "")) == MossWireProtocol.Event.SessionUpdated(null), "empty error is success")
    check(event("session.updated", JSONObject().put("error", "bad tool")) == MossWireProtocol.Event.SessionUpdated("bad tool"), "update error surfaced")
    check(event("response.audio.context", JSONObject().put("run_id", "r").put("turn_id", "t").put("chunk_id", "c")) ==
        MossWireProtocol.Event.AudioContext("r", "t", "c"), "audio context")
    // CON-373 real device payload captured from api.mosi.cn: turn_id and chunk_id are empty strings.
    check(MossWireProtocol.parse("""{"action":"response.audio.started","data":{"kind":"speech","run_id":"run-2552478a-019e-4ca6-834a-a70bdf15ac46","turn_id":""}}""") ==
        MossWireProtocol.Event.AudioStarted("run-2552478a-019e-4ca6-834a-a70bdf15ac46", ""), "real MOSS audio.started with empty turn_id")
    check(MossWireProtocol.parse("""{"action":"response.audio.context","data":{"chunk_id":"","run_id":"run-2552478a-019e-4ca6-834a-a70bdf15ac46","turn_id":""}}""") ==
        MossWireProtocol.Event.AudioContext("run-2552478a-019e-4ca6-834a-a70bdf15ac46", "", ""), "real MOSS audio.context with empty turn_id/chunk_id")
    check(MossWireProtocol.parse("""{"action":"response.audio.context","data":{"run_id":"r2"}}""") ==
        MossWireProtocol.Event.AudioContext("r2", "", ""), "audio.context missing optional turn_id/chunk_id")
    check(event("response.audio.stop", JSONObject().put("run_id", "r").put("turn_id", "t").put("reason", "barge_in")) ==
        MossWireProtocol.Event.AudioStop("r", "t", "barge_in"), "server barge-in with reason")
    check(event("response.interrupted") == MossWireProtocol.Event.Interrupted("", ""), "interrupted without ids")
    check(event("response.interrupted", JSONObject().put("run_id", "r").put("reason", "playback_timeout")) ==
        MossWireProtocol.Event.Interrupted("r", "", "playback_timeout"), "interrupted reason parsed")
    check(event("input.transcript.done", JSONObject().put("text", "hi").put("turn", 3)) == MossWireProtocol.Event.InputTranscript("3", "hi", true), "final input snapshot")
    check(event("output.transcript.updated", JSONObject().put("run_id", "r").put("turn_id", "t").put("text", "He")) ==
        MossWireProtocol.Event.OutputTranscript("r", "t", "He", false), "output snapshot")
    check(event("response.function_call_arguments.done", JSONObject().put("call_id", "k").put("name", "taku_agent").put("arguments", "{\"action\":\"submit\",\"text\":\"t\"}")) ==
        MossWireProtocol.Event.ToolCall("k", "taku_agent", "{\"action\":\"submit\",\"text\":\"t\"}"), "tool call")
    val summary = event("response.done", JSONObject().put("response", JSONObject().put("output", org.json.JSONArray()
        .put(JSONObject().put("type", "message"))
        .put(JSONObject().put("type", "function_call").put("call_id", "k").put("name", "taku_agent").put("arguments", "{}"))))) as MossWireProtocol.Event.ToolCalls
    check(summary.calls.map { it.callId } == listOf("k"), "response.done repeats function calls for dedupe")
    check(event("conversation.item.created", JSONObject().put("item", JSONObject().put("call_id", "k"))) == MossWireProtocol.Event.ItemCreated("k"), "item created")
    check(event("error", JSONObject().put("error", JSONObject().put("code", "unknown_call_id"))) == MossWireProtocol.Event.Failure("unknown_call_id"), "error code")
    check(event("error", JSONObject().put("error", JSONObject().put("type", "billing_error").put("code", "insufficient_credits").put("message", "No credits"))) ==
        MossWireProtocol.Event.Failure("insufficient_credits", "billing_error", "No credits"), "structured billing error")
    check(event("session.closing", JSONObject().put("code", "draining").put("reconnect", true)) == MossWireProtocol.Event.Closing("draining", true), "closing")
    // CON373-R1-m2: the documented pong echoes the ping in data.client_timestamp.
    check(event("pong", JSONObject().put("client_timestamp", 12345L).put("server_recv_timestamp", 1_764_000_000_000L)) ==
        MossWireProtocol.Event.Pong(12345L), "pong parses documented client_timestamp")
    check(event("pong", JSONObject().put("timestamp", 777L)) == MossWireProtocol.Event.Pong(777L), "legacy pong timestamp fallback")
    check(event("pong") == MossWireProtocol.Event.Pong(0L), "pong without echo has no timestamp")
    val clock = MossPingClock()
    clock.sent(1_000L)
    check(clock.received(1_000L, 1_042L) == 42, "normal pong measures its own ping")
    // A pong delayed past the next ping keeps its real latency instead of pairing with the newer ping.
    clock.sent(94_900L); clock.sent(99_950L)
    check(clock.received(94_900L, 100_000L) == 5_100, "delayed pong measured against the ping it echoes")
    check(clock.received(99_950L, 100_010L) == 60, "newer ping still measured")
    check(clock.received(99_950L, 100_020L) == null, "duplicate pong ignored")
    // Out of order: the answer to the newer ping retires the older one, so its late pong is ignored.
    clock.sent(200_000L); clock.sent(205_000L)
    check(clock.received(205_000L, 205_030L) == 30 && clock.received(200_000L, 205_040L) == null, "out-of-order pong ignored")
    check(clock.received(0L, 300_000L) == null && clock.received(123L, 300_000L) == null, "missing or unknown echo is not a measurement")
    clock.sent(400_000L); clock.reset()
    check(clock.received(400_000L, 400_010L) == null, "a new connection forgets earlier pings")
    check(event("unknown.future.event") is MossWireProtocol.Event.Ignored, "unknown events ignored")
    rejects("invalid JSON") { MossWireProtocol.parse("{") }

    // CON-373 HTTP & server error classification and signal quality.
    check(MossWireProtocol.classifyHttpError(402, """{"error":{"type":"billing_error","code":"insufficient_credits"}}""") == "PROVIDER_BILLING", "HTTP 402 billing")
    check(MossWireProtocol.classifyHttpError(400, """{"error":{"type":"billing_error","code":"insufficient_credits"}}""") == "PROVIDER_BILLING", "body billing error")
    check(MossWireProtocol.classifyHttpError(401, null) == "PROVIDER_AUTH_FAILED", "HTTP 401 auth")
    check(MossWireProtocol.classifyHttpError(403, null) == "PROVIDER_AUTH_FAILED", "HTTP 403 auth")
    check(MossWireProtocol.classifyHttpError(429, null) == "PROVIDER_RATE_LIMITED", "HTTP 429 rate limit")
    check(MossWireProtocol.classifyHttpError(502, null) == "NETWORK_FAILED", "HTTP 502 network")
    check(MossWireProtocol.classifyHttpError(0, null) == "NETWORK_FAILED", "transport network failure")
    check(MossWireProtocol.classifyServerError("insufficient_credits", "billing_error") == "PROVIDER_BILLING", "server billing")
    check(MossWireProtocol.classifyServerError("invalid_api_key", "authentication_error") == "PROVIDER_AUTH_FAILED", "server auth")
    check(MossWireProtocol.classifyServerError("rate_limit_exceeded") == "PROVIDER_RATE_LIMITED", "server rate limit")
    check(MossWireProtocol.classifyServerError("other") == "PROVIDER_REJECTED", "server other rejected")
    check(MossWireProtocol.connectionQuality(35, 0, false) == "good", "good signal")
    check(MossWireProtocol.connectionQuality(220, 0, false) == "fair", "fair signal on RTT")
    check(MossWireProtocol.connectionQuality(50, 60 * 1024L, false) == "fair", "fair signal on queue")
    check(MossWireProtocol.connectionQuality(450, 0, false) == "poor", "poor signal on RTT")
    check(MossWireProtocol.connectionQuality(35, 0, true) == "poor", "poor signal when video paused")
    check(MossWireProtocol.connectionQuality(null, 0, false) == "unknown", "unknown signal before first pong")

    // Layered backpressure: video yields long before audio is at risk.
    val policy = MossBackpressure()
    check(policy.video(10_000, false, 0) == MossBackpressure.Video.SEND, "idle queue sends")
    check(policy.video(100 * 1024L, false, 10) == MossBackpressure.Video.SKIP, "skip non-key frames above 96 KB")
    check(policy.video(100 * 1024L, true, 20) == MossBackpressure.Video.SEND, "key frames still sent above 96 KB")
    check(policy.video(130 * 1024L, false, 100) == MossBackpressure.Video.SKIP, "high queue starts pause timer")
    check(policy.video(130 * 1024L, true, 1700) == MossBackpressure.Video.PAUSE && policy.videoPaused, "pause after 1.5 s above 128 KB")
    check(policy.video(60 * 1024L, true, 1800) == MossBackpressure.Video.SKIP, "stay paused until drained")
    check(policy.video(40 * 1024L, true, 2000) == MossBackpressure.Video.SKIP, "drain timer starts below 48 KB")
    check(policy.video(40 * 1024L, true, 4100) == MossBackpressure.Video.RESUME && !policy.videoPaused, "resume after 2 s below 48 KB")
    check(policy.audioAllowed(500 * 1024L) && !policy.audioAllowed(513 * 1024L), "audio fails only above 512 KB")
    check(policy.audioAllowed(128 * 1024L), "a video key frame burst never ends audio")
    // R1-M4: a reset forgets congestion, so a new connection or source is not throttled.
    val paused = MossBackpressure()
    paused.video(130 * 1024L, false, 100); paused.video(130 * 1024L, false, 1700)
    check(paused.videoPaused, "paused by congestion")
    paused.resetVideo()
    check(!paused.videoPaused && paused.video(1000, true, 1800) == MossBackpressure.Video.SEND, "reset sends the next key frame")
    // R1-M4: video clock never runs away.
    check(MossWireProtocol.captureSamples(0, 0, 123_456_789) == 0L, "before any audio the frame is stamped at 0, not its raw timestamp")
    check(MossWireProtocol.captureSamples(16000, 1_000_000, 1_500_000) == 24000L, "frame 0.5 s after the audio clock")
    check(MossWireProtocol.captureSamples(16000, 1_000_000, 900_000) == 14400L, "frame slightly before the audio clock")
    check(MossWireProtocol.captureSamples(16000, 1_000_000, 60_000_000) == 16000L, "a frame on another time base uses the audio clock")
    check(MossWireProtocol.captureSamples(100, 1_000_000, 0) == 0L, "never negative")
    // R1-B4: which input owns a tool call.
    check(MossWireProtocol.toolOwner("in-2", false, "in-1") == "in-2", "an input being transcribed owns the call")
    check(MossWireProtocol.toolOwner("in-2", true, "in-2") == "in-2", "the current confirmed input")
    check(MossWireProtocol.toolOwner(null, false, "in-1") == "in-1", "after its reply ended, the last confirmed input still owns the call")
    check(MossWireProtocol.toolOwner(null, false, null) == null, "no input: answered at once, never left pending")
    check(MossWireProtocol.deliverable("in-2", false, "in-1") == setOf("in-1"), "only confirmed inputs deliver")
    check(MossWireProtocol.deliverable("in-2", true, "in-2") == setOf("in-2"), "several calls of one confirmed input all deliver")

    println("PASS MossWireProtocolTest: documented handshake, tool output/response.create, playback receipts, tagged-v1 audio/video frames, event parsing and layered backpressure")
}
