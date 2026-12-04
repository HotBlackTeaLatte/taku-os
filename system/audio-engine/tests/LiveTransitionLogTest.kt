// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import java.io.File
import java.nio.file.Files

private var checks = 0
private fun check(value: Boolean, message: String) { checks++; if (!value) throw AssertionError(message) }

fun main() {
    val directory = Files.createTempDirectory("live-transitions").toFile()
    val file = File(directory, "live-transitions.jsonl")
    var now = 1_000L
    val log = LiveTransitionLog(file, capacity = 5) { now++ }
    check(log.read().isNull("lastEndReason") && log.read().getJSONArray("transitions").length() == 0, "A new log is empty")

    check(log.record("engine", "started"), "Engine start is recorded")
    check(log.record("live", "opened", "wake", "s1"), "Live open is recorded")
    check(log.record("live", "connected", session = "s1", aspect = "connection"), "Connection phase is recorded")
    check(!log.record("live", "connected", session = "s1", aspect = "connection"), "Repeated quality updates are dropped")
    check(log.record("live", "hot_standby", "quiet", "s1", "standby"), "Standby is tracked apart from connection")
    check(!log.record("live", "connected", session = "s1", aspect = "connection"), "Standby changes do not re-log the connection")
    check(log.record("live", "ended", "NETWORK_FAILED", "s1"), "Live end is recorded")
    val end = log.lastEndReason()!!
    check(end.getString("reason") == "NETWORK_FAILED" && end.getString("session") == "s1", "lastEndReason names the end: $end")

    // Ring: only the newest [capacity] entries stay readable.
    check(log.record("wake", "listening") && log.record("wake", "off"), "Wake states are recorded")
    val ring = log.read().getJSONArray("transitions")
    check(ring.length() == 5 && ring.getJSONObject(4).getString("state") == "off" && ring.getJSONObject(0).getString("state") == "connected",
        "Oldest entries fall off: $ring")

    // A new process (engine restarted after being killed) reads the same history from disk.
    val reopened = LiveTransitionLog(file, capacity = 5) { now++ }
    check(reopened.read().getJSONArray("transitions").toString() == ring.toString(), "History survives a restart")
    check(reopened.lastEndReason()!!.getString("reason") == "NETWORK_FAILED", "lastEndReason survives a restart")
    check(reopened.record("wake", "off"), "The first state after a restart is always recorded")

    // The file is compacted, never grows without bound, and tolerates a torn last line.
    repeat(40) { reopened.record("wake", if (it % 2 == 0) "listening" else "paused") }
    check(file.readLines().size <= 10, "File stays within twice the capacity: ${file.readLines().size}")
    file.appendText("{\"subject\":\"wake\",\"sta")
    val torn = LiveTransitionLog(file, capacity = 5) { now++ }
    check(torn.read().getJSONArray("transitions").length() == 5, "A torn line is skipped")
    println("LiveTransitionLogTest: $checks checks passed")
}
