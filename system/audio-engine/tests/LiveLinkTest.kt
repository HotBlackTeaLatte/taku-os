// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

import org.agentos.audio.LiveLink.Effect
import org.agentos.audio.LiveLink.Input
import org.agentos.audio.LiveLink.State

private fun step(state: State, input: Input, expect: State, vararg effects: Effect) {
    val (next, out) = LiveLink.reduce(state, input)
    check(next == expect) { "$state + $input -> $next, expected $expect" }
    check(out == effects.toList()) { "$state + $input effects $out, expected ${effects.toList()}" }
}

/** Every transition of the MOSS-Live connection state machine (pure, no Android). */
fun main() {
    val budget = LiveLink.RETRY_BUDGET_MS
    check((1..7).map(LiveLink::backoffMs) == listOf(1_000L, 2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 32_000L))
    check(LiveLink.initial(false) == State.Connecting(false) && LiveLink.initial(true) == State.Paused)

    // First connect of a lease: success, and failures are reported at once (no silent retries).
    step(State.Connecting(false), Input.Ready(0), State.Connected())
    step(State.Connecting(false), Input.Lost("NETWORK_FAILED", 0, true), State.Ended("NETWORK_FAILED"), Effect.End("NETWORK_FAILED"))
    step(State.Connecting(false), Input.Lost("PROVIDER_AUTH_FAILED", 0, true), State.Ended("PROVIDER_AUTH_FAILED"), Effect.End("PROVIDER_AUTH_FAILED"))
    // A connect after the lease was established (wake from cold, unmute) retries like a drop.
    step(State.Connecting(true), Input.Lost("CONNECT_TIMEOUT", 0, true), State.Retrying(1, 1_000, budget), Effect.Reconnecting(1))
    step(State.Connecting(true), Input.Lost("PROVIDER_BILLING", 0, true), State.Ended("PROVIDER_BILLING"), Effect.End("PROVIDER_BILLING"))
    println("PASS LiveLink connecting: first-connect failures end; established connects retry transient losses")

    // Hot standby is tracked, and only hot that cannot turn cold is capped.
    step(State.Connected(), Input.Hot(500), State.Connected(500))
    step(State.Connected(500), Input.Hot(900), State.Connected(500))
    step(State.Connected(500), Input.Active, State.Connected())
    step(State.Connected(500), Input.HotCheck(60_499, false, 60_000), State.Connected(500))
    step(State.Connected(500), Input.HotCheck(60_500, true, 60_000), State.Connected(500))
    step(State.Connected(500), Input.HotCheck(60_500, false, 60_000), State.Ended(LiveLink.STANDBY_LIMIT), Effect.End(LiveLink.STANDBY_LIMIT))
    step(State.Connected(), Input.HotCheck(999_999, false, 60_000), State.Connected())
    println("PASS LiveLink hot cap: hot standby that cannot go cold ends after the limit; active or cold-capable never does")

    // Cold standby and mute.
    step(State.Connected(500), Input.Cold, State.Cold)
    step(State.Cold, Input.Wake, State.Connecting(true))
    step(State.Connected(), Input.Wake, State.Connected())
    step(State.Cold, Input.Lost("NETWORK_FAILED", 0, true), State.Cold)
    step(State.Connected(), Input.Mute, State.Paused)
    step(State.Retrying(2, 5_000, budget), Input.Mute, State.Paused)
    step(State.Paused, Input.Unmute, State.Connecting(true))
    step(State.Connected(), Input.Unmute, State.Connected())
    step(State.Paused, Input.Lost("NETWORK_FAILED", 0, true), State.Paused)
    println("PASS LiveLink standby/mute: cold, wake, mute and unmute move the link; stale losses are ignored")

    // Provider rotation (session.closing reconnect=true): switch when quiet or at the deadline.
    step(State.Connected(), Input.ProviderClosing(false, 0), State.Connected())
    step(State.Connected(300), Input.ProviderClosing(true, 1_000), State.Rotating(1_000 + LiveLink.ROTATE_GRACE_MS, 300))
    val rotating = State.Rotating(6_000, null)
    step(rotating, Input.Hot(2_000), State.Rotating(6_000, 2_000))
    step(State.Rotating(6_000, 2_000), Input.Active, rotating)
    step(rotating, Input.Tick(2_000, quiet = false), rotating)
    step(rotating, Input.Tick(2_000, quiet = true), State.Reconnecting(0, 2_000 + budget), Effect.Reconnect(0))
    step(rotating, Input.Tick(6_000, quiet = false), State.Reconnecting(0, 6_000 + budget), Effect.Reconnect(0))
    step(rotating, Input.Lost("NETWORK_FAILED", 3_000, true), State.Reconnecting(0, 3_000 + budget), Effect.Reconnect(0))
    step(rotating, Input.Lost("PROVIDER_REJECTED", 3_000, true), State.Ended("PROVIDER_REJECTED"), Effect.End("PROVIDER_REJECTED"))
    step(rotating, Input.HotCheck(999_999, false, 1), rotating)
    step(State.Reconnecting(0, 62_000), Input.Ready(2_500), State.Connected())
    // R1-M2: hot standby survives the rotation.
    step(State.Rotating(6_000, 300), Input.Tick(2_000, quiet = true), State.Reconnecting(0, 2_000 + budget, 300), Effect.Reconnect(0))
    step(State.Rotating(6_000, 300), Input.Lost("NETWORK_FAILED", 3_000, true), State.Reconnecting(0, 3_000 + budget, 300), Effect.Reconnect(0))
    step(State.Reconnecting(0, 62_000, 300), Input.Ready(2_500), State.Connected(300))
    println("PASS LiveLink rotation: closing waits for quiet or its deadline, a drop meanwhile switches at once")

    // Drops: back off inside the budget, then cold standby or end.
    step(State.Connected(), Input.Lost("NETWORK_FAILED", 10_000, true), State.Retrying(1, 11_000, 10_000 + budget), Effect.Reconnecting(1))
    step(State.Connected(), Input.Lost("PROVIDER_REJECTED", 10_000, true), State.Ended("PROVIDER_REJECTED"), Effect.End("PROVIDER_REJECTED"))
    val waiting = State.Retrying(1, 11_000, 70_000)
    step(waiting, Input.Tick(10_999, true), waiting)
    step(waiting, Input.Tick(11_000, false), State.Reconnecting(1, 70_000), Effect.Reconnect(1))
    step(waiting, Input.Lost("NETWORK_FAILED", 10_500, true), waiting)
    step(waiting, Input.Ready(10_500), waiting)
    step(State.Reconnecting(1, 70_000), Input.Lost("CONNECT_TIMEOUT", 31_000, true), State.Retrying(2, 33_000, 70_000), Effect.Reconnecting(2))
    step(State.Reconnecting(1, 70_000), Input.Lost("PROVIDER_AUTH_FAILED", 31_000, true), State.Ended("PROVIDER_AUTH_FAILED"), Effect.End("PROVIDER_AUTH_FAILED"))
    step(State.Reconnecting(1, 70_000), Input.Ready(12_000), State.Connected())
    // Out of budget: the next backoff would end past budgetEnd.
    step(State.Reconnecting(5, 70_000), Input.Lost("NETWORK_FAILED", 50_000, true), State.Cold, Effect.GoCold(LiveLink.NETWORK_LOST))
    step(State.Reconnecting(5, 70_000), Input.Lost("NETWORK_FAILED", 50_000, false), State.Ended("NETWORK_FAILED"), Effect.End("NETWORK_FAILED"))
    // R1-M2: hot standby is carried through every retry step, and a wake during the outage clears it.
    step(State.Connected(500), Input.Lost("NETWORK_FAILED", 10_000, true), State.Retrying(1, 11_000, 10_000 + budget, 500), Effect.Reconnecting(1))
    step(State.Retrying(1, 11_000, 70_000, 500), Input.Tick(11_000, true), State.Reconnecting(1, 70_000, 500), Effect.Reconnect(1))
    step(State.Reconnecting(1, 70_000, 500), Input.Lost("NETWORK_FAILED", 31_000, true), State.Retrying(2, 33_000, 70_000, 500), Effect.Reconnecting(2))
    step(State.Reconnecting(1, 70_000, 500), Input.Ready(12_000), State.Connected(500))
    step(State.Retrying(1, 11_000, 70_000, 500), Input.Active, State.Retrying(1, 11_000, 70_000, null))
    step(State.Reconnecting(1, 70_000), Input.Hot(12_000), State.Reconnecting(1, 70_000, 12_000))
    step(State.Reconnecting(1, 70_000, 500), Input.Hot(12_000), State.Reconnecting(1, 70_000, 500))
    step(State.Retrying(1, 11_000, 70_000, 500), Input.HotCheck(999_999, false, 1), State.Retrying(1, 11_000, 70_000, 500))
    println("PASS LiveLink retry: 1/2/4/8/16 s backoff inside 60 s, then cold standby when possible, else end")

    // A whole outage from the first drop: attempts stay within the 60 s budget.
    var state: State = State.Connected()
    var now = 100_000L
    var attempts = 0
    var outcome: List<Effect> = emptyList()
    var r = LiveLink.reduce(state, Input.Lost("NETWORK_FAILED", now, true)); state = r.first
    while(state is State.Retrying) {
        now = state.retryAt
        r = LiveLink.reduce(state, Input.Tick(now, true)); state = r.first
        check(r.second == listOf(Effect.Reconnect((state as State.Reconnecting).attempt)))
        attempts++
        now += 500 // the attempt fails quickly
        r = LiveLink.reduce(state, Input.Lost("NETWORK_FAILED", now, true)); state = r.first; outcome = r.second
    }
    check(state == State.Cold && outcome == listOf(Effect.GoCold(LiveLink.NETWORK_LOST)) && attempts == 5 && now - 100_000L <= budget) { "$state $attempts ${now - 100_000L}" }
    println("PASS LiveLink outage: $attempts attempts in ${now - 100_000L} ms, then cold standby")

    // Ended absorbs everything.
    val ended = State.Ended("X")
    listOf(Input.Ready(0), Input.Hot(0), Input.Active, Input.Cold, Input.Wake, Input.Mute, Input.Unmute,
        Input.ProviderClosing(true, 0), Input.Lost("NETWORK_FAILED", 0, true), Input.Tick(0, true), Input.HotCheck(0, false, 0))
        .forEach { step(ended, it, ended) }
    // Inputs a state does not use leave it unchanged.
    step(State.Cold, Input.Ready(0), State.Cold)
    step(State.Paused, Input.Tick(0, true), State.Paused)
    step(State.Connected(), Input.Tick(0, true), State.Connected())
    step(State.Retrying(1, 1, 2), Input.ProviderClosing(true, 0), State.Retrying(1, 1, 2))
    step(State.Connecting(false), Input.Hot(0), State.Connecting(false))
    println("PASS LiveLinkTest: every state x input transition")
}
