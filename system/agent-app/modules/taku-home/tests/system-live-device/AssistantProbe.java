package org.taku.wiu;

import android.app.KeyguardManager;
import android.content.Intent;
import android.os.Bundle;
import android.service.voice.*;
import android.speech.*;
import android.util.Log;

/** Platform-only probe: selected assistant starts a separately packaged microphone FGS, no Activity. */
public class AssistantProbe extends VoiceInteractionService {
  public static class Sessions extends VoiceInteractionSessionService {
    @Override public VoiceInteractionSession onNewSession(Bundle args) { return new Session(this); }
  }
  public static class Session extends VoiceInteractionSession {
    private final android.content.Context context;
    public Session(android.content.Context context) { super(context); this.context = context; }
    @Override public void onPrepareShow(Bundle args, int flags) { super.onPrepareShow(args, flags); setUiEnabled(false); }
    @Override public void onShow(Bundle args, int flags) {
      super.onShow(args, flags);
      int invocation = args == null ? -1 : args.getInt("invocation_type", -1);
      long hiddenAt = android.os.SystemClock.elapsedRealtime();
      hide();
      Log.i("TakuWiuProbe", "assistant-hidden invocation=" + invocation);
      // Production hides the session before asynchronous settings/thread/release admission.
      // Exercise that ordering after a conservative delay, with no visible assistant/activity.
      new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(() -> startAudio(invocation, hiddenAt), 3000);
    }
    private void startAudio(int invocation, long hiddenAt) {
      boolean locked = context.getSystemService(KeyguardManager.class).isKeyguardLocked();
      try {
        context.startForegroundService(new Intent().setClassName("org.taku.wiu.engine", "org.taku.wiu.EngineProbe")
          .putExtra("locked", locked).putExtra("invocation", invocation));
        Log.i("TakuWiuProbe", "assistant-start locked=" + locked + " invocation="
          + invocation + " afterHideMs=" + (android.os.SystemClock.elapsedRealtime() - hiddenAt));
      } catch (Exception error) { Log.e("TakuWiuProbe", "assistant-start-refused locked=" + locked, error); }
    }
  }
  public static class Recognition extends RecognitionService {
    @Override protected void onStartListening(Intent i, Callback c) { try { c.error(SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED); } catch (Exception ignored) {} }
    @Override protected void onStopListening(Callback c) {}
    @Override protected void onCancel(Callback c) {}
  }
}
