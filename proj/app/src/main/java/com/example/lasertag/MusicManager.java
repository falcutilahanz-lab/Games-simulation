package com.example.lasertag;

import android.content.Context;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;

/** Handles the menu and battle music independently from voice announcements and SFX. */
public final class MusicManager {
    private final Context appContext;
    private final int backgroundRes;
    private final int battleRes;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private MediaPlayer player;
    private Runnable fadeTask;
    private int currentRes;
    private int requestedRes;
    private float backgroundVolume = 0.55f;
    private float battleVolume = 0.55f;
    private boolean paused;
    private boolean released;

    public MusicManager(Context context, String backgroundName, String battleName) {
        appContext = context.getApplicationContext();
        backgroundRes = resolve(backgroundName);
        battleRes = resolve(battleName);
    }

    private int resolve(String name) {
        return appContext.getResources().getIdentifier(name, "raw", appContext.getPackageName());
    }

    public void playBackground() { play(backgroundRes); }
    public void playBattle() { play(battleRes); }

    private void play(int resourceId) {
        if (released || resourceId == 0) return;
        requestedRes = resourceId;
        paused = false;
        if (currentRes == resourceId && player != null) {
            if (!player.isPlaying()) {
                try { player.start(); } catch (IllegalStateException ignored) {}
            }
            return;
        }
        cancelFade();
        if (player == null) {
            startTrack(resourceId, 0f, true);
            return;
        }
        final MediaPlayer old = player;
        final int oldRes = currentRes;
        final long startedAt = android.os.SystemClock.uptimeMillis();
        fadeTask = new Runnable() {
            @Override public void run() {
                if (released || player != old) return;
                float progress = Math.min(1f, (android.os.SystemClock.uptimeMillis() - startedAt) / 350f);
                float gain = volumeFor(oldRes) * (1f - progress);
                try { old.setVolume(gain, gain); } catch (IllegalStateException ignored) {}
                if (progress < 1f) {
                    handler.postDelayed(this, 25L);
                } else {
                    old.release();
                    if (player == old) {
                        player = null;
                        currentRes = 0;
                        startTrack(requestedRes, 0f, true);
                    }
                }
            }
        };
        handler.post(fadeTask);
    }

    private void startTrack(int resourceId, float initialVolume, boolean fadeIn) {
        if (released || resourceId == 0) return;
        try {
            MediaPlayer next = MediaPlayer.create(appContext, resourceId);
            if (next == null) return;
            next.setLooping(true);
            next.setVolume(initialVolume, initialVolume);
            next.setOnErrorListener((mp, what, extra) -> {
                if (player == mp) {
                    player = null;
                    currentRes = 0;
                }
                mp.release();
                return true;
            });
            player = next;
            currentRes = resourceId;
            next.start();
            if (fadeIn) fadeToVolume();
        } catch (RuntimeException ignored) {
            stop();
        }
    }

    private void fadeToVolume() {
        cancelFade();
        final MediaPlayer target = player;
        if (target == null) return;
        final long startedAt = android.os.SystemClock.uptimeMillis();
        fadeTask = new Runnable() {
            @Override public void run() {
                if (released || player != target || paused) return;
                float progress = Math.min(1f, (android.os.SystemClock.uptimeMillis() - startedAt) / 350f);
                float gain = volumeFor(currentRes) * progress;
                try { target.setVolume(gain, gain); } catch (IllegalStateException ignored) {}
                if (progress < 1f) handler.postDelayed(this, 25L);
                else fadeTask = null;
            }
        };
        handler.post(fadeTask);
    }

    private float volumeFor(int resourceId) {
        return resourceId == battleRes ? battleVolume : backgroundVolume;
    }

    private void applyCurrentVolume() {
        if (player != null && fadeTask == null && !paused) {
            float value = volumeFor(currentRes);
            try { player.setVolume(value, value); } catch (IllegalStateException ignored) {}
        }
    }

    public void setBackgroundVolume(float value) {
        backgroundVolume = Math.max(0f, Math.min(1f, value));
        if (currentRes == backgroundRes) applyCurrentVolume();
    }

    public float getBackgroundVolume() { return backgroundVolume; }

    public void setBattleVolume(float value) {
        battleVolume = Math.max(0f, Math.min(1f, value));
        if (currentRes == battleRes) applyCurrentVolume();
    }

    public float getBattleVolume() { return battleVolume; }

    /** Compatibility helper: set both music categories to the same level. */
    public void setVolume(float value) {
        setBackgroundVolume(value);
        setBattleVolume(value);
    }

    public float getVolume() { return volumeFor(currentRes); }

    public void pause() {
        paused = true;
        cancelFade();
        if (player != null) {
            try { if (player.isPlaying()) player.pause(); } catch (IllegalStateException ignored) {}
        }
    }

    public void resume() {
        if (released) return;
        if (requestedRes != 0 && currentRes != 0 && currentRes != requestedRes) {
            paused = false;
            play(requestedRes);
            return;
        }
        paused = false;
        if (player == null && requestedRes != 0) {
            startTrack(requestedRes, 0f, true);
        } else if (player != null) {
            try { if (!player.isPlaying()) player.start(); } catch (IllegalStateException ignored) {}
            fadeToVolume();
        }
    }

    public void stop() {
        cancelFade();
        MediaPlayer old = player;
        player = null;
        currentRes = 0;
        requestedRes = 0;
        if (old != null) {
            try { old.stop(); } catch (IllegalStateException ignored) {}
            old.release();
        }
    }

    private void cancelFade() {
        if (fadeTask != null) {
            handler.removeCallbacks(fadeTask);
            fadeTask = null;
        }
    }

    public void release() {
        if (released) return;
        released = true;
        stop();
    }
}
