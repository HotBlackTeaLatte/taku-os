package org.agentos.agent.home.assistant

import org.junit.Assert.*
import org.junit.Test

class CandidateRequestOwnershipTest {
  private fun restaurantTurn(): TurnView {
    val options = ReplyOptions("reply-options", "options", "turn", 1L, "a".repeat(64), "Restaurants", "",
      listOf(ReplyOption("option-2", "Observed restaurant", "", "")))
    return TurnView(turnId = "turn", userText = null, active = false, failed = false, headline = null,
      reply = null, steps = emptyList(), suggestions = emptyList(), options = options)
  }

  @Test fun newInvocationDoesNotCarryOldOptionsOrTheirSelection() {
    val turn = restaurantTurn()
    val state = AssistantState(threadId = "thread", turn = turn,
      island = IslandMode.Expanded, optionsItemId = "option-2")
    assertTrue(state.optionsVisible)
    assertEquals("reply-options", state.optionsFor("reply-options").replyId)
    assertFalse("The Island survives a missing overlay acknowledgement", candidateOwnsResultPresentation(state, null))
    val visible = state.candidatePresentationIdentity
    assertNotNull(visible)
    assertTrue(candidateOwnsResultPresentation(state, visible))
    assertFalse(candidateOwnsResultPresentation(state.copy(requestGeneration = 1), visible))
    assertFalse(candidateOwnsResultPresentation(state.copy(island = IslandMode.Hidden), visible))
    assertFalse(candidateOwnsResultPresentation(state.copy(sending = true), visible))
    val fresh = state.copy(requestGeneration = state.requestGeneration + 1, turn = null, optionsItemId = null)
    assertNull(fresh.options); assertNull(fresh.optionsItemId); assertFalse(fresh.optionsVisible)
    try { fresh.optionsFor("reply-options"); fail("Old options remained actionable") }
    catch (expected: AssistantException) { assertEquals("REQUEST_EXPIRED", expected.code) }
  }

  @Test fun candidateArrivalPreservesActiveInputAndKeepsTheResultForWhenItCloses() {
    val turn = restaurantTurn()
    for (mode in listOf(EntryMode.Voice, EntryMode.Text)) {
      val editing = AssistantState(entry = mode, island = IslandMode.Expanded,
        threadId = "thread", draft = "menu", draftAttachmentNames = listOf("menu.jpg"))
      val deferred = editing.withPublishedTurn(turn)
      assertEquals(mode, deferred.entry)
      assertEquals(editing.draft, deferred.draft)
      assertEquals(editing.draftAttachmentNames, deferred.draftAttachmentNames)
      assertEquals(turn.options, deferred.options)
      assertNull(deferred.candidatePresentationIdentity)
      assertNotNull(deferred.copy(entry = EntryMode.None).candidatePresentationIdentity)
    }
  }

  @Test fun settledCandidateCanReplaceTheVoiceSurfaceOfAnAlreadySubmittedRequest() {
    val turn = restaurantTurn()
    val waiting = AssistantState(entry = EntryMode.Voice, voiceEntrySubmitted = true,
      island = IslandMode.Expanded, threadId = "thread", task = "running")
    val streaming = waiting.withPublishedTurn(turn.copy(active = true))
    assertEquals(EntryMode.Voice, streaming.entry)
    val ready = streaming.withPublishedTurn(turn)
    assertEquals(EntryMode.None, ready.entry)
    assertFalse(ready.voiceEntrySubmitted)
    assertNotNull(ready.candidatePresentationIdentity)
  }

  @Test fun aLateRetryOnlyClearsItsOwnBusyState() {
    val old = AssistantState(sending = true, pollRetryOperation = "old")
    val changed = old.copy(requestGeneration = 1, threadId = "different")
    assertFalse(changed.finishPollRetry("old").sending)
    assertNull(changed.finishPollRetry("old").pollRetryOperation)
    val newer = changed.copy(pollRetryOperation = "newer")
    assertEquals(newer, newer.finishPollRetry("old"))
    val ordinarySend = changed.copy(pollRetryOperation = null)
    assertEquals(ordinarySend, ordinarySend.finishPollRetry("old"))
  }
}
