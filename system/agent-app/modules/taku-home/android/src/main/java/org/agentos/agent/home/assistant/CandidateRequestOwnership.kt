package org.agentos.agent.home.assistant

internal fun AssistantState.ownsRequest(generation: Long, thread: String? = threadId): Boolean =
  requestGeneration == generation && threadId == thread

internal val AssistantState.candidatePresentationIdentity: String?
  get() = options?.takeIf { optionsVisible }?.let {
    "$requestGeneration/$threadId/${it.sourceIdentity}"
  }

internal fun AssistantState.withPublishedTurn(next: TurnView?): AssistantState {
  val settled = next != null && !next.active
  val nextOptions = next?.options
  val changedOptions = next != null && nextOptions?.sourceIdentity != options?.sourceIdentity
  val inputFinished = entry == EntryMode.None || (entry == EntryMode.Voice && voiceEntrySubmitted)
  val reveal = settled && nextOptions != null && (changedOptions || turn?.active == true) &&
    inputFinished && !voiceContinuous && !abandoned
  return copy(
    optionsItemId = if (changedOptions) nextOptions?.items?.firstOrNull()?.id else optionsItemId,
    optionsDismissed = if (changedOptions) false else optionsDismissed,
    optionShare = if (changedOptions) null else optionShare,
    entry = if (reveal) EntryMode.None else entry,
    voiceEntrySubmitted = voiceEntrySubmitted && !reveal,
    island = if (reveal) IslandMode.Expanded else island,
    turn = next ?: turn,
    pending = if (next?.userText != null || settled) null else pending,
    task = if (settled && (task == "queued" || task == "running")) "completed" else task,
  )
}

/** Keep the Island available until the focused overlay actually renders this result. */
internal fun candidateOwnsResultPresentation(state: AssistantState, overlayIdentity: String?): Boolean =
  overlayIdentity != null && overlayIdentity == state.candidatePresentationIdentity

/** Back is consumed while the picker or journal registration is in progress. */
internal fun candidateBack(session: AssistantSession) {
  val state = session.state.value
  val share = state.share
  if (share?.busy == true) return
  if (share != null) session.cancelOptionShare(share.options.replyId)
  else if (state.optionsVisible) state.options?.let { session.dismissOptions(it.replyId) }
}

internal fun AssistantState.failCandidateShare(id: String, message: String): AssistantState {
  val current = share?.takeIf { it.id == id } ?: return this
  return copy(optionShare = current.copy(busy = false, pollPickerId = null, error = message))
}
