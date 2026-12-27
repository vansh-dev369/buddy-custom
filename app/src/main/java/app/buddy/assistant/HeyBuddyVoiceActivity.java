package app.buddy.assistant;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;

/**
 * Self-contained dark AMOLED Activity for:
 * - Fixed "Hey Buddy" Wake Word toggle (Screen-OFF mic service)
 * - 3-sample Owner Voice Lock enrollment (0 MB local voiceprint)
 * - Strictness & Deny Alert settings
 * - Quick shortcuts for Hugging Face Router & Google Antigravity sign-in
 */
public class HeyBuddyVoiceActivity extends Activity {
    private static final int REQ_MIC = 5101;
    private final List<float[]> samples = new ArrayList<>();
    private TextView enrollStatus, logView;
    private Switch enableSwitch;
    private boolean recording;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Color.BLACK);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(24), dp(18), dp(28));
        scroll.addView(root);

        TextView title = label("Hey Buddy · Voice & Auth", 22, Color.WHITE, true);
        root.addView(title);
        root.addView(space(6));
        root.addView(label("Fixed 'Hey Buddy' wake word, Owner Voice Lock & Hugging Face shortcut.", 13, 0xFF9AA3B5, false));
        root.addView(space(16));

        // 1. Wake Word Switch Card
        LinearLayout wakeCard = card();
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        TextView wakeLabel = label("Enable 'Hey Buddy' Listener", 16, Color.WHITE, true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(wakeLabel, lp);
        enableSwitch = new Switch(this);
        enableSwitch.setChecked(WakeVoiceprint.isEnabled(this));
        enableSwitch.setOnCheckedChangeListener((btn, checked) -> {
            if (checked) {
                if (!HeyBuddyWakeService.hasMic(this)) {
                    btn.setChecked(false);
                    requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                    return;
                }
                WakeVoiceprint.setEnabled(this, true);
                HeyBuddyWakeService.start(this);
            } else {
                WakeVoiceprint.setEnabled(this, false);
                HeyBuddyWakeService.stop(this);
            }
            refreshLog();
        });
        row.addView(enableSwitch);
        wakeCard.addView(row);

        wakeCard.addView(space(8));
        Switch screenOff = new Switch(this);
        screenOff.setText("Screen OFF par bhi sunein");
        screenOff.setTextColor(0xFFD5DCE8);
        screenOff.setChecked(WakeVoiceprint.isScreenOff(this));
        screenOff.setOnCheckedChangeListener((b, v) -> WakeVoiceprint.setScreenOff(this, v));
        wakeCard.addView(screenOff);

        Switch denyAlert = new Switch(this);
        denyAlert.setText("Non-owner voice par Reject + Alert");
        denyAlert.setTextColor(0xFFD5DCE8);
        denyAlert.setChecked(WakeVoiceprint.isDenyAlert(this));
        denyAlert.setOnCheckedChangeListener((b, v) -> WakeVoiceprint.setDenyAlert(this, v));
        wakeCard.addView(denyAlert);
        root.addView(wakeCard);
        root.addView(space(14));

        // 2. Owner Voice Enrollment Card
        LinearLayout voiceCard = card();
        voiceCard.addView(label("Owner Voice Lock (0 MB Local)", 16, Color.WHITE, true));
        voiceCard.addView(space(6));
        enrollStatus = label(statusText(), 13, 0xFF67E8F9, false);
        voiceCard.addView(enrollStatus);
        voiceCard.addView(space(10));

        Button recBtn = pillButton("Record Sample (1/3)", 0xFF22D3EE, 0xFF041318);
        recBtn.setOnClickListener(v -> recordSample(recBtn));
        voiceCard.addView(recBtn);
        voiceCard.addView(space(8));

        Button clearBtn = pillButton("Clear Voiceprint", 0xFF1F2430, Color.WHITE);
        clearBtn.setOnClickListener(v -> {
            samples.clear();
            WakeVoiceprint.clearProfile(this);
            enrollStatus.setText(statusText());
            recBtn.setText("Record Sample (1/3)");
            refreshLog();
        });
        voiceCard.addView(clearBtn);
        root.addView(voiceCard);
        root.addView(space(14));

        // 3. Quick Auth Shortcuts Card (Hugging Face + Google Antigravity)
        LinearLayout authCard = card();
        authCard.addView(label("Quick AI Auth Shortcuts", 16, Color.WHITE, true));
        authCard.addView(space(6));
        authCard.addView(label("Hugging Face Router preset (https://router.huggingface.co/v1) Add Connection mein add kar diya gaya hai!", 12, 0xFF9AA3B5, false));
        authCard.addView(space(10));

        Button hfConnBtn = pillButton("Open Add Connection (Hugging Face / OpenRouter)", 0xFF164E63, 0xFF67E8F9);
        hfConnBtn.setOnClickListener(v -> {
            try { startActivity(new Intent(this, AddConnectionActivity.class)); }
            catch (Throwable t) { Toast.makeText(this, "Open Settings -> Connections", Toast.LENGTH_SHORT).show(); }
        });
        authCard.addView(hfConnBtn);
        authCard.addView(space(8));

        Button hfTokenBtn = pillButton("Get Hugging Face Token (Browser)", 0xFF1F2430, Color.WHITE);
        hfTokenBtn.setOnClickListener(v -> {
            try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse("https://huggingface.co/settings/tokens"))); }
            catch (Throwable ignored) {}
        });
        authCard.addView(hfTokenBtn);
        authCard.addView(space(8));

        Button googleBtn = pillButton("Google Auth (Antigravity Free Setup)", 0xFF1F2430, Color.WHITE);
        googleBtn.setOnClickListener(v -> {
            try { startActivity(new Intent(this, SetupActivity.class)); }
            catch (Throwable t) { Toast.makeText(this, "Open Setup -> Pick Antigravity -> Sign in with Google", Toast.LENGTH_SHORT).show(); }
        });
        authCard.addView(googleBtn);
        root.addView(authCard);
        root.addView(space(14));

        // 4. Activity Log Card
        LinearLayout logCard = card();
        logCard.addView(label("Voice Activity Log", 15, Color.WHITE, true));
        logCard.addView(space(6));
        logView = label("", 12, 0xFF9AA3B5, false);
        logCard.addView(logView);
        root.addView(logCard);
        refreshLog();

        setContentView(scroll);
    }

    private String statusText() {
        return WakeVoiceprint.loadProfile(this) != null
                ? "Owner voice enrolled ✓ (" + WakeVoiceprint.getSampleCount(this) + " samples)"
                : "3 baar 'Hey Buddy' bolkar apni voice save karein.";
    }

    @SuppressLint("MissingPermission")
    private void recordSample(Button btn) {
        if (recording) return;
        if (!HeyBuddyWakeService.hasMic(this)) {
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            return;
        }
        recording = true;
        btn.setText("Recording (2.4s)...");
        enrollStatus.setText("Boliye: 'Hey Buddy'...");
        boolean wasOn = WakeVoiceprint.isEnabled(this);
        if (wasOn) HeyBuddyWakeService.stop(this);

        new Thread(() -> {
            int sr = WakeVoiceprint.SAMPLE_RATE;
            int target = (sr * 2400) / 1000;
            short[] buf = new short[target];
            int offset = 0;
            AudioRecord rec = null;
            try {
                int minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
                rec = new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sr,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(minBuf * 2, 8192));
                rec.startRecording();
                while (offset < target) {
                    int n = rec.read(buf, offset, Math.min(1024, target - offset));
                    if (n <= 0) break;
                    offset += n;
                }
            } catch (Throwable ignored) {
            } finally {
                if (rec != null) {
                    try { rec.stop(); } catch (Throwable ignored) {}
                    try { rec.release(); } catch (Throwable ignored) {}
                }
            }
            float[] emb = offset > sr / 4 ? WakeVoiceprint.extract(java.util.Arrays.copyOf(buf, offset)) : null;
            runOnUiThread(() -> {
                recording = false;
                if (emb == null) {
                    enrollStatus.setText("Voice clear nahi thi — phir se try karein.");
                    btn.setText("Record Sample (" + Math.min(samples.size() + 1, 3) + "/3)");
                } else {
                    samples.add(emb);
                    if (samples.size() >= 3) {
                        float[] profile = WakeVoiceprint.enroll(samples);
                        if (profile != null) WakeVoiceprint.saveProfile(this, profile, samples.size());
                        samples.clear();
                        enrollStatus.setText(statusText());
                        btn.setText("Re-record Sample (1/3)");
                    } else {
                        enrollStatus.setText("Sample " + samples.size() + "/3 saved! Agla record karein.");
                        btn.setText("Record Sample (" + (samples.size() + 1) + "/3)");
                    }
                }
                if (wasOn) HeyBuddyWakeService.start(this);
                refreshLog();
            });
        }).start();
    }

    private void refreshLog() {
        String log = WakeVoiceprint.getLog(this);
        logView.setText(log.isEmpty() ? "Abhi koi voice event nahi hai." : log);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_MIC && grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Mic permission allowed ✓", Toast.LENGTH_SHORT).show();
        } else {
            Toast.makeText(this, "Mic permission ke bina wake word nahi chalega.", Toast.LENGTH_SHORT).show();
        }
    }

    private LinearLayout card() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        l.setPadding(dp(16), dp(14), dp(16), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF0D1117);
        bg.setCornerRadius(dp(18));
        bg.setStroke(dp(1), 0xFF1F2430);
        l.setBackground(bg);
        return l;
    }

    private Button pillButton(String text, int bgColor, int fgColor) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(fgColor);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(bgColor);
        bg.setCornerRadius(dp(14));
        b.setBackground(bg);
        return b;
    }

    private TextView label(String text, int sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(null, android.graphics.Typeface.BOLD);
        return t;
    }

    private android.view.View space(int dpVal) {
        android.view.View v = new android.view.View(this);
        v.setLayoutParams(new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(dpVal)));
        return v;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
