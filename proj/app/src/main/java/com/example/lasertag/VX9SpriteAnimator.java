package com.example.lasertag;

import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;

/**
 * Lightweight frame-based VX-9 renderer.
 * Loads only the active animation state; all decoding happens on state changes,
 * never inside draw(). Missing resources safely fall back to the legacy gun renderer.
 */
final class VX9SpriteAnimator {
    private static final int FRAME_W = 419;
    private static final int FRAME_H = 640;
    private final Resources resources;
    private final String packageName;
    private final Rect destination = new Rect();
    private Bitmap[] frames;
    private int[] durations;
    private String state = "";
    private int frameIndex = 0;
    private float frameElapsedMs = 0f;
    private boolean loop;
    private boolean holdLast;
    private boolean available;

    VX9SpriteAnimator(Resources resources, String packageName) {
        this.resources = resources;
        this.packageName = packageName;
        available = resources.getIdentifier("vx9_idle_00", "drawable", packageName) != 0
                && resources.getIdentifier("vx9_equip_00", "drawable", packageName) != 0;
        if (available) play("idle");
    }

    boolean isAvailable() { return available; }
    boolean isReady() { return frames != null && frames.length > 0 && frames[0] != null; }

    void play(String nextState) {
        if (!available || nextState == null) return;
        if (nextState.equals(state)) {
            // A rapid second shot must restart the muzzle/fire sequence.
            if ("fire".equals(nextState)) {
                frameIndex = 0;
                frameElapsedMs = 0f;
            }
            return;
        }
        int count = frameCount(nextState);
        if (count <= 0) return;

        Bitmap[] nextFrames = new Bitmap[count];
        int[] nextDurations = frameDurations(nextState);
        for (int i = 0; i < count; i++) {
            String suffix = i < 10 ? "0" + i : Integer.toString(i);
            int id = resources.getIdentifier("vx9_" + nextState + "_" + suffix,
                    "drawable", packageName);
            if (id == 0) {
                for (Bitmap bitmap : nextFrames) recycle(bitmap);
                return;
            }
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inPreferredConfig = Bitmap.Config.ARGB_8888;
            nextFrames[i] = BitmapFactory.decodeResource(resources, id, options);
            if (nextFrames[i] == null) {
                for (Bitmap bitmap : nextFrames) recycle(bitmap);
                return;
            }
        }

        releaseFrames();
        frames = nextFrames;
        durations = nextDurations;
        state = nextState;
        frameIndex = 0;
        frameElapsedMs = 0f;
        loop = "idle".equals(nextState);
        holdLast = "empty".equals(nextState);
    }

    void update(float dtSeconds) {
        if (!isReady() || durations == null) return;
        frameElapsedMs += dtSeconds * 1000f;
        int guard = 0;
        while (frameElapsedMs >= durations[frameIndex] && guard++ < 20) {
            frameElapsedMs -= durations[frameIndex];
            if (frameIndex + 1 < frames.length) {
                frameIndex++;
            } else if (loop) {
                frameIndex = 0;
            } else if (holdLast) {
                frameElapsedMs = 0f;
                break;
            } else {
                play("idle");
                break;
            }
        }
    }

    void draw(Canvas canvas, int screenWidth, int screenHeight, Paint paint,
              float swayX, float swayY, float recoil, float gunWidth) {
        if (!isReady()) return;
        int height = Math.max(1, Math.round(screenHeight * 0.70f));
        int width = Math.round(height * (FRAME_W / (float) FRAME_H));
        int rightInset = Math.round(screenWidth * 0.025f);\n        int bottomInset = Math.round(screenHeight * 0.012f);\n        destination.set(screenWidth - width - rightInset, screenHeight - height - bottomInset,\n                screenWidth - rightInset, screenHeight - bottomInset);

        // Match the legacy weapon's motion so the sprite does not feel detached
        // from the player's movement, camera sway, and shot recoil.
        float pivotX = destination.left + LaserGameView.RECOIL_PIV_X * width;
        float pivotY = destination.top + LaserGameView.RECOIL_PIV_Y * height;
        float moveX = swayX + recoil * LaserGameView.RECOIL_BACK * gunWidth;
        float moveY = swayY + recoil * LaserGameView.RECOIL_DOWN * gunWidth;
        canvas.save();
        canvas.translate(moveX, moveY);
        canvas.rotate(LaserGameView.GUN_BASE_ROT_DEG
                + recoil * LaserGameView.RECOIL_ROT_DEG, pivotX, pivotY);
        canvas.drawBitmap(frames[frameIndex], null, destination, paint);
        canvas.restore();
    }

    void release() {
        releaseFrames();
        available = false;
    }

    private void releaseFrames() {
        if (frames != null) {
            for (Bitmap bitmap : frames) recycle(bitmap);
        }
        frames = null;
        durations = null;
        state = "";
    }

    private static void recycle(Bitmap bitmap) {
        if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
    }

    private static int frameCount(String name) {
        switch (name) {
            case "equip": return 10;
            case "idle": return 12;
            case "fire": return 10;
            case "reload": return 12;
            case "rack": return 10;
            case "empty": return 12;
            default: return 0;
        }
    }

    private static int[] frameDurations(String name) {
        switch (name) {
            case "equip": return new int[]{17,50,33,33,33,50,33,33,50,17};
            case "idle": return new int[]{419,419,419,419,419,419,419,419,419,419,419,419};
            case "fire": return new int[]{17,17,17,17,17,33,33,33,50,17};
            case "reload": return new int[]{133,117,183,183,200,200,267,150,67,150,150,33};
            case "rack": return new int[]{50,83,67,67,50,67,67,50,50,17};
            case "empty": return new int[]{17,17,17,17,17,33,33,33,50,83,167,17};
            default: return new int[0];
        }
    }
}
