package org.agentos.agent.home.tests

import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import org.agentos.agent.home.assistant.*
import org.agentos.agent.home.menuscan.*
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Replays a transcription at the Audio Engine boundary; real OCR, session, gateway and model. */
class MenuRecoveryProbe : Instrumentation() {
  private var mode = "busy-edit"
  private lateinit var folder: File
  private val report = JSONObject().put("passed", false).put("microphoneRecorded", false)
  private val utterance = "PR58 menu test. What is the price of Tomato Soup? Reply with the price only. Do not build an app or use tools."
  override fun onCreate(args: Bundle?) { super.onCreate(args); mode=args?.getString("mode") ?: mode; start() }
  private fun onMain(block: () -> Unit) {
    var failure: Throwable? = null
    runOnMainSync { try { block() } catch (error: Throwable) { failure = error } }
    failure?.let { throw it }
  }
  private fun api(method: String, arg: JSONObject = JSONObject(), authority: String = "org.agentos.assistant.agent-gateway"): JSONObject {
    val result=JSONObject(targetContext.contentResolver.call(Uri.parse("content://$authority"),method,arg.toString(),null)!!.getString("result")!!)
    check(result.optBoolean("ok")) { "$method: $result" }; return result.getJSONObject("result")
  }
  private fun stage(value: String) { report.put("stage",value); File(folder,"$mode.json").writeText(report.toString(2)) }
  private fun await(ms: Long=10000, condition:()->Boolean) {
    val deadline=SystemClock.uptimeMillis()+ms
    while(!condition()) { check(SystemClock.uptimeMillis()<deadline) { "timeout at ${report.optString("stage")}" }; SystemClock.sleep(80) }
  }
  private fun screenshot(name: String) {
    SystemClock.sleep(350)
    uiAutomation.takeScreenshot()?.let { bitmap -> File(folder,"$mode-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) };bitmap.recycle() }
  }
  private class Replay(override val state:MutableStateFlow<VoiceState>):VoiceInput {
    private var id=100L
    override fun start(target:VoiceTarget) { state.value=VoiceState(operationId=++id,target=target,phase=VoicePhase.Capturing,levels=listOf(.4f)) }
    override fun finish() { if(state.value.phase==VoicePhase.Capturing) state.value=state.value.copy(phase=VoicePhase.Finalizing) }
    override fun cancel() { state.value=VoiceState() }
    fun complete(text:String) { state.value=state.value.copy(phase=VoicePhase.Closed,outcome=VoiceOutcome.Success(text)) }
  }
  private fun showMenu(): MenuCapture.Review {
    val bitmap=Bitmap.createBitmap(1200,1600,Bitmap.Config.ARGB_8888)
    val canvas=Canvas(bitmap);canvas.drawColor(Color.WHITE)
    val paint=Paint(Paint.ANTI_ALIAS_FLAG).apply { color=Color.BLACK;textSize=56f }
    canvas.drawText("PR58 TEST MENU",90f,180f,paint)
    listOf("Tomato Soup       $8.00","Garden Salad      $12.00","Grilled Salmon    $24.00").forEachIndexed { i,s -> canvas.drawText(s,90f,400f+i*220f,paint) }
    val photo=File(targetContext.cacheDir,"pr58-$mode-menu.jpg")
    photo.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG,95,it) }
    val scan=MenuRecognition.read(bitmap) ?: error("OCR did not recognise the test menu")
    bitmap.recycle(); report.put("ocr",scan.toJson())
    val id=MenuCapture.begin(targetContext) ?: error("Menu scan disabled")
    val review=MenuCapture.Review(id,photo,scan,SystemClock.elapsedRealtime())
    check(MenuCapture.complete(review))
    onMain { targetContext.startActivity(Intent().setClassName(targetContext,"org.agentos.agent.home.menuscan.MenuReviewActivity")
      .setData(Uri.parse("taku-menu-review://capture/$id")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    await { MenuCapture.currentReview()?.id==id }; SystemClock.sleep(500);screenshot("menu")
    return review
  }
  override fun onStart() {
    folder=File(targetContext.filesDir,"pr58-menu-acceptance").apply { mkdirs() }
    report.put("mode",mode).put("realGateway",true).put("transcriptionReplayed",true)
    val session=AssistantSession.get(targetContext)
    val original=session.voice
    val threads=mutableListOf<String>()
    var menu:MenuCapture.Review?=null
    var originalEnabled=true
    try {
      check(!session.state.value.working) { "Existing Home session is busy" }
      originalEnabled=MenuCapture.status(targetContext).getBoolean("enabled")
      if(!originalEnabled) check(MenuCapture.setEnabled(targetContext,true)!=null)
      stage("prepare")
      onMain { targetContext.startActivity(Intent().setClassName(targetContext,"org.agentos.agent.home.HomeActivity").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
      SystemClock.sleep(1000)
      val thread=api("composer/createThread").getJSONObject("thread").getString("id");threads+=thread
      api("composer/options/write",JSONObject().put("threadId",thread).put("options",JSONObject().put("model","gpt-6.1-sol").put("effort","low")))
      @Suppress("UNCHECKED_CAST")
      val source=EngineVoiceInput::class.java.getDeclaredField("flow").apply { isAccessible=true }.get(original) as MutableStateFlow<VoiceState>
      val replay=Replay(source)
      onMain { session.reset();session.resume(thread);session.voice=replay }
      menu=showMenu()
      onMain { session.send("PR58 control test. Run the terminal command sleep 8, then reply DONE only. Do nothing else.") }
      stage("waiting-for-real-active-turn")
      await(45000) { session.state.value.turn?.active==true }
      report.put("controlThread",thread)
      val gesture=UUID.randomUUID().toString()
      onMain { check(session.prepareHold(gesture,"system",SystemClock.uptimeMillis()));check(session.hasMenuForHold(gesture));session.activateHold(gesture) }
      await { replay.state.value.ready }
      onMain { session.releaseHold();replay.finish();replay.complete(utterance) }
      stage("busy-rejection")
      await { session.state.value.error=="BUSY" }
      check(session.state.value.failedText==utterance) { "transcription lost after BUSY: ${session.toJson()}" }
      report.put("busyState",session.toJson());screenshot("busy")
      if(mode=="busy-edit") {
        stage("edit")
        onMain { targetContext.startActivity(Intent().setClassName(targetContext,"org.agentos.agent.home.assistant.AssistantOverlayActivity").putExtra("mode","text").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        await { session.state.value.entry==EntryMode.Text };SystemClock.sleep(1200);screenshot("edit")
        report.put("editState",session.toJson())
        check(session.state.value.draft==utterance) { "Edit did not restore the spoken request; draft=${session.state.value.draft}" }
      } else {
        stage("waiting-for-control-to-finish")
        await(100000) { !session.state.value.working }
        if(mode=="photo-missing") { check(menu.photo.delete());report.put("photoRemovedForFailureTest",true) }
        stage("retry")
        api("assistant/retry",authority="org.agentos.agent.home-assistant")
        if(mode=="photo-missing") {
          await(20000) { session.state.value.error=="ATTACHMENT_UNAVAILABLE" }
          check(session.state.value.failedText==utterance) { "transcription lost with photo" }
          screenshot("missing")
          onMain { targetContext.startActivity(Intent().setClassName(targetContext,"org.agentos.agent.home.assistant.AssistantOverlayActivity").putExtra("mode","text").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
          await { session.state.value.entry==EntryMode.Text };SystemClock.sleep(1200);screenshot("edit")
          report.put("editState",session.toJson())
          check(session.state.value.draft==utterance) { "Edit did not restore the request after photo loss" }
        } else {
          await(45000) { session.state.value.threadId!=thread && !session.state.value.sending }
          val menuThread=session.state.value.threadId ?: error("No menu thread");threads+=menuThread
          report.put("menuThread",menuThread)
          stage("menu-delivered")
          await(90000) { val s=session.state.value; s.turn?.reply!=null && !s.working }
          report.put("menuResult",session.toJson());screenshot("reply")
          check(session.state.value.turn!!.reply!!.contains("8")) { "Reply did not answer the test menu price" }
          check(session.state.value.threadId!=thread)
        }
      }
      report.put("passed",true);stage("complete")
    } catch(e:Throwable) {
      report.put("failure",e.toString());report.put("state",session.toJson());screenshot("failure");stage("failed")
    } finally {
      onMain { if(session.state.value.working) runCatching { session.stop() };session.cancelVoice();session.voice=original }
      threads.forEach { t -> runCatching { api("composer/options/write",JSONObject().put("threadId",t).put("options",JSONObject().put("model",JSONObject.NULL).put("effort",JSONObject.NULL))) } }
      MenuCapture.setEnabled(targetContext,originalEnabled)
      File(folder,"$mode.json").writeText(report.toString(2))
      finish(if(report.optBoolean("passed")) -1 else 0,Bundle().apply { putString("report",report.toString()) })
    }
  }
}
