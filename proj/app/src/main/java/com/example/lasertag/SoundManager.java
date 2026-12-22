package com.example.lasertag;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.SoundPool;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * Low-latency sound effects.
 *
 * For every effect the manager first looks for a custom file in res/raw (sfx_laser_shot, sfx_hit, ...).
 * If it is missing, a short 16-bit mono PCM WAV is synthesized once, cached in the app cache directory
 * and loaded into the SoundPool, so the game has working audio on first install with zero asset files.
 */
public final class SoundManager {

    public static final int LASER = 0;
    public static final int HIT = 1;
    public static final int MAG_OUT = 2;
    public static final int MAG_IN = 3;
    public static final int SLIDE = 4;
    public static final int EMPTY = 5;
    public static final int DAMAGE = 6;
    public static final int EXPLODE = 7;
    public static final int CLICK = 8;
    private static final int COUNT = 9;

    /** res/raw names (without extension). Drop sfx_*.mp3/.wav/.ogg and click.mp3 into res/raw to override. */
    private static final String[] RAW_NAMES = {
            "sfx_laser_shot", "sfx_hit", "sfx_mag_out", "sfx_mag_in",
            "sfx_slide_rack", "sfx_empty", "sfx_damage", "sfx_explosion", "click"
    };
    private static final float[] VOLUME = {0.70f, 0.80f, 0.80f, 0.85f, 0.85f, 0.70f, 0.90f, 1.00f, 0.55f};

    private static final int SAMPLE_RATE = 22050;
    private static final int CACHE_VERSION = 1;

    private final Context appContext;
    private final SoundPool pool;
    private final int[] soundIds = new int[COUNT];
    private final AtomicIntegerArray ready = new AtomicIntegerArray(COUNT);
    private final Object lock = new Object();
    private final ExecutorService synthExecutor = Executors.newSingleThreadExecutor();
    private final Random pitchRandom = new Random();
    private volatile boolean released = false;
    private volatile float masterVolume = 1.0f;

    public SoundManager(Context context) {
        appContext = context.getApplicationContext();
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build();
        pool = new SoundPool.Builder().setMaxStreams(8).setAudioAttributes(attrs).build();
        pool.setOnLoadCompleteListener((sp, sampleId, status) -> {
            if (status != 0) return;
            synchronized (lock) {
                for (int i = 0; i < COUNT; i++) {
                    if (soundIds[i] == sampleId) ready.set(i, 1);
                }
            }
        });
        loadAll();
    }

    private void loadAll() {
        for (int i = 0; i < COUNT; i++) {
            final int index = i;
            int resId = appContext.getResources().getIdentifier(
                    RAW_NAMES[i], "raw", appContext.getPackageName());
            boolean loadedCustom = false;
            if (resId != 0) {
                try {
                    synchronized (lock) {
                        soundIds[i] = pool.load(appContext, resId, 1);
                    }
                    loadedCustom = true;
                } catch (Throwable ignored) {
                    loadedCustom = false;
                }
            }
            if (!loadedCustom) {
                synthExecutor.execute(() -> synthesizeAndLoad(index));
            }
        }
    }

    private void synthesizeAndLoad(int index) {
        if (released) return;
        try {
            File dir = new File(appContext.getCacheDir(), "sfx");
            if (!dir.exists() && !dir.mkdirs()) return;
            File f = new File(dir, RAW_NAMES[index] + "_v" + CACHE_VERSION + ".wav");
            if (!f.exists() || f.length() < 100) {
                short[] pcm = synth(index);
                writeWav(f, pcm);
            }
            if (released) return;
            synchronized (lock) {
                soundIds[index] = pool.load(f.getAbsolutePath(), 1);
            }
        } catch (Throwable ignored) {
            // Audio is optional; never crash the game because of it.
        }
    }

    /** Play an effect. Safe to call from any thread. */
    public void play(int effect) {
        if (released || effect < 0 || effect >= COUNT) return;
        if (ready.get(effect) == 0) return;
        float rate = 1f;
        if (effect == LASER || effect == HIT) rate = 0.94f + pitchRandom.nextFloat() * 0.12f;
        float v = VOLUME[effect] * masterVolume;
        if (v <= 0f) return;
        pool.play(soundIds[effect], v, v, 1, 0, rate);
    }

    /** Sets the master SFX level from 0.0 (silent) to 1.0 (full). */
    public void setVolume(float value) {
        masterVolume = Math.max(0f, Math.min(1f, value));
    }

    public float getVolume() { return masterVolume; }

    public void pause() {
        if (!released) pool.autoPause();
    }

    public void resume() {
        if (!released) pool.autoResume();
    }

    public void release() {
        released = true;
        synthExecutor.shutdownNow();
        pool.release();
    }

    // ------------------------------------------------------------------ synthesis

    private short[] synth(int index) {
        Random rnd = new Random(1234L + index);
        switch (index) {
            case LASER:   return synthLaser(rnd);
            case HIT:     return synthHit(rnd);
            case MAG_OUT: return synthMagOut(rnd);
            case MAG_IN:  return synthMagIn(rnd);
            case SLIDE:   return synthSlide(rnd);
            case EMPTY:   return synthEmpty(rnd);
            case DAMAGE:  return synthDamage(rnd);
            case CLICK:   return synthClick(rnd);
            default:      return synthExplosion(rnd);
        }
    }

    private static float[] buffer(float seconds) {
        return new float[(int) (seconds * SAMPLE_RATE)];
    }

    private static float noise(Random r) {
        return r.nextFloat() * 2f - 1f;
    }

    private short[] synthLaser(Random rnd) {
        float[] b = buffer(0.26f);
        double phase = 0;
        for (int n = 0; n < b.length; n++) {
            float t = n / (float) SAMPLE_RATE;
            double f = 320.0 + 2300.0 * Math.exp(-t * 16.0);   // downward "pew" sweep
            phase += 2.0 * Math.PI * f / SAMPLE_RATE;
            float s = (float) (Math.sin(phase) * 0.65 + Math.sin(phase * 2.0) * 0.22
                    + Math.signum(Math.sin(phase * 0.5)) * 0.08);
            float env = (float) Math.exp(-t * 9.0) * Math.min(1f, t / 0.003f);
            b[n] = s * env + noise(rnd) * 0.05f * (float) Math.exp(-t * 40.0);
        }
        return toPcm(b);
    }

    private short[] synthHit(Random rnd) {
        float[] b = buffer(0.18f);
        for (int n = 0; n < b.length; n++) {
            float t = n / (float) SAMPLE_RATE;
            float s = (float) (Math.sin(2 * Math.PI * 1400 * t) + 0.6 * Math.sin(2 * Math.PI * 2100 * t)
                    + 0.3 * Math.sin(2 * Math.PI * 3150 * t));
            float env = (float) Math.exp(-t * 26.0) * Math.min(1f, t / 0.001f);
            b[n] = s * env * 0.5f + noise(rnd) * 0.25f * (float) Math.exp(-t * 120.0);
        }
        return toPcm(b);
    }

    private short[] synthMagOut(Random rnd) {
        float[] b = buffer(0.16f);
        float lp = 0;
        for (int n = 0; n < b.length; n++) {
            float t = n / (float) SAMPLE_RATE;
            float nz = noise(rnd);
            lp += (nz - lp) * 0.55f;
            float hp = nz - lp;                                   // brighter click
            float click1 = hp * (float) Math.exp(-t * 90.0);
            float t2 = Math.max(0, t - 0.07f);
            float click2 = t >= 0.07f ? hp * (float) Math.exp(-t2 * 110.0) * 0.6f : 0f;
            float thump = (float) (Math.sin(2 * Math.PI * 150 * t) * Math.exp(-t * 34.0));
            b[n] = click1 * 0.9f + click2 + thump * 0.7f;
        }
        return toPcm(b);
    }

    private short[] synthMagIn(Random rnd) {
        float[] b = buffer(0.22f);
        float lp = 0;
        for (int n = 0; n < b.length; n++) {
            float t = n / (float) SAMPLE_RATE;
            float nz = noise(rnd);
            lp += (nz - lp) * 0.35f;
            float thud = (float) (Math.sin(2 * Math.PI * (95 - 25 * t) * t) * Math.exp(-t * 20.0));
            float click = (nz - lp) * (float) Math.exp(-t * 80.0);
            b[n] = thud * 0.9f + click * 0.6f;
        }
        return toPcm(b);
    }

    private short[] synthSlide(Random rnd) {
        float[] b = buffer(0.36f);
        for (int n = 0; n < b.length; n++) {
            float t = n / (float) SAMPLE_RATE;
            float t2 = t - 0.17f;
            float s = noise(rnd) * (float) Math.exp(-t * 55.0) * 0.7f
                    + (float) (Math.sin(2 * Math.PI * 620 * t) * Math.exp(-t * 42.0)) * 0.5f;
            if (t2 >= 0f) {
                s += noise(rnd) * (float) Math.exp(-t2 * 70.0) * 0.8f
                        + (float) (Math.sin(2 * Math.PI * 880 * t2) * Math.exp(-t2 * 50.0)) * 0.55f;
            }
            // light metallic scrape between the two clacks
            if (t > 0.03f && t < 0.17f) {
                s += noise(rnd) * 0.06f;
            }
            b[n] = s;
        }
        return toPcm(b);
    }

    private short[] synthEmpty(Random rnd) {
        float[] b = buffer(0.08f);
        for (int n = 0; n < b.length; n++) {
            float t = n / (float) SAMPLE_RATE;
            float s = noise(rnd) * (float) Math.exp(-t * 110.0)
                    + (float) (Math.sin(2 * Math.PI * 1800 * t) * Math.exp(-t * 130.0)) * 0.6f;
            b[n] = s;
        }
        return toPcm(b);
    }

    private short[] synthDamage(Random rnd) {
        float[] b = buffer(0.40f);
        for (int n = 0; n < b.length; n++) {
            float t = n / (float) SAMPLE_RATE;
            float sq = Math.signum((float) Math.sin(2 * Math.PI * 85 * t)) * 0.55f;
            float saw = (float) (((t * 170.0) % 1.0) * 2.0 - 1.0) * 0.30f;
            float am = 0.6f + 0.4f * (float) Math.sin(2 * Math.PI * 28 * t);
            float env = (float) Math.exp(-t * 5.5) * Math.min(1f, t / 0.004f);
            b[n] = (sq + saw) * am * env + noise(rnd) * 0.12f * env;
        }
        return toPcm(b);
    }

    private short[] synthClick(Random rnd) {
        float[] b = buffer(0.055f);
        float lp = 0f;
        for (int n = 0; n < b.length; n++) {
            float t = n / (float) SAMPLE_RATE;
            float nz = noise(rnd);
            lp += (nz - lp) * 0.22f;
            float transientClick = (nz - lp) * (float) Math.exp(-t * 105.0);
            float tone = (float) Math.sin(2.0 * Math.PI * 1150.0 * t)
                    * (float) Math.exp(-t * 75.0);
            b[n] = transientClick * 0.32f + tone * 0.48f;
        }
        return toPcm(b);
    }

    private short[] synthExplosion(Random rnd) {
        float[] b = buffer(0.60f);
        float lp = 0;
        double phase = 0;
        for (int n = 0; n < b.length; n++) {
            float t = n / (float) SAMPLE_RATE;
            lp += (noise(rnd) - lp) * (0.35f * (float) Math.exp(-t * 3.5) + 0.04f);
            phase += 2.0 * Math.PI * (40.0 + 90.0 * Math.exp(-t * 4.0)) / SAMPLE_RATE;
            float env = (float) Math.exp(-t * 6.0) * Math.min(1f, t / 0.002f);
            b[n] = (lp * 2.2f + (float) Math.sin(phase) * 0.8f) * env;
        }
        return toPcm(b);
    }

    /** Normalizes to a safe peak and converts to signed 16-bit PCM. */
    private static short[] toPcm(float[] in) {
        float peak = 0.0001f;
        for (float v : in) peak = Math.max(peak, Math.abs(v));
        float gain = 0.85f / peak;
        short[] out = new short[in.length];
        int fade = Math.min(64, in.length);
        for (int i = 0; i < in.length; i++) {
            float v = in[i] * gain;
            if (i >= in.length - fade) v *= (in.length - i) / (float) fade;  // click-free tail
            if (v > 1f) v = 1f;
            if (v < -1f) v = -1f;
            out[i] = (short) (v * 32767f);
        }
        return out;
    }

    private static void writeWav(File file, short[] pcm) throws IOException {
        int dataLen = pcm.length * 2;
        byte[] out = new byte[44 + dataLen];
        putStr(out, 0, "RIFF");
        putInt(out, 4, 36 + dataLen);
        putStr(out, 8, "WAVE");
        putStr(out, 12, "fmt ");
        putInt(out, 16, 16);
        putShort(out, 20, 1);                 // PCM
        putShort(out, 22, 1);                 // mono
        putInt(out, 24, SAMPLE_RATE);
        putInt(out, 28, SAMPLE_RATE * 2);     // byte rate
        putShort(out, 32, 2);                 // block align
        putShort(out, 34, 16);                // bits per sample
        putStr(out, 36, "data");
        putInt(out, 40, dataLen);
        int o = 44;
        for (short s : pcm) {
            out[o++] = (byte) (s & 0xFF);
            out[o++] = (byte) ((s >> 8) & 0xFF);
        }
        try (FileOutputStream fos = new FileOutputStream(file)) {
            fos.write(out);
        }
    }

    private static void putStr(byte[] a, int o, String s) {
        for (int i = 0; i < s.length(); i++) a[o + i] = (byte) s.charAt(i);
    }

    private static void putInt(byte[] a, int o, int v) {
        a[o] = (byte) (v & 0xFF);
        a[o + 1] = (byte) ((v >> 8) & 0xFF);
        a[o + 2] = (byte) ((v >> 16) & 0xFF);
        a[o + 3] = (byte) ((v >> 24) & 0xFF);
    }

    private static void putShort(byte[] a, int o, int v) {
        a[o] = (byte) (v & 0xFF);
        a[o + 1] = (byte) ((v >> 8) & 0xFF);
    }
}