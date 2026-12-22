package com.example.lasertag;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.Process;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.util.AttributeSet;
import android.util.Size;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.WindowManager;

import androidx.camera.core.AspectRatio;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.core.resolutionselector.AspectRatioStrategy;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.lifecycle.LifecycleOwner;

import com.google.common.util.concurrent.ListenableFuture;

import java.nio.ByteBuffer;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Layered 2D first-person laser-tag overlay drawn on a translucent SurfaceView above a CameraX preview.
 *
 * Multiplayer-ready build with zero-allocation YUV center color detection for Light Wars-style
 * camera aiming on 3-4 GB RAM phones.
 */
public class LaserGameView extends SurfaceView implements SurfaceHolder.Callback, SensorEventListener {

    // =====================================================================================
    //  Multiplayer sync hook
    // =====================================================================================
    public interface ShotListener {
        /** Called on the game thread after each local shot (detectedColor matches LanRoomManager.COLOR_*). */
        void onShotFired(float normAimX, float normAimY, int ammoRemaining, int detectedColor);
    }

    // =====================================================================================
    //  TUNABLE ANCHORS / PIVOTS
    // =====================================================================================
    public static final float GUN_WIDTH_FRAC = 0.28f;
    public static final float GUN_MAX_HEIGHT_FRAC = 0.42f;
    public static final float GUN_RIGHT_FRAC = 0.77f;
    public static final float GUN_BOTTOM_FRAC = 0.84f;
    public static final float GUN_BASE_ROT_DEG = -13.5f;

    public static final float MUZZLE_X = 0.04f;
    public static final float MUZZLE_Y = 0.41f;
    public static final float FLASH_W = 0.55f;

    public static final float RECOIL_PIV_X = 0.85f;
    public static final float RECOIL_PIV_Y = 0.80f;
    public static final float RECOIL_ROT_DEG = 4.5f;
    public static final float RECOIL_BACK = 0.035f;
    public static final float RECOIL_DOWN = 0.022f;

    public static final float MAG_H = 0.56f;
    public static final float MAG_CX = 0.80f;
    public static final float MAG_BOTTOM = 1.00f;
    public static final float MAG_AXIS_DEG = 14f;
    public static final float MAG_TRAVEL = 0.95f;

    public static final float SLIDE_W = 0.70f;
    public static final float SLIDE_X = 0.21f;
    public static final float SLIDE_Y = -0.15f;
    public static final float SLIDE_AXIS_DEG = 14f;
    public static final float SLIDE_TRAVEL = 0.16f;

    public static final float MAGZONE_L = 0.55f, MAGZONE_T = 0.45f, MAGZONE_R = 1.05f, MAGZONE_B = 1.60f;

    public static final float PARALLAX_SIGN_X = 1f;
    public static final float PARALLAX_SIGN_Y = 1f;

    private static final float FB_GUN_H_OVER_W = 0.72f;
    private static final float FB_MAG_W_OVER_H = 0.65f;
    private static final float FB_SLIDE_H_OVER_W = 0.53f;
    private static final float FB_FLASH_H_OVER_W = 0.60f;

    // =====================================================================================
    //  Gameplay constants
    // =====================================================================================
    public enum GunState { IDLE, FIRING, MAG_OUT, MAG_IN, SLIDE_RACK, EMPTY }

    private static final int MAG_SIZE = 20;
    private static final int MAX_PARTICLES = 220;
    private static final int MAX_TRACERS = 6;
    private static final int MAX_MARKERS = 8;
    private static final int MAX_RINGS = 6;
    private static final float DT = 1f / 60f;
    private static final long STEP_NS = 16_666_667L;
    private static final float FIRE_INTERVAL = 0.16f;
    private static final float FLASH_TIME = 0.07f;
    private static final float PLAYER_MAX_HP = 100f;

    private static final double MAG_AXIS_RAD = Math.toRadians(MAG_AXIS_DEG);
    private static final double SLIDE_AXIS_RAD = Math.toRadians(SLIDE_AXIS_DEG);
    private static final float MAG_AX = (float) Math.sin(MAG_AXIS_RAD);
    private static final float MAG_AY = (float) Math.cos(MAG_AXIS_RAD);
    private static final float SLIDE_AX = (float) Math.cos(SLIDE_AXIS_RAD);
    private static final float SLIDE_AY = -(float) Math.sin(SLIDE_AXIS_RAD);

    private static final int CYAN = 0x00E5FF;
    private static final int WHITE = 0xFFFFFF;
    private static final int RED = 0xFF3B30;
    private static final int ORANGE = 0xFF9500;

    private static final String[] TARGET_LABELS = {
            "", "LOCK: RED", "LOCK: GREEN", "LOCK: CYAN", "LOCK: YELLOW"
    };

    // =====================================================================================
    //  State
    // =====================================================================================
    private final float[] ppx = new float[MAX_PARTICLES], ppy = new float[MAX_PARTICLES];
    private final float[] pvx = new float[MAX_PARTICLES], pvy = new float[MAX_PARTICLES];
    private final float[] plife = new float[MAX_PARTICLES], pmax = new float[MAX_PARTICLES];
    private final float[] psize = new float[MAX_PARTICLES];
    private final int[] pcolor = new int[MAX_PARTICLES];
    private final byte[] ptype = new byte[MAX_PARTICLES];
    private int pHead = 0;

    private final float[] tx1 = new float[MAX_TRACERS], ty1 = new float[MAX_TRACERS];
    private final float[] tx2 = new float[MAX_TRACERS], ty2 = new float[MAX_TRACERS];
    private final float[] tlife = new float[MAX_TRACERS];
    private int tHead = 0;

    private final float[] mkx = new float[MAX_MARKERS], mky = new float[MAX_MARKERS];
    private final float[] mklife = new float[MAX_MARKERS];
    private final boolean[] mkKill = new boolean[MAX_MARKERS];
    private int mkHead = 0;

    private final float[] rgx = new float[MAX_RINGS], rgy = new float[MAX_RINGS];
    private final float[] rglife = new float[MAX_RINGS], rgR = new float[MAX_RINGS];
    private int rgHead = 0;

    private GunState gunState = GunState.IDLE;
    private float stateT = 0f;
    private boolean manualReload = false;
    private int ammo = MAG_SIZE;
    private float fireCooldown = 0f;
    private boolean triggerReleased = true;
    private float recoil = 0f;
    private float flashT = 0f;
    private float flashScale = 1f;
    private float magOffset = 0f, magAlpha = 1f, magRot = 0f, rackOffset = 0f;

    private volatile int score = 0;
    private volatile float playerHp = PLAYER_MAX_HP;
    private volatile float pendingRemoteDamage = 0f;
    private volatile boolean pendingHitFx = false;
    private volatile boolean pendingHitKill = false;
    private volatile float pendingHitNormX = 0.5f, pendingHitNormY = 0.5f;
    private volatile boolean resetRequested = false;
    private volatile ShotListener shotListener;
    private volatile int enemyColorMask = 0;
    private volatile String[] targetNamesByColor = new String[9];
    private volatile int[] targetTeamsByColor = new int[9];
    private volatile int[] targetHpByColor = new int[9];
    private volatile int detectedTargetColor = LanRoomManager.COLOR_NONE;
    private int candidateTargetColor = LanRoomManager.COLOR_NONE;
    private int candidateColorFrames = 0;
    private int targetMissFrames = 0;
    private volatile String roomHudText = "";

    private float damageFlash = 0f;
    private boolean gameOver = false;
    private float gameOverT = 0f;
    private float time = 0f;
    private float shakeMag = 0f, shakeX = 0f, shakeY = 0f;
    private float parX = 0f, parY = 0f, swayX = 0f, swayY = 0f;
    private float flashHitMarkT = 0f;

    private volatile String scoreText = "SCORE 0";
    private final String[] ammoText = new String[MAG_SIZE + 1];

    private volatile boolean fireHeld = false;
    private volatile boolean reloadRequested = false;
    private volatile boolean swipeEject = false;
    private volatile boolean swipeInsert = false;
    private volatile boolean restartRequested = false;
    private volatile boolean inputEnabled = true;
    private int firePointer = -1;
    private int swipePointer = -1;
    private float swipeStartY = 0f;

    // sensors
    private SensorManager sensorManager;
    private boolean sensorsRegistered = false;
    private int displayRotation = Surface.ROTATION_90;
    private volatile float rawPan = 0f, rawTilt = 0f;
    private float panSmooth = 0f, tiltSmooth = 0f;
    private final float[] rotMat = new float[9];
    private final float[] rotMatRemapped = new float[9];
    private final float[] orient = new float[3];
    private float lastAz = 0f, lastPitch = 0f;
    private long lastRotNs = 0L;
    private boolean haveLastRot = false;

    // geometry / assets
    private Resources res;
    private String pkg;
    private float density = 1f;
    private int sw = 0, sh = 0;
    private float cx, cy;
    private float gunX, gunY, gw, gh;
    private float fireCx, fireCy, fireR, reloadCx, reloadCy, reloadR;
    private float magLeft, magTop, slideLeft, slideTop;
    private final RectF magZoneLocal = new RectF();
    private final RectF magZone = new RectF();
    private final Matrix baseGunMatrix = new Matrix();
    private final Matrix gunInvMatrix = new Matrix();
    private Bitmap gunBmp, magBmp, slideBmp, flashBmp;
    private VX9SpriteAnimator vx9Animator;
    private volatile boolean assetsReady = false;

    private final Matrix gunMatrix = new Matrix();
    private final float[] pts = new float[2];
    private final float[] touchPts = new float[2];
    private float muzzleX, muzzleY;

    // paints (allocated once)
    private final Paint bmpPaint = new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint vignettePaint = new Paint();

    // threading
    private GameThread gameThread;
    private boolean surfaceReady = false;
    private boolean hostResumed = false;
    private boolean destroyed = false;
    private boolean useHwCanvas = Build.VERSION.SDK_INT >= 26;
    private final Random rnd = new Random();

    // services
    private SoundManager sound;
    private Vibrator vibrator;
    private boolean canVibrate = false;
    private volatile boolean sfxEnabled = true;
    private volatile boolean vibrateEnabled = true;

    // camera
    private LifecycleOwner lifecycleOwner;
    private PreviewView previewView;
    private ProcessCameraProvider cameraProvider;
    private ExecutorService analysisExecutor;
    private boolean cameraBinding = false;
    private int frameCounter = 0;
    // Reused by the single-threaded camera analyzer to avoid per-frame allocations.
    private final int[] colorVoteCounts = new int[9];
    private volatile int cameraLuma = -1;
    private volatile String cameraStatus = "";

    public LaserGameView(Context context) {
        super(context);
        init(context);
    }

    public LaserGameView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init(context);
    }

    public LaserGameView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init(context);
    }

    @SuppressWarnings("deprecation")
    private void init(Context ctx) {
        for (int i = 0; i <= MAG_SIZE; i++) ammoText[i] = i + "/" + MAG_SIZE;

        getHolder().addCallback(this);
        getHolder().setFormat(PixelFormat.TRANSLUCENT);
        setZOrderOnTop(true);
        setFocusable(true);

        res = ctx.getResources();
        pkg = ctx.getPackageName();
        density = res.getDisplayMetrics().density;

        sound = new SoundManager(ctx);

        canVibrate = ContextCompat.checkSelfPermission(ctx, Manifest.permission.VIBRATE)
                == PackageManager.PERMISSION_GRANTED;
        if (canVibrate) {
            vibrator = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            if (vibrator == null || !vibrator.hasVibrator()) canVibrate = false;
        }

        sensorManager = (SensorManager) ctx.getSystemService(Context.SENSOR_SERVICE);
        WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
        if (wm != null && wm.getDefaultDisplay() != null) {
            displayRotation = wm.getDefaultDisplay().getRotation();
        }

        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        fill.setStyle(Paint.Style.FILL);
        text.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));

        resetGame();
    }

    // =====================================================================================
    //  Multiplayer / room-sync hooks (safe to call from any thread)
    // =====================================================================================
    public void setShotListener(ShotListener listener) {
        shotListener = listener;
    }

    public void setInputEnabled(boolean enabled) {
        inputEnabled = enabled;
        if (!enabled) {
            fireHeld = false;
            firePointer = -1;
            swipePointer = -1;
        }
    }

    public void setEnemyColorMask(int mask) {
        enemyColorMask = mask;
    }

    public void setTargetPlayers(String[] namesByColor, int[] teamsByColor, int[] hpByColor) {
        targetNamesByColor = namesByColor == null ? new String[9] : namesByColor.clone();
        targetTeamsByColor = teamsByColor == null ? new int[9] : teamsByColor.clone();
        targetHpByColor = hpByColor == null ? new int[9] : hpByColor.clone();
    }

    public void setRoomHudText(String label) {
        roomHudText = label == null ? "" : label;
    }

    private volatile String boardAName = "A TEAM", boardBName = "B TEAM";
    private volatile int boardAScore = 0, boardBScore = 0;

    /** Center HUD panel: "A TEAM 1 / 0 B TEAM" (team colors) like the UI preview. */
    public void setTeamScoreboard(String aName, int aScore, String bName, int bScore) {
        boardAName = aName == null ? "A TEAM" : aName;
        boardBName = bName == null ? "B TEAM" : bName;
        boardAScore = aScore;
        boardBScore = bScore;
    }

    private volatile int remoteScore = 0;
    private volatile float pendingHp = -1f;
    private volatile float hpAfterReset = -1f;
    private volatile int respawnSecs = 0;
    private volatile String[] specNames = new String[0];
    private volatile int[] specTeams = new int[0], specHp = new int[0], specScore = new int[0];

    /** HP the next reset should start with (rejoin mid-match). */
    public void setHpAfterReset(float hp) { hpAfterReset = hp; }
    public void setRespawnSeconds(int s) { respawnSecs = Math.max(0, s); }

    /** Roster shown to an eliminated player (spectator view). */
    public void setSpectatorRows(String[] names, int[] teams, int[] hp, int[] pts) {
        specTeams = teams; specHp = hp; specScore = pts; specNames = names;
    }

    public void setRemoteScore(int newScore) {
        remoteScore = Math.max(0, newScore);
        score = remoteScore;
        scoreText = "SCORE " + score;
    }

    public void applyRemoteDamage(float dmg) {
        if (dmg > 0f) pendingRemoteDamage += dmg;
    }

    /** Host-authoritative HP; applied once, with damage effects, on the game thread. */
    public void setRemoteHp(float hp) {
        pendingHp = clamp(hp, 0f, PLAYER_MAX_HP);
    }

    public void onRemoteHitConfirmed(float normX, float normY, boolean eliminated) {
        pendingHitNormX = clamp(normX, 0f, 1f);
        pendingHitNormY = clamp(normY, 0f, 1f);
        pendingHitKill = eliminated;
        pendingHitFx = true;
    }

    public void requestMatchReset() {
        resetRequested = true;
    }

    public int getDetectedTargetColor() {
        return detectedTargetColor;
    }

    public void setSfxEnabled(boolean enabled) {
        sfxEnabled = enabled;
    }

    public void setSfxVolume(float volume) {
        if (sound != null) sound.setVolume(volume);
    }

    public void setVibrateEnabled(boolean enabled) {
        vibrateEnabled = enabled;
    }

    // =====================================================================================
    //  Host lifecycle
    // =====================================================================================
    public void onHostResume() {
        hostResumed = true;
        registerSensors();
        if (sound != null) sound.resume();
        maybeStartThread();
    }

    public void onHostPause() {
        hostResumed = false;
        unregisterSensors();
        stopThread();
        fireHeld = false;
        firePointer = -1;
        swipePointer = -1;
        if (sound != null) sound.pause();
    }

    public void onHostDestroy() {
        destroyed = true;
        hostResumed = false;
        shotListener = null;
        unregisterSensors();
        stopThread();
        stopCamera();
        if (sound != null) {
            sound.release();
            sound = null;
        }
        releaseBitmaps();
    }

    // =====================================================================================
    //  CameraX + YUV center color detection
    // =====================================================================================
    public void attachCamera(LifecycleOwner owner, PreviewView preview) {
        lifecycleOwner = owner;
        previewView = preview;
        bindCamera();
    }

    private void bindCamera() {
        if (lifecycleOwner == null || previewView == null || cameraBinding || destroyed) return;
        final Context app = getContext().getApplicationContext();
        if (ContextCompat.checkSelfPermission(app, Manifest.permission.CAMERA)
                != PackageManager.PERMISSION_GRANTED) {
            cameraStatus = "NO CAMERA PERMISSION";
            return;
        }
        cameraBinding = true;
        final ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(app);
        future.addListener(() -> {
            if (destroyed) return;
            try {
                cameraProvider = future.get();
                Preview preview = new Preview.Builder()
                        .setResolutionSelector(new ResolutionSelector.Builder()
                                .setAspectRatioStrategy(new AspectRatioStrategy(
                                        AspectRatio.RATIO_16_9, AspectRatioStrategy.FALLBACK_RULE_AUTO))
                                .build())
                        .build();
                preview.setSurfaceProvider(previewView.getSurfaceProvider());

                analysisExecutor = Executors.newSingleThreadExecutor();
                ImageAnalysis analysis = new ImageAnalysis.Builder()
                        .setResolutionSelector(new ResolutionSelector.Builder()
                                .setAspectRatioStrategy(new AspectRatioStrategy(
                                        AspectRatio.RATIO_4_3, AspectRatioStrategy.FALLBACK_RULE_AUTO))
                                .setResolutionStrategy(new ResolutionStrategy(new Size(640, 480),
                                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                                .build())
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build();
                analysis.setAnalyzer(analysisExecutor, this::analyzeFrame);

                cameraProvider.unbindAll();
                try {
                    cameraProvider.bindToLifecycle(lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis);
                } catch (Exception two) {
                    analysis.clearAnalyzer();
                    cameraProvider.unbindAll();
                    cameraProvider.bindToLifecycle(lifecycleOwner,
                            CameraSelector.DEFAULT_BACK_CAMERA, preview);
                }
                cameraStatus = "";
            } catch (Exception e) {
                cameraStatus = "CAMERA ERROR";
                cameraBinding = false;
            }
        }, ContextCompat.getMainExecutor(app));
    }

    /**
     * Samples individual pixels in the center patch and uses color voting instead of averaging
     * the whole patch. This helps a small marker remain detectable when its edges mix with the
     * surrounding camera image.
     */
    private void analyzeFrame(ImageProxy image) {
        try {
            if ((++frameCounter & 1) == 0) {
                ImageProxy.PlaneProxy[] planes = image.getPlanes();
                if (planes.length >= 3) {
                    ByteBuffer yBuf = planes[0].getBuffer();
                    ByteBuffer uBuf = planes[1].getBuffer();
                    ByteBuffer vBuf = planes[2].getBuffer();
                    int yRow = planes[0].getRowStride(), yPix = planes[0].getPixelStride();
                    int uRow = planes[1].getRowStride(), uPix = planes[1].getPixelStride();
                    int vRow = planes[2].getRowStride(), vPix = planes[2].getPixelStride();
                    int w = image.getWidth();
                    int h = image.getHeight();
                    int x0 = Math.max(0, w / 2 - 12);
                    int y0 = Math.max(0, h / 2 - 12);

                    for (int i = 0; i < colorVoteCounts.length; i++) colorVoteCounts[i] = 0;

                    int sumY = 0;
                    int samples = 0;
                    for (int y = 0; y < 24; y += 2) {
                        int py = y0 + y;
                        int uy = py >> 1;
                        for (int x = 0; x < 24; x += 2) {
                            int px = x0 + x;
                            int ux = px >> 1;
                            int yi = py * yRow + px * yPix;
                            int ui = uy * uRow + ux * uPix;
                            int vi = uy * vRow + ux * vPix;
                            if (yi < 0 || yi >= yBuf.limit()
                                    || ui < 0 || ui >= uBuf.limit()
                                    || vi < 0 || vi >= vBuf.limit()) {
                                continue;
                            }

                            int yy = yBuf.get(yi) & 0xFF;
                            int uu = (uBuf.get(ui) & 0xFF) - 128;
                            int vv = (vBuf.get(vi) & 0xFF) - 128;
                            sumY += yy;
                            samples++;

                            int r = yy + ((359 * vv) >> 8);
                            int g = yy - ((88 * uu + 183 * vv) >> 8);
                            int b = yy + ((454 * uu) >> 8);
                            r = r < 0 ? 0 : (r > 255 ? 255 : r);
                            g = g < 0 ? 0 : (g > 255 ? 255 : g);
                            b = b < 0 ? 0 : (b > 255 ? 255 : b);

                            int color = classifyTargetColor(r, g, b);
                            if (color > LanRoomManager.COLOR_NONE
                                    && color < colorVoteCounts.length) {
                                colorVoteCounts[color]++;
                            }
                        }
                    }

                    if (samples > 0) {
                        cameraLuma = sumY / samples;

                        int bestColor = LanRoomManager.COLOR_NONE;
                        int bestVotes = 0;
                        int secondVotes = 0;
                        for (int color = 1; color < colorVoteCounts.length; color++) {
                            int votes = colorVoteCounts[color];
                            if (votes > bestVotes) {
                                secondVotes = bestVotes;
                                bestVotes = votes;
                                bestColor = color;
                            } else if (votes > secondVotes) {
                                secondVotes = votes;
                            }
                        }

                        // Require a clear majority so scenery and mixed edges do not create locks.
                        boolean confident = bestVotes >= 22
                                && bestVotes >= samples * 0.20f
                                && bestVotes >= secondVotes * 1.50f;
                        int candidate = confident ? bestColor : LanRoomManager.COLOR_NONE;

                        // Keep a valid lock briefly through camera motion, but do not switch
                        // directly to a different color until that color is stable for 3 samples.
                        if (candidate == LanRoomManager.COLOR_NONE) {
                            candidateTargetColor = LanRoomManager.COLOR_NONE;
                            candidateColorFrames = 0;
                            if (detectedTargetColor != LanRoomManager.COLOR_NONE) {
                                targetMissFrames++;
                                if (targetMissFrames >= 3) {
                                    detectedTargetColor = LanRoomManager.COLOR_NONE;
                                    targetMissFrames = 0;
                                }
                            } else {
                                targetMissFrames = 0;
                            }
                        } else if (candidate == detectedTargetColor) {
                            candidateTargetColor = candidate;
                            candidateColorFrames = 0;
                            targetMissFrames = 0;
                        } else if (candidate == candidateTargetColor) {
                            candidateColorFrames++;
                            targetMissFrames = 0;
                            if (candidateColorFrames >= 3) {
                                detectedTargetColor = candidate;
                                candidateColorFrames = 0;
                            }
                        } else {
                            candidateTargetColor = candidate;
                            candidateColorFrames = 1;
                            targetMissFrames = 0;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            image.close();
        }
    }

    /** Converts one RGB pixel to the app's eight marker-color IDs without allocating an HSV array. */
    private static int classifyTargetColor(int r, int g, int b) {
        int max = Math.max(r, Math.max(g, b));
        int min = Math.min(r, Math.min(g, b));
        int delta = max - min;
        if (max < 56 || max == 0 || delta / (float) max < 0.30f) {
            return LanRoomManager.COLOR_NONE;
        }

        float hue;
        if (delta == 0) {
            hue = 0f;
        } else if (max == r) {
            hue = 60f * (((g - b) / (float) delta) % 6f);
        } else if (max == g) {
            hue = 60f * (((b - r) / (float) delta) + 2f);
        } else {
            hue = 60f * (((r - g) / (float) delta) + 4f);
        }
        if (hue < 0f) hue += 360f;

        // Skin and wood sit in the red/orange hues with moderate saturation; marker
        // colors are much more saturated, so ask for more there to avoid false locks.
        if ((hue < 45f || hue >= 345f) && delta / (float) max < 0.50f) return LanRoomManager.COLOR_NONE;

        // Boundaries are tuned around the app's actual marker colors:
        // red, orange, yellow, green, cyan, blue, purple and pink.
        if (hue < 10f || hue >= 345f) return LanRoomManager.COLOR_RED;
        if (hue < 40f) return LanRoomManager.COLOR_ORANGE;
        if (hue < 68f) return LanRoomManager.COLOR_YELLOW;
        if (hue < 165f) return LanRoomManager.COLOR_GREEN;
        if (hue < 202f) return LanRoomManager.COLOR_CYAN;
        if (hue < 250f) return LanRoomManager.COLOR_BLUE;
        if (hue < 310f) return LanRoomManager.COLOR_PURPLE;
        return LanRoomManager.COLOR_PINK;
    }

    public int getCameraLuma() {
        return cameraLuma;
    }

    private void stopCamera() {
        try {
            if (cameraProvider != null) cameraProvider.unbindAll();
        } catch (Throwable ignored) {}
        cameraProvider = null;
        if (analysisExecutor != null) {
            analysisExecutor.shutdownNow();
            analysisExecutor = null;
        }
        cameraBinding = false;
    }

    // =====================================================================================
    //  SurfaceHolder.Callback
    // =====================================================================================
    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        stopThread();
        if (width > 0 && height > 0 && (width != sw || height != sh || !assetsReady)) {
            buildAssets(width, height);
        }
        surfaceReady = true;
        maybeStartThread();
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        stopThread();
    }

    private void maybeStartThread() {
        if (gameThread != null || !surfaceReady || !hostResumed || !assetsReady || destroyed) return;
        gameThread = new GameThread();
        gameThread.start();
    }

    private void stopThread() {
        GameThread t = gameThread;
        gameThread = null;
        if (t == null) return;
        t.running = false;
        t.interrupt();
        try {
            t.join(700);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private final class GameThread extends Thread {
        volatile boolean running = true;

        GameThread() {
            super("LaserGameLoop");
        }

        @Override
        public void run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
            long prev = System.nanoTime();
            long acc = 0L;
            while (running) {
                long now = System.nanoTime();
                long frame = now - prev;
                prev = now;
                if (frame > 100_000_000L) frame = 100_000_000L;
                acc += frame;
                int steps = 0;
                while (acc >= STEP_NS && steps < 5) {
                    update(DT);
                    acc -= STEP_NS;
                    steps++;
                }
                if (steps == 5) acc = 0L;

                Canvas c = lockCanvasSafe();
                if (c != null) {
                    try {
                        render(c);
                    } finally {
                        try {
                            getHolder().getSurface().unlockCanvasAndPost(c);
                        } catch (Throwable ignored) {}
                    }
                }
                long spentMs = (System.nanoTime() - now) / 1_000_000L;
                long sleepMs = 16L - spentMs;
                if (sleepMs > 1L) {
                    try {
                        Thread.sleep(sleepMs);
                    } catch (InterruptedException e) {
                        if (!running) break;
                    }
                }
            }
        }
    }

    private Canvas lockCanvasSafe() {
        Surface s = getHolder().getSurface();
        if (s == null || !s.isValid()) return null;
        try {
            if (useHwCanvas && Build.VERSION.SDK_INT >= 26) return s.lockHardwareCanvas();
            return s.lockCanvas(null);
        } catch (Throwable t) {
            useHwCanvas = false;
            try {
                return s.lockCanvas(null);
            } catch (Throwable t2) {
                return null;
            }
        }
    }

    // =====================================================================================
    //  Sensors
    // =====================================================================================
    private void registerSensors() {
        if (sensorManager == null || sensorsRegistered) return;
        try {
            Sensor gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE);
            if (gyro != null) {
                sensorsRegistered = sensorManager.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME);
            } else {
                Sensor rv = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
                if (rv != null) {
                    haveLastRot = false;
                    sensorsRegistered = sensorManager.registerListener(this, rv, SensorManager.SENSOR_DELAY_GAME);
                }
            }
        } catch (Throwable ignored) {
            sensorsRegistered = false;
        }
    }

    private void unregisterSensors() {
        if (sensorManager != null && sensorsRegistered) {
            try {
                sensorManager.unregisterListener(this);
            } catch (Throwable ignored) {}
        }
        sensorsRegistered = false;
        rawPan = 0f;
        rawTilt = 0f;
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        float flip = (displayRotation == Surface.ROTATION_270) ? -1f : 1f;
        if (e.sensor.getType() == Sensor.TYPE_GYROSCOPE) {
            rawPan = PARALLAX_SIGN_X * flip * e.values[0];
            rawTilt = PARALLAX_SIGN_Y * flip * e.values[1];
        } else if (e.sensor.getType() == Sensor.TYPE_ROTATION_VECTOR) {
            SensorManager.getRotationMatrixFromVector(rotMat, e.values);
            int ax = SensorManager.AXIS_Y, ay = SensorManager.AXIS_MINUS_X;
            if (displayRotation == Surface.ROTATION_270) {
                ax = SensorManager.AXIS_MINUS_Y;
                ay = SensorManager.AXIS_X;
            }
            SensorManager.remapCoordinateSystem(rotMat, ax, ay, rotMatRemapped);
            SensorManager.getOrientation(rotMatRemapped, orient);
            long now = e.timestamp;
            if (haveLastRot && now > lastRotNs) {
                float dtSec = (now - lastRotNs) * 1e-9f;
                float dAz = orient[0] - lastAz;
                if (dAz > Math.PI) dAz -= 2f * (float) Math.PI;
                if (dAz < -Math.PI) dAz += 2f * (float) Math.PI;
                float dPitch = orient[1] - lastPitch;
                rawPan = PARALLAX_SIGN_X * -dAz / Math.max(dtSec, 0.001f);
                rawTilt = PARALLAX_SIGN_Y * dPitch / Math.max(dtSec, 0.001f);
            }
            lastAz = orient[0];
            lastPitch = orient[1];
            lastRotNs = now;
            haveLastRot = true;
        }
    }

    @Override
    public void onAccuracyChanged(Sensor sensor, int accuracy) {}

    // =====================================================================================
    //  Asset building
    // =====================================================================================
    private void releaseBitmaps() {
        assetsReady = false;
        recycle(gunBmp);
        recycle(magBmp);
        recycle(slideBmp);
        recycle(flashBmp);
        gunBmp = magBmp = slideBmp = flashBmp = null;
        if (vx9Animator != null) vx9Animator.release();
        vx9Animator = null;
    }

    private static void recycle(Bitmap b) {
        if (b != null && !b.isRecycled()) b.recycle();
    }

    private void buildAssets(int w, int h) {
        releaseBitmaps();
        sw = w;
        sh = h;
        cx = w * 0.5f;
        cy = h * 0.5f;

        Bitmap rawGun = decodeTrimmed("gun_body", 1280);
        float gunAsp = rawGun != null ? rawGun.getHeight() / (float) rawGun.getWidth() : FB_GUN_H_OVER_W;
        gw = Math.min(GUN_WIDTH_FRAC * w, GUN_MAX_HEIGHT_FRAC * h / gunAsp);
        gh = gw * gunAsp;
        gunX = GUN_RIGHT_FRAC * w - gw;
        gunY = GUN_BOTTOM_FRAC * h - gh;
        gunBmp = scaleOrFallback(rawGun, Math.round(gw), Math.round(gh), 0);

        Bitmap rawMag = decodeTrimmed("gun_mag", 640);
        float magAsp = rawMag != null ? rawMag.getWidth() / (float) rawMag.getHeight() : FB_MAG_W_OVER_H;
        float mh = MAG_H * gh;
        float mw = mh * magAsp;
        magBmp = scaleOrFallback(rawMag, Math.round(mw), Math.round(mh), 1);
        magLeft = MAG_CX * gw - magBmp.getWidth() / 2f;
        magTop = MAG_BOTTOM * gh - magBmp.getHeight();

        Bitmap rawSlide = decodeTrimmed("gun_slide", 1280);
        float slAsp = rawSlide != null ? rawSlide.getHeight() / (float) rawSlide.getWidth() : FB_SLIDE_H_OVER_W;
        float slW = SLIDE_W * gw;
        slideBmp = scaleOrFallback(rawSlide, Math.round(slW), Math.round(slW * slAsp), 2);
        slideLeft = SLIDE_X * gw;
        slideTop = SLIDE_Y * gh;

        Bitmap rawFlash = decodeTrimmed("muzzle_flash", 1024);
        float flAsp = rawFlash != null ? rawFlash.getHeight() / (float) rawFlash.getWidth() : FB_FLASH_H_OVER_W;
        float flW = FLASH_W * gw;
        flashBmp = scaleOrFallback(rawFlash, Math.round(flW), Math.round(flW * flAsp), 3);

        fireR = 0.115f * h;
        fireCx = w * 0.922f;
        fireCy = h * 0.78f;
        reloadR = 0.088f * h;
        reloadCx = w * 0.078f;
        reloadCy = h * 0.80f;

        magZoneLocal.set(MAGZONE_L * gw, MAGZONE_T * gh, MAGZONE_R * gw, MAGZONE_B * gh);
        baseGunMatrix.reset();
        baseGunMatrix.postRotate(GUN_BASE_ROT_DEG, RECOIL_PIV_X * gw, RECOIL_PIV_Y * gh);
        baseGunMatrix.postTranslate(gunX, gunY);
        baseGunMatrix.invert(gunInvMatrix);
        baseGunMatrix.mapRect(magZone, magZoneLocal);

        vignettePaint.setShader(new RadialGradient(cx, cy, Math.max(w, h) * 0.75f,
                new int[]{0x00FF1010, 0x00FF1010, 0xDDFF1010}, new float[]{0f, 0.45f, 1f},
                Shader.TileMode.CLAMP));

        vx9Animator = new VX9SpriteAnimator(res, pkg);
        if (vx9Animator.isAvailable()) vx9Animator.play("equip");
        assetsReady = true;
    }

    private Bitmap decodeTrimmed(String name, int maxDim) {
        int id = res.getIdentifier(name, "drawable", pkg);
        if (id == 0) return null;
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeResource(res, id, bounds);
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
            int sample = 1;
            while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxDim) sample *= 2;
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inScaled = false;
            o.inSampleSize = sample;
            o.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap raw = BitmapFactory.decodeResource(res, id, o);
            if (raw == null) return null;
            return trimTransparent(raw);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Bitmap trimTransparent(Bitmap src) {
        if (!src.hasAlpha()) return src;
        int w = src.getWidth(), h = src.getHeight();
        int[] row = new int[w];
        int minX = w, minY = h, maxX = -1, maxY = -1;
        for (int y = 0; y < h; y++) {
            src.getPixels(row, 0, w, 0, y, w, 1);
            for (int x = 0; x < w; x++) {
                if ((row[x] >>> 24) > 8) {
                    if (x < minX) minX = x;
                    if (x > maxX) maxX = x;
                    if (y < minY) minY = y;
                    if (y > maxY) maxY = y;
                }
            }
        }
        if (maxX < minX || maxY < minY) return src;
        if (minX == 0 && minY == 0 && maxX == w - 1 && maxY == h - 1) return src;
        Bitmap cropped = Bitmap.createBitmap(src, minX, minY, maxX - minX + 1, maxY - minY + 1);
        if (cropped != src) src.recycle();
        return cropped;
    }

    private Bitmap scaleOrFallback(Bitmap raw, int w, int h, int fallbackType) {
        w = Math.max(1, w);
        h = Math.max(1, h);
        if (raw != null) {
            try {
                if (raw.getWidth() == w && raw.getHeight() == h) return raw;
                Bitmap scaled = Bitmap.createScaledBitmap(raw, w, h, true);
                if (scaled != raw) raw.recycle();
                return scaled;
            } catch (Throwable ignored) {}
        }
        return makeFallback(fallbackType, w, h);
    }

    private Bitmap makeFallback(int type, int w, int h) {
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Path path = new Path();
        float W = w, H = h;
        switch (type) {
            case 0: {
                p.setStyle(Paint.Style.FILL);
                p.setColor(0xFF2A2F37);
                c.drawRoundRect(new RectF(0.03f * W, 0.20f * H, 0.93f * W, 0.46f * H), 0.03f * W, 0.03f * W, p);
                p.setColor(0xFF3C424C);
                c.drawRoundRect(new RectF(0.03f * W, 0.20f * H, 0.93f * W, 0.28f * H), 0.03f * W, 0.03f * W, p);
                path.moveTo(0.62f * W, 0.42f * H);
                path.lineTo(0.93f * W, 0.42f * H);
                path.lineTo(0.97f * W, 0.97f * H);
                path.lineTo(0.76f * W, 0.97f * H);
                path.close();
                p.setColor(0xFF22262D);
                c.drawPath(path, p);
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeWidth(0.03f * H);
                p.setColor(0xFF2A2F37);
                c.drawRoundRect(new RectF(0.36f * W, 0.44f * H, 0.66f * W, 0.68f * H), 0.03f * W, 0.03f * W, p);
                p.setColor(0xFF00E5FF);
                p.setStrokeWidth(0.02f * H);
                c.drawLine(0.15f * W, 0.40f * H, 0.80f * W, 0.35f * H, p);
                p.setStyle(Paint.Style.FILL);
                p.setShader(new RadialGradient(0.05f * W, 0.41f * H, 0.09f * H,
                        new int[]{0xFFFFFFFF, 0xFF00E5FF, 0x0000E5FF}, new float[]{0f, 0.5f, 1f},
                        Shader.TileMode.CLAMP));
                c.drawCircle(0.05f * W, 0.41f * H, 0.09f * H, p);
                p.setShader(null);
                break;
            }
            case 1: {
                p.setStyle(Paint.Style.FILL);
                p.setColor(0xFF262B33);
                c.drawRoundRect(new RectF(0.05f * W, 0.02f * H, 0.95f * W, 0.98f * H), 0.15f * W, 0.15f * W, p);
                p.setColor(0xFF00E5FF);
                c.drawRoundRect(new RectF(0.35f * W, 0.15f * H, 0.65f * W, 0.80f * H), 0.1f * W, 0.1f * W, p);
                p.setColor(0xFFE0A030);
                c.drawRect(0.25f * W, 0.03f * H, 0.75f * W, 0.07f * H, p);
                break;
            }
            case 2: {
                p.setStyle(Paint.Style.FILL);
                p.setColor(0xFF343A44);
                c.drawRoundRect(new RectF(0.02f * W, 0.35f * H, 0.98f * W, 0.85f * H), 0.04f * W, 0.04f * W, p);
                p.setColor(0xFF1C2026);
                for (int i = 0; i < 14; i++) {
                    c.drawRect((0.08f + i * 0.05f) * W, 0.28f * H, (0.105f + i * 0.05f) * W, 0.36f * H, p);
                }
                c.drawRoundRect(new RectF(0.55f * W, 0.02f * H, 0.72f * W, 0.35f * H), 0.02f * W, 0.02f * W, p);
                p.setColor(0xFF00E5FF);
                c.drawRect(0.58f * W, 0.08f * H, 0.69f * W, 0.22f * H, p);
                c.drawRect(0.10f * W, 0.55f * H, 0.80f * W, 0.60f * H, p);
                break;
            }
            case 3: {
                p.setStyle(Paint.Style.FILL);
                c.save();
                float sy = (H / 2f) / W;
                c.scale(1f, sy);
                p.setShader(new RadialGradient(W, W, W,
                        new int[]{0xFFFFFFFF, 0xCC66F0FF, 0x5500B0FF, 0x000070FF},
                        new float[]{0f, 0.18f, 0.55f, 1f}, Shader.TileMode.CLAMP));
                c.drawCircle(W, W, W, p);
                p.setShader(null);
                c.restore();
                p.setStyle(Paint.Style.STROKE);
                p.setStrokeCap(Paint.Cap.ROUND);
                p.setColor(0xCCFFFFFF);
                p.setStrokeWidth(Math.max(2f, 0.02f * H));
                float[] ang = {-0.6f, -0.3f, 0f, 0.3f, 0.6f};
                for (float a : ang) {
                    c.drawLine(W * 0.98f, H * 0.5f, W * 0.98f - (float) Math.cos(a) * W * 0.95f,
                            H * 0.5f + (float) Math.sin(a) * H * 0.9f * 0.5f, p);
                }
                break;
            }
            default:
                break;
        }
        return b;
    }

    // =====================================================================================
    //  Input
    // =====================================================================================
    private boolean inMagZone(float x, float y) {
        if (!assetsReady) return false;
        touchPts[0] = x;
        touchPts[1] = y;
        gunInvMatrix.mapPoints(touchPts);
        return magZoneLocal.contains(touchPts[0], touchPts[1]);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (!inputEnabled) return false;
        int action = e.getActionMasked();
        int idx = e.getActionIndex();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN: {
                float x = e.getX(idx), y = e.getY(idx);
                int id = e.getPointerId(idx);
                if (gameOver) {
                    restartRequested = true;
                    return true;
                }
                if (inCircle(x, y, fireCx, fireCy, fireR * 1.2f)) {
                    firePointer = id;
                    fireHeld = true;
                } else if (inCircle(x, y, reloadCx, reloadCy, reloadR * 1.25f)) {
                    reloadRequested = true;
                } else if (inMagZone(x, y)) {
                    swipePointer = id;
                    swipeStartY = y;
                }
                break;
            }
            case MotionEvent.ACTION_MOVE: {
                if (swipePointer != -1) {
                    int pi = e.findPointerIndex(swipePointer);
                    if (pi >= 0) {
                        float dy = e.getY(pi) - swipeStartY;
                        float thr = Math.max(40f * density, sh * 0.06f);
                        if (dy > thr) {
                            swipeEject = true;
                            swipePointer = -1;
                        } else if (dy < -thr) {
                            swipeInsert = true;
                            swipePointer = -1;
                        }
                    }
                }
                break;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            case MotionEvent.ACTION_CANCEL: {
                int id = e.getPointerId(idx);
                if (action == MotionEvent.ACTION_CANCEL || id == firePointer) {
                    fireHeld = false;
                    firePointer = -1;
                }
                if (action == MotionEvent.ACTION_CANCEL || id == swipePointer) {
                    swipePointer = -1;
                }
                if (action == MotionEvent.ACTION_UP) {
                    fireHeld = false;
                    firePointer = -1;
                    swipePointer = -1;
                }
                break;
            }
            default:
                break;
        }
        return true;
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    private static boolean inCircle(float x, float y, float cx, float cy, float r) {
        float dx = x - cx, dy = y - cy;
        return dx * dx + dy * dy <= r * r;
    }

    // =====================================================================================
    //  Game logic
    // =====================================================================================
    private void resetGame() {
        score = remoteScore;
        pendingHp = -1f;
        playerHp = PLAYER_MAX_HP;
        float startHp = hpAfterReset;
        hpAfterReset = -1f;
        if (startHp >= 0f && startHp < PLAYER_MAX_HP) playerHp = startHp;
        pendingRemoteDamage = 0f;
        pendingHitFx = false;
        ammo = MAG_SIZE;
        gunState = GunState.IDLE;
        if (vx9Animator != null && vx9Animator.isReady()) vx9Animator.play("idle");
        stateT = 0f;
        manualReload = false;
        fireCooldown = 0f;
        triggerReleased = true;
        recoil = 0f;
        flashT = 0f;
        magOffset = 0f;
        magAlpha = 1f;
        magRot = 0f;
        rackOffset = 0f;
        damageFlash = 0f;
        gameOver = playerHp <= 0f;
        gameOverT = 0f;
        shakeMag = 0f;
        scoreText = "SCORE " + score;
        for (int i = 0; i < MAX_PARTICLES; i++) plife[i] = 0f;
        for (int i = 0; i < MAX_TRACERS; i++) tlife[i] = 0f;
        for (int i = 0; i < MAX_MARKERS; i++) mklife[i] = 0f;
        for (int i = 0; i < MAX_RINGS; i++) rglife[i] = 0f;
        restartRequested = false;
        resetRequested = false;
        reloadRequested = false;
        swipeEject = false;
        swipeInsert = false;
    }

    private void update(float dt) {
        time += dt;

        if (resetRequested) {
            resetGame();
            return;
        }

        panSmooth += (rawPan - panSmooth) * 0.25f;
        tiltSmooth += (rawTilt - tiltSmooth) * 0.25f;
        float px = sw * 0.5f;
        parX += panSmooth * dt * px;
        parY += tiltSmooth * dt * px;
        float decay = Math.max(0f, 1f - dt * 1.4f);
        parX *= decay;
        parY *= decay;
        float lim = sw * 0.05f;
        parX = clamp(parX, -lim, lim);
        parY = clamp(parY, -lim, lim);
        swayX = -parX * 0.35f;
        swayY = -parY * 0.35f + (float) Math.sin(time * 1.7f) * 2f * density;

        float hostHp = pendingHp;
        if (hostHp >= 0f) {
            pendingHp = -1f;
            if (hostHp < playerHp) applyDamageInternal(playerHp - hostHp);
            else {
                if (gameOver && hostHp > 0f) {          // respawned by the host
                    gameOver = false;
                    gameOverT = 0f;
                    ammo = MAG_SIZE;
                    gunState = GunState.IDLE;
                    stateT = 0f;
                    manualReload = false;
                    fireCooldown = 0f;
                    triggerReleased = true;
                    fireHeld = false;
                    damageFlash = 0.6f;
                    if (sfxEnabled && sound != null) sound.play(SoundManager.MAG_IN);
                }
                playerHp = hostHp;
            }
        }

        float remoteDmg = pendingRemoteDamage;
        if (remoteDmg > 0f) {
            pendingRemoteDamage = 0f;
            applyDamageInternal(remoteDmg);
        }
        if (pendingHitFx) {
            pendingHitFx = false;
            float hx = pendingHitNormX * sw;
            float hy = pendingHitNormY * sh;
            boolean kill = pendingHitKill;
            sparkBurst(hx, hy, 14, CYAN, 340f * density);
            sparkBurst(hx, hy, 6, WHITE, 220f * density);
            flashHitMarkT = 0.18f;
            addMarker(hx, hy, kill);
            if (kill) {
                explode(hx, hy, 0.08f * sh);
                if (sfxEnabled && sound != null) sound.play(SoundManager.EXPLODE);
                vibrate(35);
                addShake(13f * density);
            } else if (sfxEnabled && sound != null) {
                sound.play(SoundManager.HIT);
            }
        }

        if (gameOver) {
            gameOverT += dt;
            if (restartRequested && gameOverT > 0.7f) {
                restartRequested = false;
                ShotListener l = shotListener;
                if (l == null) resetGame();
            }
            updateEffects(dt);
            return;
        }

        updateGun(dt);
        if (vx9Animator != null) vx9Animator.update(dt);
        updateEffects(dt);
    }

    private void applyDamageInternal(float dmg) {
        if (gameOver) return;
        playerHp = Math.max(0f, playerHp - dmg);
        damageFlash = 1f;
        addShake(10f * density);
        if (sfxEnabled && sound != null) sound.play(SoundManager.DAMAGE);
        vibrate(60);
        if (playerHp <= 0f) {
            gameOver = true;
            gameOverT = 0f;
            fireHeld = false;
            vibrate(120);
        }
    }

    private void updateGun(float dt) {
        stateT += dt;
        fireCooldown = Math.max(0f, fireCooldown - dt);
        recoil *= (float) Math.exp(-dt * 13f);
        if (recoil < 0.003f) recoil = 0f;
        flashT = Math.max(0f, flashT - dt);

        boolean reloadBtn = reloadRequested;
        reloadRequested = false;
        boolean sEject = swipeEject;
        swipeEject = false;
        boolean sInsert = swipeInsert;
        swipeInsert = false;

        switch (gunState) {
            case IDLE:
            case FIRING:
            case EMPTY: {
                if ((reloadBtn || sEject) && ammo < MAG_SIZE) {
                    beginEject(sEject && !reloadBtn);
                } else {
                    handleTrigger();
                    if (gunState == GunState.FIRING && stateT >= 0.09f) {
                        gunState = ammo > 0 ? GunState.IDLE : GunState.EMPTY;
                        stateT = 0f;
                    }
                }
                break;
            }
            case MAG_OUT: {
                if (stateT < 0.22f) {
                    magOffset = smooth(stateT / 0.22f);
                    magAlpha = 1f;
                } else {
                    float f = Math.min(1f, (stateT - 0.22f) / 0.40f);
                    magOffset = 1f + f * f * 1.6f;
                    magAlpha = 1f - f;
                    magRot = f * 25f;
                }
                if (stateT > 0.62f) {
                    if (manualReload) {
                        if (sInsert || reloadBtn || stateT > 3.0f) beginInsert();
                    } else if (stateT > 0.80f) {
                        beginInsert();
                    }
                }
                break;
            }
            case MAG_IN: {
                float t = Math.min(1f, stateT / 0.30f);
                float inv = 1f - t;
                magOffset = 1f - (1f - inv * inv * inv);
                magAlpha = 1f;
                magRot = 0f;
                if (stateT >= 0.30f) {
                    magOffset = 0f;
                    if (sfxEnabled && sound != null) sound.play(SoundManager.MAG_IN);
                    vibrate(18);
                    addShake(3f * density);
                    gunState = GunState.SLIDE_RACK;
                    if (vx9Animator != null) vx9Animator.play("rack");
                    stateT = 0f;
                    if (sfxEnabled && sound != null) sound.play(SoundManager.SLIDE);
                }
                break;
            }
            case SLIDE_RACK: {
                float u = Math.min(1f, stateT / 0.34f);
                rackOffset = u < 0.45f ? smooth(u / 0.45f) : 1f - smooth((u - 0.45f) / 0.55f);
                if (stateT >= 0.34f) {
                    rackOffset = 0f;
                    ammo = MAG_SIZE;
                    gunState = GunState.IDLE;
                    stateT = 0f;
                    triggerReleased = true;
                }
                break;
            }
            default:
                break;
        }
    }

    private void beginEject(boolean manual) {
        if (vx9Animator != null) vx9Animator.play("reload");
        gunState = GunState.MAG_OUT;
        stateT = 0f;
        manualReload = manual;
        magOffset = 0f;
        magAlpha = 1f;
        magRot = 0f;
        ammo = 0;
        if (sfxEnabled && sound != null) sound.play(SoundManager.MAG_OUT);
        vibrate(15);
        addShake(2.5f * density);
    }

    private void beginInsert() {
        gunState = GunState.MAG_IN;
        stateT = 0f;
        magOffset = 1f;
        magAlpha = 1f;
        magRot = 0f;
    }

    private void handleTrigger() {
        if (!fireHeld) {
            triggerReleased = true;
            return;
        }
        if (fireCooldown > 0f) return;
        if (ammo > 0) {
            shoot();
            triggerReleased = false;
        } else if (triggerReleased) {
            if (sfxEnabled && sound != null) sound.play(SoundManager.EMPTY);
            if (vx9Animator != null) vx9Animator.play("empty");
            vibrate(8);
            fireCooldown = 0.25f;
            triggerReleased = false;
            gunState = GunState.EMPTY;
        }
    }

    private void shoot() {
        ammo--;
        if (vx9Animator != null) vx9Animator.play(ammo <= 0 ? "empty" : "fire");
        gunState = GunState.FIRING;
        stateT = 0f;
        fireCooldown = FIRE_INTERVAL;
        recoil = 1f;
        flashT = FLASH_TIME;
        flashScale = 0.85f + rnd.nextFloat() * 0.3f;
        addShake(5f * density);
        if (sfxEnabled && sound != null) sound.play(SoundManager.LASER);
        vibrate(14);

        buildGunMatrix();
        pts[0] = MUZZLE_X * gw;
        pts[1] = MUZZLE_Y * gh;
        gunMatrix.mapPoints(pts);
        muzzleX = pts[0];
        muzzleY = pts[1];

        float aimX = cx + (rnd.nextFloat() * 2f - 1f) * 1.5f * density;
        float aimY = cy + (rnd.nextFloat() * 2f - 1f) * 1.5f * density;
        addTracer(muzzleX, muzzleY, aimX, aimY);

        int lockColor = detectedTargetColor;
        ShotListener listener = shotListener;
        if (listener != null) {
            listener.onShotFired(aimX / Math.max(1f, sw), aimY / Math.max(1f, sh), ammo, lockColor);
        }
    }

    private void updateEffects(float dt) {
        damageFlash = Math.max(0f, damageFlash - dt * 1.8f);
        flashHitMarkT = Math.max(0f, flashHitMarkT - dt);
        shakeMag *= 0.88f;
        if (shakeMag < 0.2f) {
            shakeMag = 0f;
            shakeX = 0f;
            shakeY = 0f;
        } else {
            shakeX = (rnd.nextFloat() * 2f - 1f) * shakeMag;
            shakeY = (rnd.nextFloat() * 2f - 1f) * shakeMag;
        }

        for (int i = 0; i < MAX_PARTICLES; i++) {
            if (plife[i] <= 0f) continue;
            plife[i] -= dt;
            if (plife[i] <= 0f) continue;
            ppx[i] += pvx[i] * dt;
            ppy[i] += pvy[i] * dt;
            if (ptype[i] == 2) {
                pvx[i] *= 0.96f;
                pvy[i] *= 0.96f;
            } else {
                pvx[i] *= 0.95f;
                pvy[i] = pvy[i] * 0.95f + 380f * density * dt;
            }
        }
        for (int i = 0; i < MAX_TRACERS; i++) if (tlife[i] > 0f) tlife[i] -= dt;
        for (int i = 0; i < MAX_MARKERS; i++) {
            if (mklife[i] > 0f) {
                mklife[i] -= dt;
                mky[i] -= 40f * density * dt;
            }
        }
        for (int i = 0; i < MAX_RINGS; i++) if (rglife[i] > 0f) rglife[i] -= dt;
    }

    private void addShake(float mag) {
        if (mag > shakeMag) shakeMag = mag;
    }

    private void addTracer(float x1, float y1, float x2, float y2) {
        int i = tHead;
        tHead = (tHead + 1) % MAX_TRACERS;
        tx1[i] = x1; ty1[i] = y1; tx2[i] = x2; ty2[i] = y2;
        tlife[i] = 0.12f;
    }

    private void addMarker(float x, float y, boolean kill) {
        int i = mkHead;
        mkHead = (mkHead + 1) % MAX_MARKERS;
        mkx[i] = x; mky[i] = y; mklife[i] = 0.35f; mkKill[i] = kill;
    }

    private void addRing(float x, float y, float r) {
        int i = rgHead;
        rgHead = (rgHead + 1) % MAX_RINGS;
        rgx[i] = x; rgy[i] = y; rgR[i] = r; rglife[i] = 0.45f;
    }

    private void emit(float x, float y, float vx, float vy, float life, float size, int color, int type) {
        int i = pHead;
        pHead = (pHead + 1) % MAX_PARTICLES;
        ppx[i] = x; ppy[i] = y; pvx[i] = vx; pvy[i] = vy;
        plife[i] = life; pmax[i] = life; psize[i] = size; pcolor[i] = color; ptype[i] = (byte) type;
    }

    private void sparkBurst(float x, float y, int n, int color, float speed) {
        for (int k = 0; k < n; k++) {
            float a = rnd.nextFloat() * 6.2832f;
            float s = speed * (0.3f + rnd.nextFloat() * 0.7f);
            emit(x, y, (float) Math.cos(a) * s, (float) Math.sin(a) * s,
                    0.25f + rnd.nextFloat() * 0.25f, (1.5f + rnd.nextFloat() * 2f) * density, color, 0);
        }
    }

    private void explode(float x, float y, float r) {
        addRing(x, y, r * 2.4f);
        sparkBurst(x, y, 26, ORANGE, 520f * density);
        sparkBurst(x, y, 14, RED, 360f * density);
        sparkBurst(x, y, 10, WHITE, 600f * density);
        for (int k = 0; k < 10; k++) {
            float a = rnd.nextFloat() * 6.2832f;
            float s = 120f * density * rnd.nextFloat();
            emit(x, y, (float) Math.cos(a) * s, (float) Math.sin(a) * s,
                    0.5f + rnd.nextFloat() * 0.3f, (10f + rnd.nextFloat() * 14f) * density, 0x555555, 2);
        }
        for (int k = 0; k < 8; k++) {
            float a = rnd.nextFloat() * 6.2832f;
            float s = 200f * density * (0.4f + rnd.nextFloat());
            emit(x, y, (float) Math.cos(a) * s, (float) Math.sin(a) * s,
                    0.35f, (6f + rnd.nextFloat() * 8f) * density, ORANGE, 1);
        }
    }

    @SuppressWarnings("deprecation")
    private void vibrate(int ms) {
        if (!vibrateEnabled || !canVibrate || vibrator == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                vibrator.vibrate(ms);
            }
        } catch (Throwable ignored) {}
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static float smooth(float t) {
        t = clamp(t, 0f, 1f);
        return t * t * (3f - 2f * t);
    }

    // =====================================================================================
    //  Rendering (zero allocations)
    // =====================================================================================
    private void buildGunMatrix() {
        gunMatrix.reset();
        gunMatrix.postRotate(GUN_BASE_ROT_DEG + recoil * RECOIL_ROT_DEG,
                RECOIL_PIV_X * gw, RECOIL_PIV_Y * gh);
        gunMatrix.postTranslate(gunX + recoil * RECOIL_BACK * gw + swayX,
                gunY + recoil * RECOIL_DOWN * gw + swayY);
    }

    private static int argb(int rgb, float alpha) {
        int a = (int) (255f * clamp(alpha, 0f, 1f));
        return (a << 24) | (rgb & 0xFFFFFF);
    }

    private void render(Canvas c) {
        if (!assetsReady || gunBmp == null) return;
        c.drawColor(0, PorterDuff.Mode.CLEAR);

        c.save();
        c.translate(shakeX, shakeY);
        drawTracers(c);
        drawRings(c);
        drawParticles(c);
        drawGun(c);
        drawMarkers(c);
        c.restore();

        if (inputEnabled) {
            drawHud(c);
        }

        if (damageFlash > 0.01f) {
            vignettePaint.setAlpha((int) (255f * Math.min(1f, damageFlash)));
            c.drawRect(0f, 0f, sw, sh, vignettePaint);
        }
        if (gameOver && inputEnabled) drawGameOver(c);
    }

    private void drawTracers(Canvas c) {
        stroke.setStrokeCap(Paint.Cap.ROUND);
        for (int i = 0; i < MAX_TRACERS; i++) {
            if (tlife[i] <= 0f) continue;
            float a = tlife[i] / 0.12f;
            stroke.setColor(argb(CYAN, 0.35f * a));
            stroke.setStrokeWidth(9f * density);
            c.drawLine(tx1[i], ty1[i], tx2[i], ty2[i], stroke);
            stroke.setColor(argb(0x9FF6FF, 0.8f * a));
            stroke.setStrokeWidth(4f * density);
            c.drawLine(tx1[i], ty1[i], tx2[i], ty2[i], stroke);
            stroke.setColor(argb(WHITE, a));
            stroke.setStrokeWidth(1.6f * density);
            c.drawLine(tx1[i], ty1[i], tx2[i], ty2[i], stroke);
        }
    }

    private void drawRings(Canvas c) {
        for (int i = 0; i < MAX_RINGS; i++) {
            if (rglife[i] <= 0f) continue;
            float f = 1f - rglife[i] / 0.45f;
            float r = rgR[i] * (1f - (1f - f) * (1f - f));
            fill.setColor(argb(ORANGE, 0.35f * (1f - f)));
            c.drawCircle(rgx[i], rgy[i], r * 0.8f, fill);
            stroke.setStrokeWidth((8f * (1f - f) + 1f) * density);
            stroke.setColor(argb(0xFFD060, 0.9f * (1f - f)));
            c.drawCircle(rgx[i], rgy[i], r, stroke);
        }
    }

    private void drawParticles(Canvas c) {
        for (int i = 0; i < MAX_PARTICLES; i++) {
            if (plife[i] <= 0f) continue;
            float f = plife[i] / pmax[i];
            switch (ptype[i]) {
                case 0:
                    stroke.setColor(argb(pcolor[i], f));
                    stroke.setStrokeWidth(psize[i]);
                    c.drawLine(ppx[i], ppy[i], ppx[i] - pvx[i] * 0.03f, ppy[i] - pvy[i] * 0.03f, stroke);
                    break;
                case 1:
                    fill.setColor(argb(pcolor[i], f));
                    c.drawCircle(ppx[i], ppy[i], psize[i] * f, fill);
                    break;
                default:
                    fill.setColor(argb(pcolor[i], 0.45f * f));
                    c.drawCircle(ppx[i], ppy[i], psize[i] * (1.6f - f), fill);
                    break;
            }
        }
    }

    private void drawMarkers(Canvas c) {
        for (int i = 0; i < MAX_MARKERS; i++) {
            if (mklife[i] <= 0f) continue;
            float f = mklife[i] / 0.35f;
            float s = (mkKill[i] ? 16f : 11f) * density * (1.3f - 0.3f * f);
            stroke.setStrokeWidth((mkKill[i] ? 4f : 3f) * density);
            stroke.setColor(argb(mkKill[i] ? 0xFF4040 : 0xFFFFFF, f));
            float x = mkx[i], y = mky[i];
            c.drawLine(x - s, y - s, x + s, y + s, stroke);
            c.drawLine(x - s, y + s, x + s, y - s, stroke);
        }
    }

    private void drawGun(Canvas c) {
        if (vx9Animator != null && vx9Animator.isReady()) {
            vx9Animator.draw(c, sw, sh, bmpPaint, swayX, swayY, recoil, gw);
            return;
        }
        buildGunMatrix();
        c.save();
        c.concat(gunMatrix);

        if (magAlpha > 0.02f) {
            c.save();
            float dist = magOffset * MAG_TRAVEL * gh;
            c.translate(magLeft + MAG_AX * dist, magTop + MAG_AY * dist);
            if (magRot != 0f) c.rotate(magRot, magBmp.getWidth() / 2f, magBmp.getHeight() / 2f);
            bmpPaint.setAlpha((int) (255f * magAlpha));
            c.drawBitmap(magBmp, 0f, 0f, bmpPaint);
            bmpPaint.setAlpha(255);
            c.restore();
        }

        c.drawBitmap(gunBmp, 0f, 0f, bmpPaint);

        float off = Math.max(rackOffset, recoil * 0.45f);
        float sd = off * SLIDE_TRAVEL * gw;
        c.drawBitmap(slideBmp, slideLeft + SLIDE_AX * sd, slideTop + SLIDE_AY * sd, bmpPaint);

        if (flashT > 0f) {
            float f = flashT / FLASH_TIME;
            c.save();
            c.translate(MUZZLE_X * gw, MUZZLE_Y * gh);
            c.scale(flashScale, flashScale);
            bmpPaint.setAlpha((int) (255f * Math.min(1f, f * 1.6f)));
            c.drawBitmap(flashBmp, -flashBmp.getWidth(), -flashBmp.getHeight() / 2f, bmpPaint);
            bmpPaint.setAlpha(255);
            c.restore();
        }
        c.restore();
    }

    private String stateLabel() {
        switch (gunState) {
            case MAG_OUT:    return "EJECTING";
            case MAG_IN:     return "LOADING";
            case SLIDE_RACK: return "RACKING";
            case EMPTY:      return "EMPTY";
            default:         return "READY";
        }
    }

    private void drawHud(Canvas c) {
        float u = sh / 1080f;

        int detColor = detectedTargetColor;
        boolean enemyLocked = detColor > 0 && ((enemyColorMask & (1 << detColor)) != 0);
        int ccol = enemyLocked ? 0xFFFF4D57 : 0xFF1AD1E5;

        // ---------------------------------------------------------------------
        //  Center minimalist tactical crosshair (+) matching wireframe 20666.jpg
        // ---------------------------------------------------------------------
        float arm = 0.028f * sh * (flashHitMarkT > 0f ? 1.25f : 1f);
        float gap = 0.008f * sh;
        stroke.setColor(ccol);
        stroke.setStrokeWidth(2.6f * density);
        c.drawLine(cx - arm, cy, cx - gap, cy, stroke);
        c.drawLine(cx + gap, cy, cx + arm, cy, stroke);
        c.drawLine(cx, cy - arm, cx, cy - gap, stroke);
        c.drawLine(cx, cy + gap, cx, cy + arm, stroke);
        fill.setColor(enemyLocked ? 0xFFFF4D57 : 0xFFFFFFFF);
        c.drawCircle(cx, cy, 2.2f * density, fill);

        // Subtle outer lock brackets when locked onto an enemy marker
        if (enemyLocked) {
            float br = arm * 1.45f;
            float bl = br * 0.35f;
            stroke.setStrokeWidth(2.2f * density);
            c.drawLine(cx - br, cy - br, cx - br + bl, cy - br, stroke);
            c.drawLine(cx - br, cy - br, cx - br, cy - br + bl, stroke);
            c.drawLine(cx + br, cy - br, cx + br - bl, cy - br, stroke);
            c.drawLine(cx + br, cy - br, cx + br, cy - br + bl, stroke);
            c.drawLine(cx - br, cy + br, cx - br + bl, cy + br, stroke);
            c.drawLine(cx - br, cy + br, cx - br, cy + br - bl, stroke);
            c.drawLine(cx + br, cy + br, cx + br - bl, cy + br, stroke);
            c.drawLine(cx + br, cy + br, cx + br, cy + br - bl, stroke);
        }

        text.setShadowLayer(3f * density, 0f, 1.5f * density, 0xCC000000);

        // ---------------------------------------------------------------------
        //  Top-Left: HEALTH bar with label underneath (wireframe 20666.jpg)
        // ---------------------------------------------------------------------
        float topY = 0.036f * sh;
        float barH = 0.036f * sh;
        float hpX = 0.028f * sw;
        float hpW = 0.25f * sw;

        fill.setColor(0xC80C121A);
        c.drawRoundRect(hpX, topY, hpX + hpW, topY + barH, 6f * density, 6f * density, fill);
        stroke.setColor(0xFF3A4B61);
        stroke.setStrokeWidth(1.5f * density);
        c.drawRoundRect(hpX, topY, hpX + hpW, topY + barH, 6f * density, 6f * density, stroke);

        float hpF = clamp(playerHp / PLAYER_MAX_HP, 0f, 1f);
        float pad = 3f * density;
        if (hpF > 0f) {
            fill.setColor(hpF > 0.35f ? 0xFF2CD97B : 0xFFFF4D57);
            c.drawRoundRect(hpX + pad, topY + pad,
                    hpX + pad + (hpW - pad * 2f) * hpF, topY + barH - pad,
                    4f * density, 4f * density, fill);
        }
        text.setTextAlign(Paint.Align.LEFT);
        text.setTextSize(24f * u);
        text.setColor(0xFFECF2F8);
        c.drawText("HEALTH", hpX, topY + barH + 28f * u, text);

        text.setTextAlign(Paint.Align.RIGHT);
        text.setTextSize(22f * u);
        text.setColor(gunState == GunState.EMPTY ? 0xFFFF4D57 : 0xFF94A5BA);
        c.drawText(Math.round(playerHp) + " · " + stateLabel() + " · " + score + " PTS", hpX + hpW, topY + barH + 28f * u, text);

        // ---------------------------------------------------------------------
        //  Top-Center: Scoring panel (wireframe 20666.jpg)
        // ---------------------------------------------------------------------
        String rt = roomHudText;
        boolean hasBoard = rt != null && !rt.isEmpty();
        text.setTextSize(24f * u);
        text.setTextAlign(Paint.Align.LEFT);
        String sepText = "  " + boardAScore + " / " + boardBScore + "  ";
        float wA = text.measureText(boardAName), wS = text.measureText(sepText), wB = text.measureText(boardBName);
        float scW = Math.max(0.16f * sw, wA + wS + wB + 28f * density);
        scW = Math.min(scW, 0.34f * sw);
        float scX = sw * 0.5f - scW * 0.5f;
        float scH = barH + 22f * u;
        fill.setColor(0xC80C121A);
        c.drawRoundRect(scX, topY, scX + scW, topY + scH, 6f * density, 6f * density, fill);
        stroke.setColor(0xFF35475E);
        stroke.setStrokeWidth(1.2f * density);
        c.drawRoundRect(scX, topY, scX + scW, topY + scH, 6f * density, 6f * density, stroke);

        float tx = sw * 0.5f - (wA + wS + wB) * 0.5f;
        text.setColor(0xFF1AD1E5);
        c.drawText(boardAName, tx, topY + 28f * u, text);
        text.setColor(0xFFECF2F8);
        c.drawText(sepText, tx + wA, topY + 28f * u, text);
        text.setColor(0xFFFF4D57);
        c.drawText(boardBName, tx + wA + wS, topY + 28f * u, text);

        text.setTextAlign(Paint.Align.CENTER);
        if (hasBoard) {
            text.setTextSize(17f * u);
            text.setColor(0xFF94A5BA);
            c.drawText(rt, sw * 0.5f, topY + 50f * u, text);
        }

        // ---------------------------------------------------------------------
        //  Top-Right: AMMO bar (leaves space for 42dp hamburger menu icon)
        // ---------------------------------------------------------------------
        float menuReserve = Math.max(66f * density, 0.085f * sw);
        float amW = 0.25f * sw;
        float amX = sw - menuReserve - amW;

        fill.setColor(0xC80C121A);
        c.drawRoundRect(amX, topY, amX + amW, topY + barH, 6f * density, 6f * density, fill);
        stroke.setColor(0xFF3A4B61);
        stroke.setStrokeWidth(1.5f * density);
        c.drawRoundRect(amX, topY, amX + amW, topY + barH, 6f * density, 6f * density, stroke);

        float innerW = amW - pad * 2f;
        float segGap = 2f * density;
        float segW = (innerW - segGap * (MAG_SIZE - 1)) / MAG_SIZE;
        for (int i = 0; i < MAG_SIZE; i++) {
            fill.setColor(i < ammo ? (ammo <= 4 ? 0xFFFF4D57 : 0xFF1AD1E5) : 0x26FFFFFF);
            float sx = amX + pad + i * (segW + segGap);
            c.drawRect(sx, topY + pad, sx + segW, topY + barH - pad, fill);
        }
        text.setTextAlign(Paint.Align.LEFT);
        text.setTextSize(24f * u);
        text.setColor(0xFFECF2F8);
        c.drawText("AMMO", amX, topY + barH + 28f * u, text);

        text.setTextAlign(Paint.Align.RIGHT);
        text.setTextSize(22f * u);
        text.setColor(ammo <= 4 ? 0xFFFF4D57 : 0xFF1AD1E5);
        c.drawText(ammoText[ammo], amX + amW, topY + barH + 28f * u, text);

        // ---------------------------------------------------------------------
        //  Target lock readout beneath crosshair
        // ---------------------------------------------------------------------
        if (detColor > 0 && detColor <= LanRoomManager.COLOR_PINK) {
            text.setTextAlign(Paint.Align.CENTER);
            text.setTextSize(22f * u);
            text.setColor(enemyLocked ? 0xFFFF6B70 : 0xFF8BE9FF);
            c.drawText("LOCK: " + LanRoomManager.colorName(detColor),
                    sw * 0.5f, cy + arm + 32f * u, text);

            String[] names = targetNamesByColor;
            int[] teams = targetTeamsByColor;
            int[] targetHp = targetHpByColor;
            String targetName = detColor < names.length ? names[detColor] : null;
            int targetTeam = detColor < teams.length ? teams[detColor] : 0;
            if (targetName != null && !targetName.isEmpty()) {
                String teamLabel = targetTeam == LanRoomManager.TEAM_B ? "TEAM B" : "TEAM A";
                int hp = detColor < targetHp.length ? Math.max(0, Math.min(100, targetHp[detColor])) : 0;
                String playerLabel = targetName + "  ·  " + teamLabel + "  ·  " + hp + " HP";
                text.setTextSize(22f * u);
                float labelWidth = Math.min(sw * 0.80f, text.measureText(playerLabel) + 28f * density);
                float labelY = cy + arm + 44f * u;
                float labelH = 46f * u;
                float left = sw * 0.5f - labelWidth * 0.5f;
                fill.setColor(0xE60E151E);
                c.drawRoundRect(left, labelY, left + labelWidth, labelY + labelH,
                        8f * density, 8f * density, fill);
                stroke.setColor(enemyLocked ? 0xFFFF4D57 : 0xFF2496A6);
                stroke.setStrokeWidth(1.2f * density);
                c.drawRoundRect(left, labelY, left + labelWidth, labelY + labelH,
                        8f * density, 8f * density, stroke);
                text.setColor(enemyLocked ? 0xFFFF8A8F : 0xFFECF2F8);
                c.drawText(playerLabel, sw * 0.5f, labelY + 23f * u, text);

                float barLeft = left + 12f * density;
                float barRight = left + labelWidth - 12f * density;
                float barTop = labelY + 31f * u;
                float barBottom = labelY + 38f * u;
                fill.setColor(0x66000000);
                c.drawRoundRect(barLeft, barTop, barRight, barBottom, 4f * density, 4f * density, fill);
                if (hp > 0) {
                    fill.setColor(hp > 35 ? 0xFF2CD97B : 0xFFFF4D57);
                    c.drawRoundRect(barLeft, barTop, barLeft + (barRight - barLeft) * (hp / 100f),
                            barBottom, 4f * density, 4f * density, fill);
                }
            }
        }

        // ---------------------------------------------------------------------
        //  Bottom-Left: Circular RELOAD button (wireframe 20666.jpg)
        // ---------------------------------------------------------------------
        boolean pulse = gunState == GunState.EMPTY && ((int) (time * 4f) & 1) == 0;
        fill.setColor(pulse ? 0xAA1AD1E5 : 0x6E0C121A);
        c.drawCircle(reloadCx, reloadCy, reloadR, fill);
        stroke.setColor(pulse ? 0xFFFFFFFF : 0xFF1AD1E5);
        stroke.setStrokeWidth(3f * density);
        c.drawCircle(reloadCx, reloadCy, reloadR, stroke);

        // Minimalist geometric reload arc inside circle
        float ar = reloadR * 0.30f;
        stroke.setStrokeWidth(2.4f * density);
        stroke.setColor(0xFFECF2F8);
        c.drawArc(reloadCx - ar, reloadCy - ar - 10f * u,
                reloadCx + ar, reloadCy + ar - 10f * u, -40f, 290f, false, stroke);

        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(20f * u);
        text.setColor(0xFFECF2F8);
        c.drawText("RELOAD", reloadCx, reloadCy + 28f * u, text);

        // ---------------------------------------------------------------------
        //  Bottom-Right: Circular FIRE button (wireframe 20666.jpg)
        // ---------------------------------------------------------------------
        fill.setColor(fireHeld ? 0xCCFF4D57 : 0x6A0C121A);
        c.drawCircle(fireCx, fireCy, fireR, fill);
        stroke.setColor(fireHeld ? 0xFFFFFFFF : 0xFFFF4D57);
        stroke.setStrokeWidth(3.5f * density);
        c.drawCircle(fireCx, fireCy, fireR, stroke);
        stroke.setColor(0x66FF4D57);
        stroke.setStrokeWidth(1.5f * density);
        c.drawCircle(fireCx, fireCy, fireR * 0.80f, stroke);

        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(30f * u);
        text.setColor(0xFFFFFFFF);
        c.drawText("FIRE", fireCx, fireCy + 10f * u, text);

        // Low-ammo / reload guidance prompt
        if (gunState == GunState.EMPTY && !gameOver) {
            text.setTextSize(36f * u);
            text.setColor(((int) (time * 3f) & 1) == 0 ? 0xFFFF4D57 : 0xFFFFFFFF);
            c.drawText("RELOAD!", sw * 0.5f, sh * 0.62f, text);
            text.setTextSize(22f * u);
            text.setColor(0xCCECF2F8);
            c.drawText("tap RELOAD or swipe the magazine", sw * 0.5f, sh * 0.62f + 32f * u, text);
        } else if (gunState == GunState.MAG_OUT && manualReload && stateT > 0.62f) {
            text.setTextSize(26f * u);
            text.setColor(0xFFECF2F8);
            c.drawText("swipe UP on the grip to insert a fresh cell", sw * 0.5f, sh * 0.62f, text);
        }

        String cs = cameraStatus;
        if (!cs.isEmpty()) {
            text.setTextAlign(Paint.Align.CENTER);
            text.setTextSize(24f * u);
            text.setColor(0xFFF5A623);
            c.drawText(cs, sw * 0.5f, sh * 0.95f, text);
        }

        text.clearShadowLayer();
    }

    private void drawGameOver(Canvas c) {
        float u = sh / 1080f;
        float a = Math.min(1f, gameOverT / 0.6f);
        fill.setColor(argb(0x000000, 0.55f * a));
        c.drawRect(0f, 0f, sw, sh, fill);
        text.setShadowLayer(4f * density, 0f, 1.5f * density, 0xCC000000);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(78f * u);
        text.setColor(argb(0xFF3B30, a));
        c.drawText("ELIMINATED", sw * 0.5f, sh * 0.22f, text);

        text.setTextSize(32f * u);
        if (respawnSecs > 0) {
            int left = Math.max(0, (int) Math.ceil(respawnSecs - gameOverT));
            text.setColor(argb(0x00E5FF, a));
            c.drawText("RESPAWN IN " + left, sw * 0.5f, sh * 0.30f, text);
        } else if (gameOverT > 0.7f) {
            text.setColor(argb(0x00E5FF, 0.6f + 0.4f * (float) Math.sin(time * 5f)));
            c.drawText("SPECTATING · WAITING FOR NEXT ROUND", sw * 0.5f, sh * 0.30f, text);
        }

        // Spectator roster: who is still alive and how everyone is scoring.
        String[] names = specNames;
        int[] teams = specTeams, hps = specHp, pts = specScore;
        int n = Math.min(names.length, Math.min(teams.length, Math.min(hps.length, pts.length)));
        if (n > 0 && gameOverT > 0.3f) {
            float rowH = 40f * u, panW = Math.min(sw * 0.62f, 760f * u);
            float panH = rowH * (n + 1) + 24f * u, px = sw * 0.5f - panW * 0.5f, py = sh * 0.36f;
            fill.setColor(0xB00C121A);
            c.drawRoundRect(px, py, px + panW, py + panH, 8f * density, 8f * density, fill);
            stroke.setColor(0xFF35475E);
            stroke.setStrokeWidth(1.2f * density);
            c.drawRoundRect(px, py, px + panW, py + panH, 8f * density, 8f * density, stroke);
            text.setTextSize(24f * u);
            float y = py + 12f * u + rowH * 0.75f;
            text.setColor(0xFF94A5BA);
            text.setTextAlign(Paint.Align.LEFT);
            c.drawText("PLAYER", px + 20f * u, y, text);
            text.setTextAlign(Paint.Align.RIGHT);
            c.drawText("HP", px + panW * 0.72f, y, text);
            c.drawText("PTS", px + panW - 20f * u, y, text);
            for (int i = 0; i < n; i++) {
                y += rowH;
                boolean dead = hps[i] <= 0;
                int base = teams[i] == LanRoomManager.TEAM_B ? 0xFFFF4D57 : 0xFF1AD1E5;
                text.setColor(dead ? 0xFF6B7788 : base);
                text.setTextAlign(Paint.Align.LEFT);
                c.drawText(names[i], px + 20f * u, y, text);
                text.setTextAlign(Paint.Align.RIGHT);
                c.drawText(dead ? "OUT" : String.valueOf(hps[i]), px + panW * 0.72f, y, text);
                text.setColor(dead ? 0xFF6B7788 : 0xFFECF2F8);
                c.drawText(String.valueOf(pts[i]), px + panW - 20f * u, y, text);
            }
            text.setTextAlign(Paint.Align.CENTER);
        }
        text.clearShadowLayer();
    }
}
