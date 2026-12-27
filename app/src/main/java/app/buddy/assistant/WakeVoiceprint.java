package app.buddy.assistant;

import android.content.Context;
import android.content.SharedPreferences;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Lightweight, 0 MB pure-Java on-device speaker verification engine for the fixed "Hey Buddy" wake word.
 * Extracts a 32-dim L2-normalized voiceprint (13 MFCC mean/std + ZCR/centroid/rolloff mean/std) from 16 kHz mono PCM.
 * Voiceprint data stays strictly on the device in app-private SharedPreferences.
 */
final class WakeVoiceprint {
    static final int SAMPLE_RATE = 16_000;
    static final String WAKE_PHRASE = "hey buddy";
    private static final int FRAME_SIZE = 400; // 25 ms
    private static final int HOP_SIZE = 160;   // 10 ms
    private static final int FFT_SIZE = 512;
    private static final int NUM_MELS = 24;
    private static final int NUM_MFCC = 13;
    static final int EMBEDDING_DIM = NUM_MFCC * 2 + 6; // 32
    private static final int MIN_ACTIVE_FRAMES = 8;
    private static final float SILENCE_RMS = 0.008f;

    private static final String PREFS = "hey_buddy_voice_lock";
    private static final String K_ENABLED = "enabled";
    private static final String K_SCREEN_OFF = "screen_off";
    private static final String K_STRICTNESS = "strictness";
    private static final String K_ALERT = "deny_alert";
    private static final String K_PROFILE = "owner_profile";
    private static final String K_COUNT = "sample_count";
    private static final String K_LOG = "events";

    private static final float[] HAMMING = new float[FRAME_SIZE];
    private static float[][] MEL_FILTERS;

    static {
        for (int i = 0; i < FRAME_SIZE; i++) {
            HAMMING[i] = (float) (0.54 - 0.46 * Math.cos(2.0 * Math.PI * i / (FRAME_SIZE - 1)));
        }
    }

    static final class VerifyResult {
        final boolean matched;
        final float score;
        final String message;

        VerifyResult(boolean matched, float score, String message) {
            this.matched = matched;
            this.score = score;
            this.message = message;
        }
    }

    private static float[][] melFilters() {
        if (MEL_FILTERS != null) return MEL_FILTERS;
        int bins = FFT_SIZE / 2 + 1;
        double lowMel = hzToMel(80.0);
        double highMel = hzToMel(SAMPLE_RATE / 2.0 - 200.0);
        int[] idx = new int[NUM_MELS + 2];
        for (int i = 0; i < NUM_MELS + 2; i++) {
            double mel = lowMel + (highMel - lowMel) * i / (NUM_MELS + 1);
            double hz = melToHz(mel);
            int b = (int) ((FFT_SIZE + 1) * hz / SAMPLE_RATE);
            idx[i] = Math.max(0, Math.min(bins - 1, b));
        }
        float[][] filters = new float[NUM_MELS][bins];
        for (int m = 0; m < NUM_MELS; m++) {
            int l = idx[m], c = idx[m + 1], r = idx[m + 2];
            if (c > l) for (int k = l; k < c; k++) filters[m][k] = (float) (k - l) / (c - l);
            if (r > c) for (int k = c; k <= r; k++) filters[m][k] = (float) (r - k) / (r - c);
        }
        MEL_FILTERS = filters;
        return filters;
    }

    private static double hzToMel(double hz) {
        return 2595.0 * Math.log10(1.0 + hz / 700.0);
    }

    private static double melToHz(double mel) {
        return 700.0 * (Math.pow(10.0, mel / 2595.0) - 1.0);
    }

    static float[] extract(short[] pcm) {
        if (pcm == null || pcm.length < FRAME_SIZE * 2) return null;
        float[] sig = new float[pcm.length];
        float prev = 0f;
        for (int i = 0; i < pcm.length; i++) {
            float cur = pcm[i] / 32768f;
            sig[i] = cur - 0.97f * prev;
            prev = cur;
        }
        int frames = (sig.length - FRAME_SIZE) / HOP_SIZE + 1;
        float[] rms = new float[frames];
        float maxRms = 0f;
        for (int f = 0; f < frames; f++) {
            int st = f * HOP_SIZE;
            double sum = 0.0;
            for (int i = 0; i < FRAME_SIZE; i++) {
                double v = sig[st + i];
                sum += v * v;
            }
            rms[f] = (float) Math.sqrt(sum / FRAME_SIZE);
            if (rms[f] > maxRms) maxRms = rms[f];
        }
        float gate = Math.max(SILENCE_RMS, maxRms * 0.15f);

        float[][] filters = melFilters();
        double[] mSum = new double[NUM_MFCC];
        double[] mSq = new double[NUM_MFCC];
        double zSum = 0, zSq = 0, cSum = 0, cSq = 0, rSum = 0, rSq = 0;
        int active = 0;

        float[] real = new float[FFT_SIZE];
        float[] imag = new float[FFT_SIZE];
        float[] power = new float[FFT_SIZE / 2 + 1];
        float[] melE = new float[NUM_MELS];

        for (int f = 0; f < frames; f++) {
            if (rms[f] < gate) continue;
            int st = f * HOP_SIZE;
            int zc = 0;
            for (int i = 1; i < FRAME_SIZE; i++) {
                float a = sig[st + i - 1], b = sig[st + i];
                if ((a >= 0f && b < 0f) || (a < 0f && b >= 0f)) zc++;
            }
            double zcr = (double) zc / FRAME_SIZE;

            java.util.Arrays.fill(real, 0f);
            java.util.Arrays.fill(imag, 0f);
            for (int i = 0; i < FRAME_SIZE; i++) real[i] = sig[st + i] * HAMMING[i];
            fft(real, imag);

            double totalPow = 0.0, weighted = 0.0;
            for (int k = 0; k <= FFT_SIZE / 2; k++) {
                float p = real[k] * real[k] + imag[k] * imag[k];
                power[k] = p;
                totalPow += p;
                weighted += k * p;
            }
            double cent = totalPow > 1e-12 ? (weighted / totalPow) / (FFT_SIZE / 2.0) : 0.0;
            double rollT = totalPow * 0.85, cum = 0.0;
            int rollBin = FFT_SIZE / 2;
            for (int k = 0; k <= FFT_SIZE / 2; k++) {
                cum += power[k];
                if (cum >= rollT) {
                    rollBin = k;
                    break;
                }
            }
            double roll = rollBin / (FFT_SIZE / 2.0);

            for (int m = 0; m < NUM_MELS; m++) {
                double e = 0.0;
                float[] filt = filters[m];
                for (int k = 0; k < filt.length; k++) if (filt[k] > 0f) e += power[k] * filt[k];
                melE[m] = (float) Math.log(e + 1e-10);
            }
            for (int c = 0; c < NUM_MFCC; c++) {
                double s = 0.0;
                int idx = c + 1;
                for (int m = 0; m < NUM_MELS; m++) s += melE[m] * Math.cos(Math.PI * idx * (m + 0.5) / NUM_MELS);
                mSum[c] += s;
                mSq[c] += s * s;
            }
            zSum += zcr; zSq += zcr * zcr;
            cSum += cent; cSq += cent * cent;
            rSum += roll; rSq += roll * roll;
            active++;
        }
        if (active < MIN_ACTIVE_FRAMES) return null;

        float[] out = new float[EMBEDDING_DIM];
        double n = active;
        for (int c = 0; c < NUM_MFCC; c++) {
            double mean = mSum[c] / n;
            double var = Math.max(0.0, mSq[c] / n - mean * mean);
            out[c] = (float) mean;
            out[NUM_MFCC + c] = (float) Math.sqrt(var);
        }
        int base = NUM_MFCC * 2;
        double zM = zSum / n, zS = Math.sqrt(Math.max(0.0, zSq / n - zM * zM));
        double cM = cSum / n, cS = Math.sqrt(Math.max(0.0, cSq / n - cM * cM));
        double rM = rSum / n, rS = Math.sqrt(Math.max(0.0, rSq / n - rM * rM));
        out[base] = (float) (zM * 10.0);
        out[base + 1] = (float) (zS * 10.0);
        out[base + 2] = (float) (cM * 10.0);
        out[base + 3] = (float) (cS * 10.0);
        out[base + 4] = (float) (rM * 10.0);
        out[base + 5] = (float) (rS * 10.0);
        return normalize(out);
    }

    static float[] enroll(List<float[]> samples) {
        if (samples == null || samples.isEmpty()) return null;
        float[] avg = new float[EMBEDDING_DIM];
        int used = 0;
        for (float[] s : samples) {
            if (s == null || s.length != EMBEDDING_DIM) continue;
            for (int i = 0; i < EMBEDDING_DIM; i++) avg[i] += s[i];
            used++;
        }
        if (used == 0) return null;
        for (int i = 0; i < EMBEDDING_DIM; i++) avg[i] /= used;
        return normalize(avg);
    }

    static float thresholdFor(int strictness) {
        if (strictness <= 0) return 0.72f; // Low
        if (strictness >= 2) return 0.90f; // High
        return 0.82f;                      // Medium (default)
    }

    static VerifyResult verify(short[] pcm, float[] owner, int strictness) {
        if (owner == null || owner.length != EMBEDDING_DIM) {
            return new VerifyResult(false, 0f, "Owner voice enroll nahi hui hai");
        }
        float[] cand = extract(pcm);
        if (cand == null) return new VerifyResult(false, 0f, "Clear voice nahi mili");
        float score = cosine(cand, owner);
        float th = thresholdFor(strictness);
        boolean ok = !Float.isNaN(score) && score >= th;
        return new VerifyResult(ok, score, ok ? "Owner verified" : "Voice match nahi hui — command denied");
    }

    static boolean matchesHeyBuddy(String transcript) {
        if (transcript == null) return false;
        String clean = transcript.toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9\\s]", " ")
                .replaceAll("\\s+", " ")
                .trim();
        return clean.equals(WAKE_PHRASE)
                || clean.startsWith(WAKE_PHRASE + " ")
                || clean.contains(" " + WAKE_PHRASE + " ")
                || clean.endsWith(" " + WAKE_PHRASE);
    }

    private static float cosine(float[] a, float[] b) {
        double dot = 0, na = 0, nb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += a[i] * b[i];
            na += a[i] * a[i];
            nb += b[i] * b[i];
        }
        double d = Math.sqrt(na) * Math.sqrt(nb);
        return d > 1e-12 ? (float) (dot / d) : 0f;
    }

    private static float[] normalize(float[] v) {
        double sum = 0;
        for (float x : v) sum += x * x;
        float n = (float) Math.sqrt(sum);
        if (n < 1e-9f) return v;
        float[] o = new float[v.length];
        for (int i = 0; i < v.length; i++) o[i] = v[i] / n;
        return o;
    }

    private static void fft(float[] real, float[] imag) {
        int n = real.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                float tr = real[i]; real[i] = real[j]; real[j] = tr;
                float ti = imag[i]; imag[i] = imag[j]; imag[j] = ti;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2.0 * Math.PI / len;
            float wLenR = (float) Math.cos(ang), wLenI = (float) Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                float wR = 1f, wI = 0f;
                int half = len / 2;
                for (int k = 0; k < half; k++) {
                    float uR = real[i + k], uI = imag[i + k];
                    float vR = real[i + k + half] * wR - imag[i + k + half] * wI;
                    float vI = real[i + k + half] * wI + imag[i + k + half] * wR;
                    real[i + k] = uR + vR;
                    imag[i + k] = uI + vI;
                    real[i + k + half] = uR - vR;
                    imag[i + k + half] = uI - vI;
                    float nWR = wR * wLenR - wI * wLenI;
                    wI = wR * wLenI + wI * wLenR;
                    wR = nWR;
                }
            }
        }
    }

    // --- SharedPreferences helpers ---
    static SharedPreferences prefs(Context c) {
        return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean isEnabled(Context c) { return prefs(c).getBoolean(K_ENABLED, false); }
    static void setEnabled(Context c, boolean v) { prefs(c).edit().putBoolean(K_ENABLED, v).apply(); }
    static boolean isScreenOff(Context c) { return prefs(c).getBoolean(K_SCREEN_OFF, true); }
    static void setScreenOff(Context c, boolean v) { prefs(c).edit().putBoolean(K_SCREEN_OFF, v).apply(); }
    static int getStrictness(Context c) { return prefs(c).getInt(K_STRICTNESS, 1); }
    static void setStrictness(Context c, int v) { prefs(c).edit().putInt(K_STRICTNESS, v).apply(); }
    static boolean isDenyAlert(Context c) { return prefs(c).getBoolean(K_ALERT, true); }
    static void setDenyAlert(Context c, boolean v) { prefs(c).edit().putBoolean(K_ALERT, v).apply(); }
    static int getSampleCount(Context c) { return prefs(c).getInt(K_COUNT, 0); }

    static void saveProfile(Context c, float[] vec, int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < vec.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(vec[i]);
        }
        prefs(c).edit().putString(K_PROFILE, sb.toString()).putInt(K_COUNT, count).apply();
        addLog(c, "ENROLLED · " + count + " samples saved locally");
    }

    static float[] loadProfile(Context c) {
        String raw = prefs(c).getString(K_PROFILE, null);
        if (raw == null || raw.isEmpty()) return null;
        String[] parts = raw.split(",");
        if (parts.length != EMBEDDING_DIM) return null;
        float[] v = new float[EMBEDDING_DIM];
        try {
            for (int i = 0; i < EMBEDDING_DIM; i++) v[i] = Float.parseFloat(parts[i]);
            return v;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    static void clearProfile(Context c) {
        prefs(c).edit().remove(K_PROFILE).remove(K_COUNT).apply();
        addLog(c, "CLEARED · Voiceprint removed");
    }

    static void addLog(Context c, String msg) {
        String t = new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date());
        List<String> list = new ArrayList<>();
        list.add("[" + t + "] " + msg);
        String old = prefs(c).getString(K_LOG, "");
        if (!old.isEmpty()) {
            for (String line : old.split("\n")) {
                if (!line.trim().isEmpty() && list.size() < 12) list.add(line);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(list.get(i));
        }
        prefs(c).edit().putString(K_LOG, sb.toString()).apply();
    }

    static String getLog(Context c) {
        return prefs(c).getString(K_LOG, "");
    }
}
