package org.agentos.agent.home

import android.graphics.RectF
import kotlinx.coroutines.runBlocking
import org.agentos.agent.home.assistant.GatewayException
import org.agentos.agent.home.assistant.HomeComposer
import org.agentos.agent.home.menuscan.MenuLine
import org.agentos.agent.home.menuscan.MenuScan
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MenuSubmissionTest {
  private val scan = JSONObject("""{"menuText":"Pastrami 12","dishes":[{"name":"Pastrami","printedPrice":"12","bounds":[0,0,1,1]}]}""")

  @Test fun menuScanSerializesPhotoBoundsAndLimitsTextAndDishes() {
    val bounds = RectF().apply { left = .125f; top = .25f; right = .75f; bottom = .875f }
    val rows = (1..41).map { MenuLine("Dish $it", "$it", bounds) }
    val menuText = "x".repeat(3_500)
    val json = MenuScan(rows, menuText + "overflow", emptyList()).toJson()
    val dishes = json.getJSONArray("dishes")
    assertEquals(menuText, json.getString("menuText"))
    assertEquals(40, dishes.length())
    assertEquals("Dish 40", dishes.getJSONObject(39).getString("name"))
    assertEquals("40", dishes.getJSONObject(39).getString("printedPrice"))
    val encoded = dishes.getJSONObject(0).getJSONArray("bounds")
    assertEquals(listOf(.125, .25, .75, .875), (0 until encoded.length()).map(encoded::getDouble))
  }

  @Test fun gatewaySubmitSelectsTheScannedPhotoWithoutEmbeddingItsDataInTheRequestText() = runBlocking {
    val composer = MenuComposer()
    val spoken = "WHAT DOES THIS COST?"
    val draft = composer.prepare(HomeComposer.MenuSubmission(spoken, File("menu.jpg"), scan))
    val request = HomeComposer.Request.new(draft, null)
    val wire = request.submission()
    assertEquals(spoken, request.text)
    assertEquals("sendMessage", wire.getString("action"))
    assertEquals(draft.attachments.single().id, wire.getJSONArray("attachmentIds").getString(0))
    assertFalse(wire.has("text"))
    assertFalse(wire.toString().contains("Pastrami"))
    assertEquals(scan, composer.scans.single())
  }

  @Test fun missingOriginalPhotoCannotBeRetriedButAnInterruptedDeliveryCan() {
    val submission = HomeComposer.MenuSubmission("Build an app", File("menu.jpg"), scan)
    assertFalse(submission.canRetryAfter("ATTACHMENT_UNAVAILABLE"))
    assertTrue(submission.canRetryAfter("GATEWAY_UNAVAILABLE"))
  }

  @Test fun eachMenuVoiceSendStagesOnlyItsPhotoAndTextInANewThread() = runBlocking {
    val composer = MenuComposer()
    val sourcePhoto = File("current-menu.jpg")
    val first = composer.prepare(HomeComposer.MenuSubmission("BUILD MY APP", sourcePhoto, scan))
    val second = composer.prepare(HomeComposer.MenuSubmission("How much is lunch?", sourcePhoto, scan))
    assertEquals("thread-1", first.threadId)
    assertEquals("thread-2", second.threadId)
    assertEquals("BUILD MY APP", first.text)
    assertEquals("How much is lunch?", second.text)
    assertEquals(listOf(sourcePhoto, sourcePhoto), composer.photos)
    assertEquals(listOf(scan, scan), composer.scans)
    assertEquals(listOf("image-thread-1"), first.attachments.map { it.id })
    assertEquals(listOf("image-thread-2"), second.attachments.map { it.id })
  }

  @Test fun retryReusesTheNewThreadAndDoesNotAttachThePhotoTwiceAfterALostReply() = runBlocking {
    val composer = MenuComposer().apply { loseNextAttachmentReply = true }
    val submission = HomeComposer.MenuSubmission("utterance with menu context", File("menu.jpg"), scan)
    assertThrows(GatewayException::class.java) { runBlocking { composer.prepare(submission) } }
    val recovered = composer.prepare(submission)
    assertEquals("thread-1", recovered.threadId)
    assertEquals(listOf("image-thread-1"), recovered.attachments.map { it.id })
    assertEquals(1, composer.photos.size)
    assertEquals(1, composer.handoffIds.distinct().size)
  }

  private class MenuComposer {
    private var creations = 0
    private val drafts = mutableMapOf<String, HomeComposer.Draft>()
    val photos = mutableListOf<File>()
    val scans = mutableListOf<JSONObject>()
    val handoffIds = mutableListOf<String>()
    var loseNextAttachmentReply = false

    suspend fun prepare(submission: HomeComposer.MenuSubmission): HomeComposer.Draft = submission.prepare(
      create = { "thread-${++creations}" },
      handoff = { thread, id, text ->
        handoffIds += id
        drafts.getOrPut(thread) { HomeComposer.Draft(thread, "text", text, emptyList(), null) }
      },
      attach = { draft, photo, scan ->
        scans += scan
        photos += photo
        val attached = draft.copy(revision = "photo", attachments = listOf(
          HomeComposer.Attachment("image-${draft.threadId}", HomeComposer.MENU_PHOTO_NAME),
        ))
        drafts[draft.threadId] = attached
        if (loseNextAttachmentReply) {
          loseNextAttachmentReply = false
          throw GatewayException("GATEWAY_UNAVAILABLE", "Lost reply")
        }
        attached
      },
    )
  }
}
