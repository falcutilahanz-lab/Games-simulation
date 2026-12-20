package com.example.lasertag;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.LinearGradient;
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
 * Contains: fixed-timestep game thread, CameraX lifecycle, gun state machine (IDLE/FIRING/MAG_OUT/
 * MAG_IN/SLIDE_RACK/EMPTY), layered gun sprites with pivots, VFX pools, drone AI, HUD, touch input,
 * gyroscope parallax and haptics. No allocation happens in the draw path.
 */
public class LaserGameView extends SurfaceView implements SurfaceHolder.Callback, SensorEventListener {

    // =====================================================================================
    //  TUNABLE ANCHORS / PIVOTS  (all "fractions" are relative to the scaled gun_body bitmap:
    //  x * gunWidth, y * gunHeight, origin = top-left of gun_body)
    // =====================================================================================
    /** gun_body width as a fraction of screen width (also capped by GUN_MAX_HEIGHT_FRAC). */
    public static final float GUN_WIDTH_FRAC = 0.31f;
    /** gun_body height cap as a fraction of screen height. */
    public static final float GUN_MAX_HEIGHT_FRAC = 0.42f;
    /** Right edge / bottom edge of gun_body on screen (fractions of screen size). */
    public static final float GUN_RIGHT_FRAC = 0.80f;
    public static final float GUN_BOTTOM_FRAC = 0.80f;

    /** Barrel tip (tracer origin + muzzle flash anchor). */
    public static final float MUZZLE_X = 0.04f;
    public static final float MUZZLE_Y = 0.41f;
    /** muzzle_flash width relative to gun width. Its RIGHT-CENTER edge is pinned to the muzzle. */
    public static final float FLASH_W = 0.55f;

    /** Recoil rotation pivot (roughly the shooter's grip). */
    public static final float RECOIL_PIV_X = 0.85f;
    public static final float RECOIL_PIV_Y = 0.80f;
    public static final float RECOIL_ROT_DEG = 4.5f;
    public static final float RECOIL_BACK = 0.035f;   // x kick, * gunWidth
    public static final float RECOIL_DOWN = 0.022f;   // y kick, * gunWidth

    /** gun_mag: height (x gunHeight), seated center-x, seated bottom-y, slide-out axis (deg from vertical), travel. */
    public static final float MAG_H = 0.56f;
    public static final float MAG_CX = 0.80f;
    public static final float MAG_BOTTOM = 1.00f;
    public static final float MAG_AXIS_DEG = 14f;
    public static final float MAG_TRAVEL = 0.95f;     // * gunHeight for offset 1.0

    /** gun_slide: width (x gunWidth), top-left position, rail axis (deg above horizontal), rack travel (x gunWidth). */
    public static final float SLIDE_W = 0.70f;
    public static final float SLIDE_X = 0.21f;
    public static final float SLIDE_Y = -0.15f;
    public static final float SLIDE_AXIS_DEG = 14f;
    public static final float SLIDE_TRAVEL = 0.16f;

    /** Swipe-able magazine zone (gun-local fractions; extends below the gun on purpose). */
    public static final float MAGZONE_L = 0.55f, MAGZONE_T = 0.45f, MAGZONE_R = 1.05f, MAGZONE_B = 1.60f;

    /** Gyro parallax. Flip a sign to -1 if drones/gun drift the wrong way on your device. */
    public static final float PARALLAX_SIGN_X = 1f;
    public static final float PARALLAX_SIGN_Y = 1f;

    /** Used only when a sprite PNG is missing: width/height ratios of the programmatic fallback shapes. */
    private static final float FB_GUN_H_OVER_W = 0.72f;
    private static final float FB_MAG_W_OVER_H = 0.65f;
    private static final float FB_SLIDE_H_OVER_W = 0.53f;
    private static final float FB_FLASH_H_OVER_W = 0.60f;
    private static final float FB_DRONE_H_OVER_W = 0.65f;

    // =====================================================================================
    //  Gameplay constants
    // =====================================================================================
    public enum GunState { IDLE, FIRING, MAG_OUT, MAG_IN, SLIDE_RACK, EMPTY }

    private static final int MAG_SIZE = 20;
    private static final int MAX_DRONES = 10;
    private static final int MAX_PARTICLES = 220;
    private static final int MAX_TRACERS = 6;
    private static final int MAX_MARKERS = 8;
    private static final int MAX_RINGS = 6;
    private static final float DT = 1f / 60f;
    private static final long STEP_NS = 16_666_667L;
    private static final float FIRE_INTERVAL = 0.16f;
    private static final float FLASH_TIME = 0.07f;
    private static final float DRONE_W_FRAC = 0.20f;      // drone sprite width as fraction of screen height
    private static final float AIM_ASSIST = 0.30f;        // extra hit radius, fraction of drone radius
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

    // =====================================================================================
    //  State
    // =====================================================================================
    private static final class Drone {
        boolean active, dying;
        float x, y, vx, vy, tx, ty;
        float hp, maxHp;
        float baseScale = 1f, scale = 1f, phase;
        float hitT, dieT, atkT, charge;
    }

    private final Drone[] drones = new Drone[MAX_DRONES];

    // particles (struct of arrays)
    private final float[] ppx = new float[MAX_PARTICLES], ppy = new float[MAX_PARTICLES];
    private final float[] pvx = new float[MAX_PARTICLES], pvy = new float[MAX_PARTICLES];
    private final float[] plife = new float[MAX_PARTICLES], pmax = new float[MAX_PARTICLES];
    private final float[] psize = new float[MAX_PARTICLES];
    private final int[] pcolor = new int[MAX_PARTICLES];
    private final byte[] ptype = new byte[MAX_PARTICLES];   // 0 spark line, 1 glow dot, 2 smoke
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

    private int score = 0;
    private int wave = 0;
    private float playerHp = PLAYER_MAX_HP;
    private float damageFlash = 0f;
    private float nextWaveT = 0.8f;
    private float waveBannerT = 0f;
    private boolean gameOver = false;
    private float gameOverT = 0f;
    private boolean aimingAtTarget = false;
    private float time = 0f;
    private float shakeMag = 0f, shakeX = 0f, shakeY = 0f;
    private float parX = 0f, parY = 0f, swayX = 0f, swayY = 0f;
    private float flashHitMarkT = 0f;

    private String scoreText = "SCORE 0";
    private String waveText = "WAVE 0";
    private String waveBannerText = "";
    private final String[] ammoText = new String[MAG_SIZE + 1];

    // input (written on UI thread, consumed on game thread)
    private volatile boolean fireHeld = false;
    private volatile boolean reloadRequested = false;
    private volatile boolean swipeEject = false;
    private volatile boolean swipeInsert = false;
    private volatile boolean restartRequested = false;
    private int firePointer = -1;
    private int swipePointer = -1;
    private float swipeStartY = 0f;

    // sensors
    private SensorManager sensorManager;
    private boolean sensorsRegistered = false;
    private boolean useGyro = true;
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
    private float droneW, droneH;
    private float fireCx, fireCy, fireR, reloadCx, reloadCy, reloadR;
    private float magLeft, magTop, slideLeft, slideTop;
    private final RectF magZone = new RectF();
    private Bitmap gunBmp, magBmp, slideBmp, flashBmp, droneBmp, droneHitBmp;
    private volatile boolean assetsReady = false;

    private final Matrix gunMatrix = new Matrix();
    private final float[] pts = new float[2];
    private float muzzleX, muzzleY;
    private final RectF tmpRect = new RectF();
    private final Path tmpPath = new Path();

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

    // camera
    private LifecycleOwner lifecycleOwner;
    private PreviewView previewView;
    private ProcessCameraProvider cameraProvider;
    private ExecutorService analysisExecutor;
    private boolean cameraBinding = false;
    private int frameCounter = 0;
    private volatile int cameraLuma = -1;
    private volatile String cameraStatus = "";

    // =====================================================================================
    //  Construction
    // =====================================================================================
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
        for (int i = 0; i < MAX_DRONES; i++) drones[i] = new Drone();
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
    //  Host lifecycle (called from MainActivity)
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
    //  CameraX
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
                    // Some very old devices can't run preview + analysis together: preview only.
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

    /** Low-res analysis hook (640x480). Currently samples center luma; extend for real hit detection. */
    private void analyzeFrame(ImageProxy image) {
        try {
            if ((++frameCounter & 3) == 0) {
                ImageProxy.PlaneProxy plane = image.getPlanes()[0];
                ByteBuffer buf = plane.getBuffer();
                int rowStride = plane.getRowStride();
                int pixelStride = plane.getPixelStride();
                int w = image.getWidth();
                int h = image.getHeight();
                int x0 = Math.max(0, w / 2 - 16);
                int y0 = Math.max(0, h / 2 - 16);
                int sum = 0, n = 0;
                for (int y = 0; y < 32; y += 2) {
                    for (int x = 0; x < 32; x += 2) {
                        int idx = (y0 + y) * rowStride + (x0 + x) * pixelStride;
                        if (idx >= 0 && idx < buf.limit()) {
                            sum += buf.get(idx) & 0xFF;
                            n++;
                        }
                    }
                }
                if (n > 0) cameraLuma = sum / n;
            }
        } catch (Throwable ignored) {
            // never let analysis crash the pipeline
        } finally {
            image.close();
        }
    }

    /** Average brightness (0-255) of the camera center, or -1 if unavailable. Hook for hit detection. */
    public int getCameraLuma() {
        return cameraLuma;
    }

    private void stopCamera() {
        try {
            if (cameraProvider != null) cameraProvider.unbindAll();
        } catch (Throwable ignored) {
        }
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
                        } catch (Throwable ignored) {
                        }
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
                useGyro = true;
                sensorsRegistered = sensorManager.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME);
            } else {
                Sensor rv = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
                if (rv != null) {
                    useGyro = false;
                    haveLastRot = false;
                    sensorsRegistered = sensorManager.registerListener(this, rv, SensorManager.SENSOR_DELAY_GAME);
                }
            }
        } catch (Throwable ignored) {
            sensorsRegistered = false;   // device without usable sensors: parallax simply stays at 0
        }
    }

    private void unregisterSensors() {
        if (sensorManager != null && sensorsRegistered) {
            try {
                sensorManager.unregisterListener(this);
            } catch (Throwable ignored) {
            }
        }
        sensorsRegistered = false;
        rawPan = 0f;
        rawTilt = 0f;
    }

    @Override
    public void onSensorChanged(SensorEvent e) {
        float flip = (displayRotation == Surface.ROTATION_270) ? -1f : 1f;
        if (e.sensor.getType() == Sensor.TYPE_GYROSCOPE) {
            // landscape: device X axis ~ screen vertical, device Y axis ~ screen horizontal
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
    public void onAccuracyChanged(Sensor sensor, int accuracy) {
    }

    // =====================================================================================
    //  Asset building (once per surface size) with safe loader + programmatic fallbacks
    // =====================================================================================
    private void releaseBitmaps() {
        assetsReady = false;
        recycle(gunBmp);
        recycle(magBmp);
        recycle(slideBmp);
        recycle(flashBmp);
        recycle(droneBmp);
        recycle(droneHitBmp);
        gunBmp = magBmp = slideBmp = flashBmp = droneBmp = droneHitBmp = null;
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

        // ---- gun body
        Bitmap rawGun = decodeTrimmed("gun_body", 1280);
        float gunAsp = rawGun != null ? rawGun.getHeight() / (float) rawGun.getWidth() : FB_GUN_H_OVER_W;
        gw = Math.min(GUN_WIDTH_FRAC * w, GUN_MAX_HEIGHT_FRAC * h / gunAsp);
        gh = gw * gunAsp;
        gunX = GUN_RIGHT_FRAC * w - gw;
        gunY = GUN_BOTTOM_FRAC * h - gh;
        gunBmp = scaleOrFallback(rawGun, Math.round(gw), Math.round(gh), 0);

        // ---- magazine
        Bitmap rawMag = decodeTrimmed("gun_mag", 640);
        float magAsp = rawMag != null ? rawMag.getWidth() / (float) rawMag.getHeight() : FB_MAG_W_OVER_H;
        float mh = MAG_H * gh;
        float mw = mh * magAsp;
        magBmp = scaleOrFallback(rawMag, Math.round(mw), Math.round(mh), 1);
        magLeft = MAG_CX * gw - magBmp.getWidth() / 2f;
        magTop = MAG_BOTTOM * gh - magBmp.getHeight();

        // ---- slide
        Bitmap rawSlide = decodeTrimmed("gun_slide", 1280);
        float slAsp = rawSlide != null ? rawSlide.getHeight() / (float) rawSlide.getWidth() : FB_SLIDE_H_OVER_W;
        float slW = SLIDE_W * gw;
        slideBmp = scaleOrFallback(rawSlide, Math.round(slW), Math.round(slW * slAsp), 2);
        slideLeft = SLIDE_X * gw;
        slideTop = SLIDE_Y * gh;

        // ---- muzzle flash
        Bitmap rawFlash = decodeTrimmed("muzzle_flash", 1024);
        float flAsp = rawFlash != null ? rawFlash.getHeight() / (float) rawFlash.getWidth() : FB_FLASH_H_OVER_W;
        float flW = FLASH_W * gw;
        flashBmp = scaleOrFallback(rawFlash, Math.round(flW), Math.round(flW * flAsp), 3);

        // ---- drone (+ optional drone_hit; auto-generated white flash if missing)
        Bitmap rawDrone = decodeTrimmed("drone_enemy", 768);
        float drAsp = rawDrone != null ? rawDrone.getHeight() / (float) rawDrone.getWidth() : FB_DRONE_H_OVER_W;
        droneW = DRONE_W_FRAC * h;
        droneH = droneW * drAsp;
        droneBmp = scaleOrFallback(rawDrone, Math.round(droneW), Math.round(droneH), 4);
        Bitmap rawHit = decodeTrimmed("drone_hit", 768);
        if (rawHit != null) {
            droneHitBmp = scaleOrFallback(rawHit, droneBmp.getWidth(), droneBmp.getHeight(), 5);
        } else {
            droneHitBmp = makeWhiteFlash(droneBmp);
        }

        // ---- on-screen controls
        fireR = 0.115f * h;
        fireCx = w * 0.915f;
        fireCy = h * 0.70f;
        reloadR = 0.088f * h;
        reloadCx = w * 0.085f;
        reloadCy = h * 0.74f;
        magZone.set(gunX + MAGZONE_L * gw, gunY + MAGZONE_T * gh,
                gunX + MAGZONE_R * gw, gunY + MAGZONE_B * gh);

        // ---- damage vignette shader (created once)
        vignettePaint.setShader(new RadialGradient(cx, cy, Math.max(w, h) * 0.75f,
                new int[]{0x00FF1010, 0x00FF1010, 0xDDFF1010}, new float[]{0f, 0.45f, 1f},
                Shader.TileMode.CLAMP));

        assetsReady = true;
    }

    /** Looks up res/drawable/<name> at runtime (so a missing PNG never breaks compilation), decodes
     *  it downsampled, and trims fully transparent borders. Returns null if missing or undecodable. */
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
            } catch (Throwable ignored) {
                // fall through to the fallback shape
            }
        }
        return makeFallback(fallbackType, w, h);
    }

    private Bitmap makeWhiteFlash(Bitmap src) {
        Bitmap out = Bitmap.createBitmap(src.getWidth(), src.getHeight(), Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(out);
        Paint p = new Paint(Paint.FILTER_BITMAP_FLAG);
        ColorMatrix cm = new ColorMatrix(new float[]{
                0.45f, 0.45f, 0.45f, 0, 170,
                0.45f, 0.45f, 0.45f, 0, 150,
                0.45f, 0.45f, 0.45f, 0, 140,
                0, 0, 0, 1, 0});
        p.setColorFilter(new ColorMatrixColorFilter(cm));
        c.drawBitmap(src, 0, 0, p);
        return out;
    }

    /** Programmatic stand-ins used when a PNG is missing. Types: 0 gun, 1 mag, 2 slide, 3 flash, 4 drone, 5 drone_hit. */
    private Bitmap makeFallback(int type, int w, int h) {
        Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        Path path = new Path();
        float W = w, H = h;
        switch (type) {
            case 0: { // gun body, muzzle at left, grip at right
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
            case 1: { // magazine
                p.setStyle(Paint.Style.FILL);
                p.setColor(0xFF262B33);
                c.drawRoundRect(new RectF(0.05f * W, 0.02f * H, 0.95f * W, 0.98f * H), 0.15f * W, 0.15f * W, p);
                p.setColor(0xFF00E5FF);
                c.drawRoundRect(new RectF(0.35f * W, 0.15f * H, 0.65f * W, 0.80f * H), 0.1f * W, 0.1f * W, p);
                p.setColor(0xFFE0A030);
                c.drawRect(0.25f * W, 0.03f * H, 0.75f * W, 0.07f * H, p);
                break;
            }
            case 2: { // slide / upper receiver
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
            case 3: { // muzzle flash: right-center is the origin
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
            case 4:
            case 5: { // drone
                int body = type == 5 ? 0xFFE8E0DC : 0xFF2A2D33;
                int eye = type == 5 ? 0xFFFFFFFF : 0xFFFF2A2A;
                p.setStyle(Paint.Style.STROKE);
                p.setColor(0xFF1B1D22);
                p.setStrokeWidth(0.05f * H);
                c.drawLine(0.25f * W, 0.30f * H, 0.75f * W, 0.62f * H, p);
                c.drawLine(0.75f * W, 0.30f * H, 0.25f * W, 0.62f * H, p);
                p.setStyle(Paint.Style.FILL);
                p.setColor(type == 5 ? 0xAAFFFFFF : 0x99555A66);
                c.drawOval(new RectF(0.00f * W, 0.12f * H, 0.28f * W, 0.26f * H), p);
                c.drawOval(new RectF(0.72f * W, 0.12f * H, 1.00f * W, 0.26f * H), p);
                c.drawOval(new RectF(0.00f * W, 0.56f * H, 0.28f * W, 0.70f * H), p);
                c.drawOval(new RectF(0.72f * W, 0.56f * H, 1.00f * W, 0.70f * H), p);
                p.setColor(body);
                c.drawOval(new RectF(0.28f * W, 0.20f * H, 0.72f * W, 0.74f * H), p);
                p.setShader(new RadialGradient(0.5f * W, 0.47f * H, 0.14f * H,
                        new int[]{0xFFFFFFFF, eye, 0x00FF0000}, new float[]{0f, 0.5f, 1f},
                        Shader.TileMode.CLAMP));
                c.drawCircle(0.5f * W, 0.47f * H, 0.14f * H, p);
                p.setShader(null);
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
    @Override
    public boolean onTouchEvent(MotionEvent e) {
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
                } else if (magZone.contains(x, y)) {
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
    //  Game logic (runs on the game thread at a fixed 60 Hz step)
    // =====================================================================================
    private void resetGame() {
        score = 0;
        wave = 0;
        playerHp = PLAYER_MAX_HP;
        ammo = MAG_SIZE;
        gunState = GunState.IDLE;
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
        nextWaveT = 0.8f;
        waveBannerT = 0f;
        gameOver = false;
        gameOverT = 0f;
        shakeMag = 0f;
        scoreText = "SCORE 0";
        waveText = "WAVE 0";
        for (Drone d : drones) {
            d.active = false;
            d.dying = false;
        }
        for (int i = 0; i < MAX_PARTICLES; i++) plife[i] = 0f;
        for (int i = 0; i < MAX_TRACERS; i++) tlife[i] = 0f;
        for (int i = 0; i < MAX_MARKERS; i++) mklife[i] = 0f;
        for (int i = 0; i < MAX_RINGS; i++) rglife[i] = 0f;
        restartRequested = false;
        reloadRequested = false;
        swipeEject = false;
        swipeInsert = false;
    }

    private void update(float dt) {
        time += dt;

        // ---- sensors -> smoothed parallax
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

        if (gameOver) {
            gameOverT += dt;
            if (restartRequested && gameOverT > 0.7f) resetGame();
            restartRequested = false;
            updateEffects(dt);
            return;
        }

        updateGun(dt);
        updateDrones(dt);
        updateWaves(dt);
        updateEffects(dt);
        updateAimFlag();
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
                magOffset = 1f - (1f - inv * inv * inv);   // ease-out cubic: 1 -> 0
                magAlpha = 1f;
                magRot = 0f;
                if (stateT >= 0.30f) {
                    magOffset = 0f;
                    if (sound != null) sound.play(SoundManager.MAG_IN);
                    vibrate(18);
                    addShake(3f * density);
                    gunState = GunState.SLIDE_RACK;
                    stateT = 0f;
                    if (sound != null) sound.play(SoundManager.SLIDE);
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
        gunState = GunState.MAG_OUT;
        stateT = 0f;
        manualReload = manual;
        magOffset = 0f;
        magAlpha = 1f;
        magRot = 0f;
        ammo = 0;   // the spent cell leaves with its remaining charge
        if (sound != null) sound.play(SoundManager.MAG_OUT);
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
            if (sound != null) sound.play(SoundManager.EMPTY);
            vibrate(8);
            fireCooldown = 0.25f;
            triggerReleased = false;
            gunState = GunState.EMPTY;
        }
    }

    private void shoot() {
        ammo--;
        gunState = GunState.FIRING;
        stateT = 0f;
        fireCooldown = FIRE_INTERVAL;
        recoil = 1f;
        flashT = FLASH_TIME;
        flashScale = 0.85f + rnd.nextFloat() * 0.3f;
        addShake(5f * density);
        if (sound != null) sound.play(SoundManager.LASER);
        vibrate(14);

        buildGunMatrix();
        pts[0] = MUZZLE_X * gw;
        pts[1] = MUZZLE_Y * gh;
        gunMatrix.mapPoints(pts);
        muzzleX = pts[0];
        muzzleY = pts[1];

        float aimX = cx + (rnd.nextFloat() * 2f - 1f) * 1.5f * density;
        float aimY = cy + (rnd.nextFloat() * 2f - 1f) * 1.5f * density;
        float endX = aimX, endY = aimY;

        Drone hit = findTarget(aimX, aimY, 1f);
        if (hit != null) {
            float sx = hit.x + parX, sy = hit.y + parY;
            float r = droneR(hit);
            float dx = aimX - sx, dy = aimY - sy;
            float dist = (float) Math.sqrt(dx * dx + dy * dy);
            float maxD = r * 0.8f;
            if (dist > maxD && dist > 0.001f) {
                endX = sx + dx / dist * maxD;
                endY = sy + dy / dist * maxD;
            }
            hit.hp -= 1f;
            hit.hitT = 0.14f;
            sparkBurst(endX, endY, 14, CYAN, 340f * density);
            sparkBurst(endX, endY, 6, WHITE, 220f * density);
            flashHitMarkT = 0.18f;
            if (hit.hp <= 0f) {
                hit.dying = true;
                hit.dieT = 0f;
                score += 100;
                explode(sx, sy, r);
                addMarker(endX, endY, true);
                if (sound != null) sound.play(SoundManager.EXPLODE);
                vibrate(35);
                addShake(13f * density);
            } else {
                score += 10;
                addMarker(endX, endY, false);
                if (sound != null) sound.play(SoundManager.HIT);
            }
            scoreText = "SCORE " + score;
        }
        addTracer(muzzleX, muzzleY, endX, endY);
    }

    private float droneR(Drone d) {
        return droneW * 0.5f * d.scale * 0.60f;
    }

    private Drone findTarget(float ax, float ay, float radiusMul) {
        Drone best = null;
        float bestD = Float.MAX_VALUE;
        for (int i = 0; i < MAX_DRONES; i++) {
            Drone d = drones[i];
            if (!d.active || d.dying) continue;
            float sx = d.x + parX, sy = d.y + parY;
            float r = droneR(d) * (1f + AIM_ASSIST) * radiusMul;
            float dx = ax - sx, dy = ay - sy;
            float dist2 = dx * dx + dy * dy;
            if (dist2 <= r * r && dist2 < bestD) {
                bestD = dist2;
                best = d;
            }
        }
        return best;
    }

    private void updateAimFlag() {
        aimingAtTarget = findTarget(cx, cy, 1.25f) != null;
    }

    private void updateDrones(float dt) {
        float speed = sh * (0.12f + 0.01f * wave);
        for (int i = 0; i < MAX_DRONES; i++) {
            Drone d = drones[i];
            if (!d.active) continue;
            if (d.dying) {
                d.dieT += dt;
                if (d.dieT >= 0.35f) {
                    d.active = false;
                    d.dying = false;
                }
                continue;
            }
            d.phase += dt * 2f;
            d.scale = d.baseScale * (1f + 0.06f * (float) Math.sin(d.phase * 1.3f));
            d.hitT = Math.max(0f, d.hitT - dt);

            float dx = d.tx - d.x, dy = d.ty - d.y;
            float dist = (float) Math.sqrt(dx * dx + dy * dy);
            if (dist < 40f * density) {
                pickWaypoint(d);
            } else {
                float dvx = dx / dist * speed, dvy = dy / dist * speed;
                float k = Math.min(1f, dt * 2.2f);
                d.vx += (dvx - d.vx) * k;
                d.vy += (dvy - d.vy) * k;
            }
            d.x += d.vx * dt;
            d.y += d.vy * dt;

            d.atkT -= dt;
            d.charge = d.atkT < 0.7f ? 1f - Math.max(0f, d.atkT) / 0.7f : 0f;
            if (d.atkT <= 0f) {
                d.atkT = Math.max(1.4f, (2.6f + rnd.nextFloat() * 2.4f) / (1f + 0.06f * wave));
                d.charge = 0f;
                damagePlayer(5f + wave);
                if (gameOver) return;
            }
        }
    }

    private void pickWaypoint(Drone d) {
        d.tx = sw * (0.10f + 0.80f * rnd.nextFloat());
        d.ty = sh * (0.12f + 0.40f * rnd.nextFloat());
    }

    private void damagePlayer(float dmg) {
        playerHp = Math.max(0f, playerHp - dmg);
        damageFlash = 1f;
        addShake(10f * density);
        if (sound != null) sound.play(SoundManager.DAMAGE);
        vibrate(60);
        if (playerHp <= 0f) {
            gameOver = true;
            gameOverT = 0f;
            fireHeld = false;
            vibrate(120);
        }
    }

    private void updateWaves(float dt) {
        waveBannerT = Math.max(0f, waveBannerT - dt);
        int alive = 0;
        for (Drone d : drones) if (d.active) alive++;
        if (alive == 0) {
            nextWaveT -= dt;
            if (nextWaveT <= 0f) {
                wave++;
                spawnWave();
                waveText = "WAVE " + wave;
                waveBannerText = "WAVE " + wave;
                waveBannerT = 2f;
                nextWaveT = 2f;
            }
        } else {
            nextWaveT = 2f;
        }
    }

    private void spawnWave() {
        int n = Math.min(MAX_DRONES, 2 + wave);
        float hp = 2f + (wave / 3);
        for (int i = 0; i < n; i++) {
            Drone d = drones[i];
            d.active = true;
            d.dying = false;
            d.x = rnd.nextBoolean() ? -droneW : sw + droneW;
            d.y = sh * (0.10f + 0.30f * rnd.nextFloat());
            d.vx = 0f;
            d.vy = 0f;
            d.hp = hp;
            d.maxHp = hp;
            d.baseScale = 0.85f + 0.3f * rnd.nextFloat();
            d.scale = d.baseScale;
            d.phase = rnd.nextFloat() * 6.28f;
            d.hitT = 0f;
            d.dieT = 0f;
            d.atkT = 2.5f + rnd.nextFloat() * 3f;
            d.charge = 0f;
            pickWaypoint(d);
        }
    }

    // ---------------------------------------------------------------- effects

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
        tx1[i] = x1;
        ty1[i] = y1;
        tx2[i] = x2;
        ty2[i] = y2;
        tlife[i] = 0.12f;
    }

    private void addMarker(float x, float y, boolean kill) {
        int i = mkHead;
        mkHead = (mkHead + 1) % MAX_MARKERS;
        mkx[i] = x;
        mky[i] = y;
        mklife[i] = 0.35f;
        mkKill[i] = kill;
    }

    private void addRing(float x, float y, float r) {
        int i = rgHead;
        rgHead = (rgHead + 1) % MAX_RINGS;
        rgx[i] = x;
        rgy[i] = y;
        rgR[i] = r;
        rglife[i] = 0.45f;
    }

    private void emit(float x, float y, float vx, float vy, float life, float size, int color, int type) {
        int i = pHead;
        pHead = (pHead + 1) % MAX_PARTICLES;
        ppx[i] = x;
        ppy[i] = y;
        pvx[i] = vx;
        pvy[i] = vy;
        plife[i] = life;
        pmax[i] = life;
        psize[i] = size;
        pcolor[i] = color;
        ptype[i] = (byte) type;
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
        if (!canVibrate || vibrator == null) return;
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE));
            } else {
                vibrator.vibrate(ms);
            }
        } catch (Throwable ignored) {
        }
    }

    private static float clamp(float v, float lo, float hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }

    private static float smooth(float t) {
        t = clamp(t, 0f, 1f);
        return t * t * (3f - 2f * t);
    }

    // =====================================================================================
    //  Rendering (no allocations)
    // =====================================================================================
    private void buildGunMatrix() {
        gunMatrix.reset();
        gunMatrix.postRotate(recoil * RECOIL_ROT_DEG, RECOIL_PIV_X * gw, RECOIL_PIV_Y * gh);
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
        drawDrones(c);
        drawTracers(c);
        drawRings(c);
        drawParticles(c);
        drawGun(c);
        drawMarkers(c);
        c.restore();

        drawHud(c);

        if (damageFlash > 0.01f) {
            vignettePaint.setAlpha((int) (255f * Math.min(1f, damageFlash)));
            c.drawRect(0f, 0f, sw, sh, vignettePaint);
        }
        if (gameOver) drawGameOver(c);
    }

    private void drawDrones(Canvas c) {
        for (int i = 0; i < MAX_DRONES; i++) {
            Drone d = drones[i];
            if (!d.active) continue;
            float sx = d.x + parX;
            float sy = d.y + parY + (float) Math.sin(d.phase) * 5f * density;
            float s = d.scale;
            float alpha = 1f;
            if (d.dying) {
                float f = d.dieT / 0.35f;
                s *= 1f + f * 0.6f;
                alpha = 1f - f;
            }
            float hw = droneW * s * 0.5f, hh = droneH * s * 0.5f;

            if (d.charge > 0f && !d.dying) {
                float r = droneR(d) * (1.9f - 0.6f * d.charge);
                stroke.setStrokeWidth(3f * density);
                stroke.setColor(argb(RED, 0.25f + 0.75f * d.charge));
                c.drawCircle(sx, sy, r, stroke);
                fill.setColor(argb(RED, 0.18f * d.charge));
                c.drawCircle(sx, sy, r, fill);
            }

            tmpRect.set(sx - hw, sy - hh, sx + hw, sy + hh);
            bmpPaint.setAlpha((int) (255f * alpha));
            c.drawBitmap(d.hitT > 0f ? droneHitBmp : droneBmp, null, tmpRect, bmpPaint);
            bmpPaint.setAlpha(255);

            if (!d.dying) {
                float bw = droneW * s * 0.55f, bh = 5f * density;
                float bx = sx - bw / 2f, by = sy - hh - 10f * density;
                fill.setColor(0xAA000000);
                c.drawRect(bx - 1f, by - 1f, bx + bw + 1f, by + bh + 1f, fill);
                fill.setColor(0xFFFF3B30);
                c.drawRect(bx, by, bx + bw * (d.hp / d.maxHp), by + bh, fill);
            }
        }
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
        buildGunMatrix();
        c.save();
        c.concat(gunMatrix);

        // 1) magazine (behind the body so it slides out of the grip)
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

        // 2) gun body
        c.drawBitmap(gunBmp, 0f, 0f, bmpPaint);

        // 3) slide (blowback on every shot + full rack during reload)
        float off = Math.max(rackOffset, recoil * 0.45f);
        float sd = off * SLIDE_TRAVEL * gw;
        c.drawBitmap(slideBmp, slideLeft + SLIDE_AX * sd, slideTop + SLIDE_AY * sd, bmpPaint);

        // 4) muzzle flash, right-center pinned to the barrel tip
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

        // ---- crosshair
        int ccol = aimingAtTarget ? 0xFFFF3B30 : 0xFF00E5FF;
        float r1 = 0.024f * sh * (flashHitMarkT > 0f ? 1.25f : 1f);
        stroke.setColor(ccol);
        stroke.setStrokeWidth(2.5f * density);
        c.drawCircle(cx, cy, r1, stroke);
        float t0 = r1 * 0.55f, t1 = r1 * 1.6f;
        c.drawLine(cx - t1, cy, cx - t0, cy, stroke);
        c.drawLine(cx + t0, cy, cx + t1, cy, stroke);
        c.drawLine(cx, cy - t1, cx, cy - t0, stroke);
        c.drawLine(cx, cy + t0, cx, cy + t1, stroke);
        fill.setColor(ccol);
        c.drawCircle(cx, cy, 2.5f * density, fill);

        // ---- player HP bar (top-left)
        float bx = 0.03f * sw, by = 0.05f * sh, bw = 0.22f * sw, bh = 0.03f * sh;
        text.setTextAlign(Paint.Align.LEFT);
        text.setTextSize(30f * u);
        text.setColor(0xFFFFFFFF);
        c.drawText("HP", bx, by - 6f * density, text);
        fill.setColor(0x88000000);
        c.drawRoundRect(bx - 3, by - 3, bx + bw + 3, by + bh + 3, 8f, 8f, fill);
        float hpF = playerHp / PLAYER_MAX_HP;
        fill.setColor(hpF > 0.35f ? 0xFF00E5FF : 0xFFFF3B30);
        if (hpF > 0f) c.drawRoundRect(bx, by, bx + bw * hpF, by + bh, 6f, 6f, fill);

        // ---- wave + score (top-center / top-right)
        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(38f * u);
        text.setColor(0xFF00E5FF);
        c.drawText(waveText, sw * 0.5f, 0.075f * sh, text);
        text.setTextAlign(Paint.Align.RIGHT);
        text.setColor(0xFFFFFFFF);
        c.drawText(scoreText, sw * 0.97f, 0.075f * sh, text);

        // ---- ammo pips + count (top-right, under score)
        float pipW = 0.011f * sw, pipH = 0.03f * sh, gap = 0.004f * sw;
        float total = MAG_SIZE * (pipW + gap) - gap;
        float px0 = sw * 0.97f - total;
        float py0 = 0.095f * sh;
        for (int i = 0; i < MAG_SIZE; i++) {
            fill.setColor(i < ammo ? 0xFF00E5FF : 0x44FFFFFF);
            float x = px0 + i * (pipW + gap);
            c.drawRect(x, py0, x + pipW, py0 + pipH, fill);
        }
        text.setTextSize(30f * u);
        text.setColor(ammo <= 4 ? 0xFFFF3B30 : 0xFFFFFFFF);
        c.drawText(ammoText[ammo], sw * 0.97f, py0 + pipH + 34f * u, text);

        // ---- gun state label
        text.setTextAlign(Paint.Align.LEFT);
        text.setTextSize(26f * u);
        text.setColor(gunState == GunState.EMPTY ? 0xFFFF3B30 : 0xAAFFFFFF);
        c.drawText(stateLabel(), bx, by + bh + 36f * u, text);

        // ---- fire button
        fill.setColor(fireHeld ? 0x99FF3B30 : 0x55FF3B30);
        c.drawCircle(fireCx, fireCy, fireR, fill);
        stroke.setColor(0xFFFF6B60);
        stroke.setStrokeWidth(4f * density);
        c.drawCircle(fireCx, fireCy, fireR, stroke);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(34f * u);
        text.setColor(0xFFFFFFFF);
        c.drawText("FIRE", fireCx, fireCy + 12f * u, text);

        // ---- reload button
        boolean pulse = gunState == GunState.EMPTY && ((int) (time * 4f) & 1) == 0;
        fill.setColor(pulse ? 0xAA00E5FF : 0x5500E5FF);
        c.drawCircle(reloadCx, reloadCy, reloadR, fill);
        stroke.setColor(0xFF66F0FF);
        stroke.setStrokeWidth(3.5f * density);
        c.drawCircle(reloadCx, reloadCy, reloadR, stroke);
        text.setTextSize(24f * u);
        c.drawText("RELOAD", reloadCx, reloadCy + 9f * u, text);

        // ---- reload hint
        if (gunState == GunState.EMPTY && !gameOver) {
            text.setTextSize(40f * u);
            text.setColor(((int) (time * 3f) & 1) == 0 ? 0xFFFF3B30 : 0xFFFFFFFF);
            c.drawText("RELOAD!", sw * 0.5f, sh * 0.62f, text);
            text.setTextSize(24f * u);
            text.setColor(0xCCFFFFFF);
            c.drawText("tap RELOAD or swipe the magazine", sw * 0.5f, sh * 0.62f + 36f * u, text);
        } else if (gunState == GunState.MAG_OUT && manualReload && stateT > 0.62f) {
            text.setTextSize(28f * u);
            text.setColor(0xFFFFFFFF);
            c.drawText("swipe UP on the grip to insert a fresh cell", sw * 0.5f, sh * 0.62f, text);
        }

        // ---- wave banner
        if (waveBannerT > 0f) {
            float a = Math.min(1f, waveBannerT / 0.6f);
            text.setTextAlign(Paint.Align.CENTER);
            text.setTextSize(84f * u);
            text.setColor(argb(0x00E5FF, a));
            c.drawText(waveBannerText, sw * 0.5f, sh * 0.30f, text);
        }

        // ---- camera status
        String cs = cameraStatus;
        if (!cs.isEmpty()) {
            text.setTextAlign(Paint.Align.CENTER);
            text.setTextSize(28f * u);
            text.setColor(0xFFFFB020);
            c.drawText(cs, sw * 0.5f, sh * 0.95f, text);
        }
    }

    private void drawGameOver(Canvas c) {
        float u = sh / 1080f;
        float a = Math.min(1f, gameOverT / 0.6f);
        fill.setColor(argb(0x000000, 0.6f * a));
        c.drawRect(0f, 0f, sw, sh, fill);
        text.setTextAlign(Paint.Align.CENTER);
        text.setTextSize(96f * u);
        text.setColor(argb(0xFF3B30, a));
        c.drawText("SYSTEM DOWN", sw * 0.5f, sh * 0.42f, text);
        text.setTextSize(44f * u);
        text.setColor(argb(0xFFFFFF, a));
        c.drawText(scoreText + "   " + waveText, sw * 0.5f, sh * 0.54f, text);
        if (gameOverT > 0.7f) {
            text.setTextSize(34f * u);
            text.setColor(argb(0x00E5FF, 0.6f + 0.4f * (float) Math.sin(time * 5f)));
            c.drawText("TAP TO RESTART", sw * 0.5f, sh * 0.66f, text);
        }
    }
}
