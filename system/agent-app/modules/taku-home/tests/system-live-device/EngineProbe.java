package org.taku.wiu;

import android.app.*;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.*;
import android.os.IBinder;
import android.util.Log;

/** Real microphone access only; never changes appops, grants privileges or simulates PCM. */
public class EngineProbe extends Service {
  @Override public IBinder onBind(Intent intent) { return null; }
  @Override public int onStartCommand(Intent intent, int flags, int startId) {
    boolean locked = intent != null && intent.getBooleanExtra("locked", false);
    try {
      getSystemService(NotificationManager.class).createNotificationChannel(new NotificationChannel("probe", "Microphone test", NotificationManager.IMPORTANCE_LOW));
      startForeground(1, new Notification.Builder(this, "probe").setSmallIcon(android.R.drawable.ic_btn_speak_now)
        .setContentTitle("Taku microphone permission test").build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
      new Thread(() -> record(locked), "wiu-probe").start();
    } catch (Exception error) { Log.e("TakuWiuProbe", "fgs-refused locked=" + locked, error); stopSelf(); }
    return START_NOT_STICKY;
  }
  private void record(boolean locked) {
    AudioRecord record = null;
    try {
      record = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000,
        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        Math.max(8192, AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)));
      record.startRecording();
      short[] pcm = new short[1600]; int count = 0, peak = 0;
      for (int i = 0; i < 20; i++) {
        int n = record.read(pcm, 0, pcm.length);
        if (n <= 0) throw new IllegalStateException("AudioRecord read=" + n);
        count += n;
        for (int j = 0; j < n; j++) peak = Math.max(peak, Math.abs((int) pcm[j]));
      }
      var config = record.getActiveRecordingConfiguration();
      Log.i("TakuWiuProbe", "recorded locked=" + locked + " uid=" + android.os.Process.myUid()
        + " state=" + record.getRecordingState() + " samples=" + count + " peak=" + peak
        + " config=" + (config != null) + " silenced=" + (config == null || config.isClientSilenced()));
    } catch (Exception error) { Log.e("TakuWiuProbe", "recording-refused locked=" + locked, error); }
    finally { if (record != null) { try { record.stop(); } catch (Exception ignored) {} record.release(); } stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); }
  }
}
