package app.buddy.assistant;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.media.ToneGenerator;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.widget.Toast;

import java.util.ArrayList;

/**
 * Foreground microphone service for fixed "Hey Buddy" wake-word detection + Owner Voice Lock.
 * Verifies the speaker's local MFCC voiceprint BEFORE waking AssistActivity.
 */
public class HeyBuddyWakeService extends Service {
    private static final String CHANNEL_ID = "hey_buddy_wake";
    private static final int NOTIF_ID = 4208;
    private static final String ACTION_STOP = "app.buddy.assistant.HEY_BUDDY_STOP";
    private static final float SPEECH_RMS = 0.045f;

    private final Handler main = new Handler(Looper.getMainLooper());
    private PowerManager.WakeLock wakeLock;
    private Thread worker;
    private SpeechRecognizer recognizer;
    private volatile boolean running;

    static boolean hasMic(Context c) {
        return c.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    static void start(Context c) {
        Intent i = new Intent(c, HeyBuddyWakeService.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) c.startForegroundService(i);
        else c.startService(i);
    }

    static void stop(Context c) {
        try { c.stopService(new Intent(c, HeyBuddyWakeService.class)); } catch (Throwable ignored) {}
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            WakeVoiceprint.setEnabled(this, false);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!hasMic(this)) {
            WakeVoiceprint.addLog(this, "Mic permission required");
            stopSelf();
            return START_NOT_STICKY;
        }
        startFg();
        if (WakeVoiceprint.isScreenOff(this)) acquireWakeLock();
        if (!running) {
            running = true;
            WakeVoiceprint.addLog(this, "LISTENING · Say 'Hey Buddy'");
            worker = new Thread(this::listenLoop, "HeyBuddyWake");
            worker.start();
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        if (worker != null) { worker.interrupt(); worker = null; }
        main.post(this::destroyRecognizer);
        releaseWakeLock();
        super.onDestroy();
    }

    private void startFg() {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Hey Buddy Wake Word", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Intent stopI = new Intent(this, HeyBuddyWakeService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 3, stopI, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        boolean enrolled = WakeVoiceprint.loadProfile(this) != null;
        Notification n = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("Listening: 'Hey Buddy'")
                .setContentText(enrolled ? "Owner Voice Lock ON" : "Enroll voice in Hey Buddy Voice")
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(null, "Stop", stopPi).build())
                .build();
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIF_ID, n);
            }
        } catch (Throwable ignored) {
            stopSelf();
        }
    }

    private void acquireWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) return;
        try {
            PowerManager pm = getSystemService(PowerManager.class);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Buddy:HeyBuddyWake");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire(4 * 60 * 60 * 1000L);
            }
        } catch (Throwable ignored) {}
    }

    private void releaseWakeLock() {
        try { if (wakeLock != null && wakeLock.isHeld()) wakeLock.release(); } catch (Throwable ignored) {}
        wakeLock = null;
    }

    @SuppressLint("MissingPermission")
    private void listenLoop() {
        int sr = WakeVoiceprint.SAMPLE_RATE;
        int chunk = 1600;
        int minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minBuf <= 0) { stopSelf(); return; }

        while (running && !Thread.currentThread().isInterrupted()) {
            if (!WakeVoiceprint.isEnabled(this)) {
                sleepQuiet(400);
                continue;
            }
            AudioRecord rec = null;
            try {
                rec = new AudioRecord(
                        MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        sr,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        Math.max(minBuf * 2, 8192)
                );
                if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                    sleepQuiet(1200);
                    continue;
                }
                rec.startRecording();
                short[] buf = new short[chunk];
                short[] captured = new short[sr * 2];
                int capLen = 0;
                boolean triggered = false;
                while (running && WakeVoiceprint.isEnabled(this)) {
                    int n = rec.read(buf, 0, chunk);
                    if (n <= 0) break;
                    float rms = rms(buf, n);
                    if (!triggered && rms > SPEECH_RMS) triggered = true;
                    if (triggered) {
                        int copy = Math.min(n, captured.length - capLen);
                        System.arraycopy(buf, 0, captured, capLen, copy);
                        capLen += copy;
                        if (capLen >= captured.length) break;
                    }
                }
                if (triggered && capLen > sr / 2) {
                    short[] pcm = java.util.Arrays.copyOf(captured, capLen);
                    float[] owner = WakeVoiceprint.loadProfile(this);
                    if (owner != null) {
                        WakeVoiceprint.VerifyResult res = WakeVoiceprint.verify(pcm, owner, WakeVoiceprint.getStrictness(this));
                        int pct = Math.max(0, Math.min(100, Math.round(res.score * 100f)));
                        if (!res.matched) {
                            WakeVoiceprint.addLog(this, "DENIED (" + pct + "%) · Voice mismatch");
                            if (WakeVoiceprint.isDenyAlert(this)) {
                                main.post(() -> {
                                    try {
                                        ToneGenerator tg = new ToneGenerator(AudioManager.STREAM_NOTIFICATION, 65);
                                        tg.startTone(ToneGenerator.TONE_SUP_ERROR, 180);
                                        main.postDelayed(tg::release, 300);
                                    } catch (Throwable ignored) {}
                                    Toast.makeText(getApplicationContext(), "Voice match nahi hui — command denied", Toast.LENGTH_SHORT).show();
                                });
                            }
                            sleepQuiet(500);
                            continue;
                        }
                        WakeVoiceprint.addLog(this, "VERIFIED (" + pct + "%) · Checking 'Hey Buddy'");
                    }
                    checkPhrase();
                    sleepQuiet(1800);
                } else {
                    sleepQuiet(120);
                }
            } catch (Throwable ignored) {
                sleepQuiet(1000);
            } finally {
                if (rec != null) {
                    try { rec.stop(); } catch (Throwable ignored) {}
                    try { rec.release(); } catch (Throwable ignored) {}
                }
            }
        }
    }

    private void checkPhrase() {
        main.post(() -> {
            if (!running || !SpeechRecognizer.isRecognitionAvailable(this)) return;
            destroyRecognizer();
            recognizer = SpeechRecognizer.createSpeechRecognizer(this);
            recognizer.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle b) {}
                @Override public void onBeginningOfSpeech() {}
                @Override public void onRmsChanged(float v) {}
                @Override public void onBufferReceived(byte[] b) {}
                @Override public void onEndOfSpeech() {}
                @Override public void onError(int e) { destroyRecognizer(); }
                @Override public void onPartialResults(Bundle b) {}
                @Override public void onEvent(int t, Bundle b) {}
                @Override public void onResults(Bundle results) {
                    ArrayList<String> list = results == null ? null : results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    if (list != null) {
                        for (String s : list) {
                            if (WakeVoiceprint.matchesHeyBuddy(s)) {
                                WakeVoiceprint.addLog(HeyBuddyWakeService.this, "WAKE · 'Hey Buddy' heard");
                                try {
                                    Intent wake = new Intent(HeyBuddyWakeService.this, AssistActivity.class);
                                    wake.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                    startActivity(wake);
                                } catch (Throwable ignored) {}
                                break;
                            }
                        }
                    }
                    destroyRecognizer();
                }
            });
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN");
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
            try { recognizer.startListening(intent); } catch (Throwable ignored) { destroyRecognizer(); }
        });
    }

    private void destroyRecognizer() {
        if (recognizer != null) {
            try { recognizer.cancel(); } catch (Throwable ignored) {}
            try { recognizer.destroy(); } catch (Throwable ignored) {}
            recognizer = null;
        }
    }

    private static float rms(short[] buf, int len) {
        double sum = 0;
        for (int i = 0; i < len; i++) {
            double v = buf[i] / 32768.0;
            sum += v * v;
        }
        return (float) Math.sqrt(sum / Math.max(1, len));
    }

    private static void sleepQuiet(long ms) {
        try { Thread.sleep(ms); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }
}
