// SPDX-License-Identifier: Apache-2.0
package org.agentos.audio

/**
 * The MOSS-Live provider connection as an explicit state machine. [reduce] is pure: the driver
 * feeds it what happened and carries out the returned effects, so every transition is host-tested.
 *
 * The connection never ends because the network blinked. A provider rotation
 * (`session.closing{reconnect=true}`) opens the replacement at the next quiet moment; a lost
 * socket is retried inside the driver with backoff for [RETRY_BUDGET_MS] while the audio route and
 * the foreground service stay up. When the budget runs out the session goes to cold standby if the
 * phone can listen locally, and ends otherwise. Hot standby that cannot turn cold is capped.
 * Standby itself (active / hot / cold timing) stays with [LiveStandbyPolicy]; the driver reports
 * each standby change here.
 */
internal object LiveLink {
    sealed interface State {
        /** Mic paused by the user: no provider connection. */
        data object Paused : State
        /** A connection is being opened. [established] once this lease has been connected before (or woke from cold). */
        data class Connecting(val established: Boolean) : State
        /** Connected; [hotSince] is when hot standby began, or null while active. */
        data class Connected(val hotSince: Long? = null) : State
        /** The provider is retiring this connection; replace it when quiet or at [deadline]. */
        data class Rotating(val deadline: Long, val hotSince: Long? = null) : State
        /**
         * Waiting [retryAt] before reconnect attempt [attempt]; the whole outage must recover by [budgetEnd].
         * [hotSince] carries hot standby across the outage so its limit still counts from when it began.
         */
        data class Retrying(val attempt: Int, val retryAt: Long, val budgetEnd: Long, val hotSince: Long? = null) : State
        /** Replacement connection [attempt] in flight (0 is a provider rotation). */
        data class Reconnecting(val attempt: Int, val budgetEnd: Long, val hotSince: Long? = null) : State
        /** Cold standby: no connection, the phone listens locally. */
        data object Cold : State
        data class Ended(val code: String) : State
    }

    sealed interface Input {
        data class Ready(val now: Long) : Input
        data class Hot(val now: Long) : Input
        data object Active : Input
        data object Cold : Input
        /** Cold standby woke (speech, a task result, typed text): a connection opens again. */
        data object Wake : Input
        data object Mute : Input
        data object Unmute : Input
        data class ProviderClosing(val reconnect: Boolean, val now: Long) : Input
        /** The socket closed or failed, a send was refused, or a connect timed out. */
        data class Lost(val code: String, val now: Long, val coldAvailable: Boolean) : Input
        /** Worker heartbeat; [quiet] means nobody is speaking and nothing is pending. */
        data class Tick(val now: Long, val quiet: Boolean) : Input
        /** Hot standby check: [limitMs] is how long hot may last when cold standby is impossible. */
        data class HotCheck(val now: Long, val coldAvailable: Boolean, val limitMs: Long) : Input
    }

    sealed interface Effect {
        /** Drop the current socket, keep the audio route and foreground service, open a new connection. */
        data class Reconnect(val attempt: Int) : Effect
        /** Tell Live Talk the connection is being re-established. */
        data class Reconnecting(val attempt: Int) : Effect
        /** Close what is left and listen locally. */
        data class GoCold(val reason: String) : Effect
        /** End the session with [code]. */
        data class End(val code: String) : Effect
    }

    /** Socket-level failures worth retrying; everything else (auth, billing, rejection) ends at once. */
    val TRANSIENT = setOf("NETWORK_FAILED", "CONNECT_TIMEOUT", "PROVIDER_DISCONNECTED", "SESSION_EXPIRED")
    const val RETRY_BUDGET_MS = 60_000L
    /** How long a rotation waits for a quiet moment before switching anyway. */
    const val ROTATE_GRACE_MS = 5_000L
    const val STANDBY_LIMIT = "STANDBY_LIMIT"
    const val NETWORK_LOST = "network_lost"

    /** 1, 2, 4, 8, 16, 32 s. */
    fun backoffMs(attempt: Int): Long = 1_000L shl (attempt - 1).coerceIn(0, 5)

    fun initial(muted: Boolean): State = if(muted) State.Paused else State.Connecting(false)

    fun reduce(state: State, input: Input): Pair<State, List<Effect>> {
        if(state is State.Ended) return state to emptyList()
        return when(input) {
            is Input.Ready -> when(state) {
                is State.Connecting -> State.Connected() to emptyList()
                is State.Reconnecting -> State.Connected(state.hotSince) to emptyList()
                else -> same(state)
            }
            is Input.Hot -> withHot(state, input.now)
            Input.Active -> withHot(state, null)
            Input.Cold -> State.Cold to emptyList()
            Input.Wake -> if(state is State.Cold) State.Connecting(true) to emptyList() else same(state)
            Input.Mute -> State.Paused to emptyList()
            Input.Unmute -> if(state is State.Paused) State.Connecting(true) to emptyList() else same(state)
            is Input.ProviderClosing -> when(state) {
                is State.Connected -> if(input.reconnect) State.Rotating(input.now + ROTATE_GRACE_MS, state.hotSince) to emptyList() else same(state)
                else -> same(state)
            }
            is Input.Tick -> when(state) {
                is State.Rotating -> if(input.quiet || input.now >= state.deadline) rotate(input.now, state.hotSince) else same(state)
                is State.Retrying -> if(input.now >= state.retryAt)
                    State.Reconnecting(state.attempt, state.budgetEnd, state.hotSince) to listOf(Effect.Reconnect(state.attempt)) else same(state)
                else -> same(state)
            }
            is Input.HotCheck -> {
                val since = (state as? State.Connected)?.hotSince
                if(since != null && !input.coldAvailable && input.now - since >= input.limitMs) end(STANDBY_LIMIT) else same(state)
            }
            is Input.Lost -> lost(state, input)
        }
    }

    private fun lost(state: State, input: Input.Lost): Pair<State, List<Effect>> {
        val transient = input.code in TRANSIENT
        return when(state) {
            is State.Connecting -> if(state.established && transient) retry(1, input.now + RETRY_BUDGET_MS, null, input) else end(input.code)
            is State.Connected -> if(transient) retry(1, input.now + RETRY_BUDGET_MS, state.hotSince, input) else end(input.code)
            // The provider announced this close: replace it now, no backoff.
            is State.Rotating -> if(transient) rotate(input.now, state.hotSince) else end(input.code)
            is State.Reconnecting -> if(transient) retry(state.attempt + 1, state.budgetEnd, state.hotSince, input) else end(input.code)
            // Nothing is connected; a late report from a socket already dropped changes nothing.
            is State.Retrying, State.Cold, State.Paused, is State.Ended -> same(state)
        }
    }

    /** Hot standby begins ([since] = now, kept if already hot) or ends ([since] = null) in any state that carries it. */
    private fun withHot(state: State, since: Long?): Pair<State, List<Effect>> = when(state) {
        is State.Connected -> state.copy(hotSince = since?.let { state.hotSince ?: it }) to emptyList()
        is State.Rotating -> state.copy(hotSince = since?.let { state.hotSince ?: it }) to emptyList()
        is State.Retrying -> state.copy(hotSince = since?.let { state.hotSince ?: it }) to emptyList()
        is State.Reconnecting -> state.copy(hotSince = since?.let { state.hotSince ?: it }) to emptyList()
        else -> same(state)
    }

    private fun retry(attempt: Int, budgetEnd: Long, hotSince: Long?, input: Input.Lost): Pair<State, List<Effect>> {
        val at = input.now + backoffMs(attempt)
        if(at < budgetEnd) return State.Retrying(attempt, at, budgetEnd, hotSince) to listOf(Effect.Reconnecting(attempt))
        return if(input.coldAvailable) State.Cold to listOf(Effect.GoCold(NETWORK_LOST)) else end(input.code)
    }

    private fun rotate(now: Long, hotSince: Long?) = State.Reconnecting(0, now + RETRY_BUDGET_MS, hotSince) to listOf<Effect>(Effect.Reconnect(0))
    private fun end(code: String) = State.Ended(code) to listOf<Effect>(Effect.End(code))
    private fun same(state: State) = state to emptyList<Effect>()
}
