package com.example.lasertag;

import android.content.Context;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.Looper;

/**
 * Plays timestamped clips from one shared voice-announcement MP3.
 *
 * The caller supplies verified start/end positions in milliseconds.
 * Do not add guessed offsets to the event map.
 */
public final class VoiceAnnouncementManager {
    private final Context appContext;
    private final int audioResourceId;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private MediaPlayer player;
    private Runnable stopTask;
    private float volume = 1.0f;
    private boolean released;

    /**
     * @param context Android context
     * @param rawResourceName resource name without extension, e.g. "voice_announcement"
     */
    public VoiceAnnouncementManager(Context context, String rawResourceName) {
        appContext = context.getApplicationContext();
        audioResourceId = appContext.getResources().getIdentifier(
                rawResourceName, "raw", appContext.getPackageName());
    }

    /**
     * Plays one verified section of the shared MP3. Any currently playing
     * announcement is stopped first, preventing voice overlap.
     *
     * @param startMs inclusive clip start position in milliseconds
     * @param endMs exclusive clip end position in milliseconds
     * @return true when playback was started
     */
    public boolean playSegment(int startMs, int endMs) {
        if (released || audioResourceId == 0 || startMs < 0 || endMs <= startMs) {
            return false;
        }

        stop();

        try {
            MediaPlayer next = MediaPlayer.create(appContext, audioResourceId);
            if (next == null) return false;

            player = next;
            next.setVolume(volume, volume);
            next.setOnCompletionListener(mp -> stop());

            // MediaPlayer.create() returns a prepared player.
            next.seekTo(startMs, MediaPlayer.SEEK_CLOSEST);
            next.start();

            stopTask = this::stop;
            mainHandler.postDelayed(stopTask, Math.max(1, endMs - startMs));
            return true;
        } catch (IllegalStateException | SecurityException ex) {
            stop();
            return false;
        }
    }

    /** Set voice-announcement volume independently from music and SFX. */
    public void setVolume(float value) {
        volume = Math.max(0.0f, Math.min(1.0f, value));
        if (player != null) {
            try {
                player.setVolume(volume, volume);
            } catch (IllegalStateException ignored) {
                // Player may already have completed.
            }
        }
    }

    public float getVolume() {
        return volume;
    }

    /** Immediately stops the current announcement. Safe to call repeatedly. */
    public void stop() {
        if (stopTask != null) {
            mainHandler.removeCallbacks(stopTask);
            stopTask = null;
        }

        MediaPlayer current = player;
        player = null;
        if (current != null) {
            try {
                if (current.isPlaying()) current.stop();
            } catch (IllegalStateException ignored) {
                // Player may already be stopped or completed.
            }
            current.release();
        }
    }

    /** Release the manager when the owning Activity is destroyed. */
    public void release() {
        if (released) return;
        released = true;
        stop();
    }
}
