package com.example.lasertag;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.TextView;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.view.PreviewView;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import java.util.List;
import java.util.Map;

/**
 * Hosts the live camera preview, Canvas game overlay, and zero-dependency local Wi-Fi/hotspot
 * 4-letter room lobby.
 */
public class MainActivity extends AppCompatActivity implements LanRoomManager.Listener {

    private PreviewView previewView;
    private LaserGameView gameView;
    private View permissionPanel;
    private TextView permBody;
    private Button btnRetry;
    private Button btnSettings;

    // Lobby UI
    private View lobbyPanel;
    private View menuGroup;
    private View joinGroup;
    private View roomGroup;
    private View settingsGroup;
    private Button btnToggleHitMode;
    private Button btnToggleDamage;
    private Button btnToggleSfx;
    private Button btnToggleVib;
    private TextView tvLobbyStatus;
    private TextView tvRoomCode;
    private TextView tvRoomPlayers;
    private EditText etPlayerName;
    private EditText etRoomCode;
    private EditText etHostIp;
    private Button btnStartMatch;
    private Button btnLeaveMatch;
    private Button btnColorCyan, btnColorRed, btnColorGreen, btnColorYellow;
    private TextView tvMyColor;
    private boolean practiceMode = false;
    /** Colors 1..4 -> bits 1..4 (RED, GREEN, CYAN, YELLOW). Practice mode treats every color as a target. */
    private static final int ALL_COLORS_MASK = (1 << LanRoomManager.COLOR_RED)
            | (1 << LanRoomManager.COLOR_GREEN)
            | (1 << LanRoomManager.COLOR_CYAN)
            | (1 << LanRoomManager.COLOR_YELLOW);

    private LanRoomManager roomManager;
    private boolean cameraAttached = false;
    private boolean askedOnce = false;
    private boolean inMatch = false;
    private boolean sfxEnabled = true;
    private boolean vibrateEnabled = true;
    private boolean requireColorMatch = true;
    private int shotDamage = 25;
    private AlertDialog pauseDialog;

    private final ActivityResultLauncher<String[]> permissionLauncher =
            registerForActivityResult(new ActivityResultContracts.RequestMultiplePermissions(),
                    this::onPermissionResult);

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        setContentView(R.layout.activity_main);

        previewView = findViewById(R.id.previewView);
        previewView.setImplementationMode(PreviewView.ImplementationMode.COMPATIBLE);
        previewView.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        gameView = findViewById(R.id.gameView);
        permissionPanel = findViewById(R.id.permissionPanel);
        permBody = findViewById(R.id.permBody);
        btnRetry = findViewById(R.id.btnRetry);
        btnSettings = findViewById(R.id.btnSettings);

        lobbyPanel = findViewById(R.id.lobbyPanel);
        menuGroup = findViewById(R.id.menuGroup);
        joinGroup = findViewById(R.id.joinGroup);
        roomGroup = findViewById(R.id.roomGroup);
        settingsGroup = findViewById(R.id.settingsGroup);
        btnToggleHitMode = findViewById(R.id.btnToggleHitMode);
        btnToggleDamage = findViewById(R.id.btnToggleDamage);
        btnToggleSfx = findViewById(R.id.btnToggleSfx);
        btnToggleVib = findViewById(R.id.btnToggleVib);
        tvLobbyStatus = findViewById(R.id.tvLobbyStatus);
        tvRoomCode = findViewById(R.id.tvRoomCode);
        tvRoomPlayers = findViewById(R.id.tvRoomPlayers);
        etPlayerName = findViewById(R.id.etPlayerName);
        etRoomCode = findViewById(R.id.etRoomCode);
        etHostIp = findViewById(R.id.etHostIp);
        btnStartMatch = findViewById(R.id.btnStartMatch);
        btnLeaveMatch = findViewById(R.id.btnLeaveMatch);
        btnColorCyan = findViewById(R.id.btnColorCyan);
        btnColorRed = findViewById(R.id.btnColorRed);
        btnColorGreen = findViewById(R.id.btnColorGreen);
        btnColorYellow = findViewById(R.id.btnColorYellow);
        tvMyColor = findViewById(R.id.tvMyColor);
        btnColorCyan.setOnClickListener(v -> roomManager.requestColor(LanRoomManager.COLOR_CYAN));
        btnColorRed.setOnClickListener(v -> roomManager.requestColor(LanRoomManager.COLOR_RED));
        btnColorGreen.setOnClickListener(v -> roomManager.requestColor(LanRoomManager.COLOR_GREEN));
        btnColorYellow.setOnClickListener(v -> roomManager.requestColor(LanRoomManager.COLOR_YELLOW));

        roomManager = new LanRoomManager(this);
        loadSavedSettings();
        gameView.setShotListener((normAimX, normAimY, ammoRemaining, detectedColor) -> {
            if (roomManager != null && roomManager.isActive()) {
                roomManager.sendShot(detectedColor);
            } else if (practiceMode && detectedColor > 0) {
                gameView.onRemoteHitConfirmed(0.5f, 0.5f, false); // solo test: show hit feedback
            }
        });

        btnRetry.setOnClickListener(v -> requestPermissions());
        btnSettings.setOnClickListener(v -> {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        });

        findViewById(R.id.btnHostRoom).setOnClickListener(v -> {
            practiceMode = false;
            showRoomGroup(true);
            roomManager.hostRoom(getNameInput());
        });

        findViewById(R.id.btnOpenJoin).setOnClickListener(v -> {
            menuGroup.setVisibility(View.GONE);
            joinGroup.setVisibility(View.VISIBLE);
            roomGroup.setVisibility(View.GONE);
            settingsGroup.setVisibility(View.GONE);
            tvLobbyStatus.setText("Enter the 4-letter code from the host phone");
        });

        findViewById(R.id.btnJoinBack).setOnClickListener(v -> showMenuGroup());

        findViewById(R.id.btnConnect).setOnClickListener(v -> {
            practiceMode = false;
            roomManager.joinRoom(
                    etRoomCode.getText().toString(),
                    getNameInput(),
                    etHostIp.getText().toString()
            );
        });

        findViewById(R.id.btnPractice).setOnClickListener(v -> {
            roomManager.close();
            practiceMode = true;
            gameView.setEnemyColorMask(ALL_COLORS_MASK); // any badge color counts as a target
            gameView.setRoomHudText("PRACTICE");
            enterMatch();
        });

        findViewById(R.id.btnSettingsOpen).setOnClickListener(v -> {
            menuGroup.setVisibility(View.GONE);
            joinGroup.setVisibility(View.GONE);
            roomGroup.setVisibility(View.GONE);
            settingsGroup.setVisibility(View.VISIBLE);
            tvLobbyStatus.setText("Choose hit detection & match options");
        });

        findViewById(R.id.btnSettingsBack).setOnClickListener(v -> showMenuGroup());

        btnToggleHitMode.setOnClickListener(v -> {
            requireColorMatch = !requireColorMatch;
            roomManager.setRequireColorMatch(requireColorMatch);
            tvLobbyStatus.setText("Hit mode is decided by the room HOST");
            btnToggleHitMode.setText(requireColorMatch ? "HIT: COLOR BADGE" : "HIT: FREE TEST");
            saveSettings();
        });

        btnToggleDamage.setOnClickListener(v -> {
            if (shotDamage == 25) shotDamage = 50;
            else if (shotDamage == 50) shotDamage = 20;
            else shotDamage = 25;
            roomManager.setShotDamage(shotDamage);
            btnToggleDamage.setText("DMG: " + shotDamage);
            saveSettings();
        });

        btnToggleSfx.setOnClickListener(v -> {
            sfxEnabled = !sfxEnabled;
            gameView.setSfxEnabled(sfxEnabled);
            btnToggleSfx.setText(sfxEnabled ? "SFX: ON" : "SFX: OFF");
            saveSettings();
        });

        btnToggleVib.setOnClickListener(v -> {
            vibrateEnabled = !vibrateEnabled;
            gameView.setVibrateEnabled(vibrateEnabled);
            btnToggleVib.setText(vibrateEnabled ? "VIBRATE: ON" : "VIBRATE: OFF");
            saveSettings();
        });

        btnStartMatch.setOnClickListener(v -> roomManager.startMatchAsHost());

        findViewById(R.id.btnLeaveRoom).setOnClickListener(v -> {
            roomManager.close();
            showMenuGroup();
        });

        btnLeaveMatch.setOnClickListener(v -> showPauseMenu());

        enterImmersive();
        if (hasCamera()) {
            startCameraAndLobby();
        } else {
            requestPermissions();
        }
    }

    private void loadSavedSettings() {
        android.content.SharedPreferences prefs = getSharedPreferences("game_settings", MODE_PRIVATE);
        requireColorMatch = prefs.getBoolean("require_color_match", true);
        shotDamage = prefs.getInt("shot_damage", 25);
        if (shotDamage != 20 && shotDamage != 25 && shotDamage != 50) shotDamage = 25;
        sfxEnabled = prefs.getBoolean("sfx_enabled", true);
        vibrateEnabled = prefs.getBoolean("vibrate_enabled", true);

        roomManager.setRequireColorMatch(requireColorMatch);
        roomManager.setShotDamage(shotDamage);
        gameView.setSfxEnabled(sfxEnabled);
        gameView.setVibrateEnabled(vibrateEnabled);
        btnToggleHitMode.setText(requireColorMatch ? "HIT: COLOR BADGE" : "HIT: FREE TEST");
        btnToggleDamage.setText("DMG: " + shotDamage);
        btnToggleSfx.setText(sfxEnabled ? "SFX: ON" : "SFX: OFF");
        btnToggleVib.setText(vibrateEnabled ? "VIBRATE: ON" : "VIBRATE: OFF");
    }

    private void saveSettings() {
        getSharedPreferences("game_settings", MODE_PRIVATE).edit()
                .putBoolean("require_color_match", requireColorMatch)
                .putInt("shot_damage", shotDamage)
                .putBoolean("sfx_enabled", sfxEnabled)
                .putBoolean("vibrate_enabled", vibrateEnabled)
                .apply();
    }

    private void showPauseMenu() {
        if (!inMatch || (pauseDialog != null && pauseDialog.isShowing())) return;
        gameView.setInputEnabled(false);
        pauseDialog = new AlertDialog.Builder(this)
                .setTitle("Game Paused")
                .setMessage("Your controls are paused. Other players may continue until you leave the match.")
                .setCancelable(false)
                .setPositiveButton("RESUME", (dialog, which) -> {
                    gameView.setInputEnabled(true);
                    pauseDialog = null;
                })
                .setNegativeButton("LEAVE MATCH", (dialog, which) -> {
                    pauseDialog = null;
                    leaveMatchToLobby();
                })
                .create();
        pauseDialog.show();
    }

    private String getNameInput() {
        String s = etPlayerName.getText().toString().trim();
        return s.isEmpty() ? "PLAYER" : s;
    }

    private boolean hasCamera() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestPermissions() {
        askedOnce = true;
        permissionLauncher.launch(new String[]{Manifest.permission.CAMERA, Manifest.permission.VIBRATE});
    }

    private void onPermissionResult(Map<String, Boolean> result) {
        if (hasCamera()) {
            startCameraAndLobby();
        } else {
            showPermissionDenied();
        }
    }

    private void showPermissionDenied() {
        gameView.setVisibility(View.GONE);
        lobbyPanel.setVisibility(View.GONE);
        btnLeaveMatch.setVisibility(View.GONE);
        permissionPanel.setVisibility(View.VISIBLE);
        boolean canAskAgain = ActivityCompat.shouldShowRequestPermissionRationale(
                this, Manifest.permission.CAMERA);
        if (canAskAgain || !askedOnce) {
            permBody.setText(R.string.perm_denied_body);
            btnRetry.setVisibility(View.VISIBLE);
            btnSettings.setVisibility(View.GONE);
        } else {
            permBody.setText(R.string.perm_blocked_body);
            btnRetry.setVisibility(View.VISIBLE);
            btnSettings.setVisibility(View.VISIBLE);
        }
    }

    private void startCameraAndLobby() {
        permissionPanel.setVisibility(View.GONE);
        if (!cameraAttached) {
            cameraAttached = true;
            gameView.attachCamera(this, previewView);
        }
        if (!inMatch) {
            gameView.setInputEnabled(false);
            gameView.setVisibility(View.GONE);
            lobbyPanel.setVisibility(View.VISIBLE);
            btnLeaveMatch.setVisibility(View.GONE);
            showMenuGroup();
        } else {
            gameView.setVisibility(View.VISIBLE);
        }
    }

    private void showMenuGroup() {
        menuGroup.setVisibility(View.VISIBLE);
        joinGroup.setVisibility(View.GONE);
        roomGroup.setVisibility(View.GONE);
        settingsGroup.setVisibility(View.GONE);
        tvLobbyStatus.setText(R.string.lobby_subtitle);
    }

    private void showRoomGroup(boolean isHost) {
        menuGroup.setVisibility(View.GONE);
        joinGroup.setVisibility(View.GONE);
        settingsGroup.setVisibility(View.GONE);
        roomGroup.setVisibility(View.VISIBLE);
        btnStartMatch.setVisibility(isHost ? View.VISIBLE : View.GONE);
    }

    private void enterMatch() {
        inMatch = true;
        lobbyPanel.setVisibility(View.GONE);
        btnLeaveMatch.setText("PAUSE");
        btnLeaveMatch.setVisibility(View.VISIBLE);
        gameView.setVisibility(View.VISIBLE);
        gameView.requestMatchReset();
        gameView.setInputEnabled(true);
    }

    // =====================================================================================
    //  LanRoomManager.Listener (called on main thread)
    // =====================================================================================
    @Override
    public void onLobbyUpdated(String roomCode, String localIp, boolean isHost, int localId,
                               List<LanRoomManager.PlayerInfo> players) {
        showRoomGroup(isHost);
        updateColorPicker(localId, players);
        tvRoomCode.setText(localIp != null && !localIp.isEmpty() ? "CODE " + roomCode + "  (" + localIp + ")" : "CODE " + roomCode);

        StringBuilder sb = new StringBuilder();
        for (LanRoomManager.PlayerInfo p : players) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(p.name)
              .append("  [").append(LanRoomManager.colorName(p.colorId)).append("]")
              .append("  HP:").append(p.hp)
              .append("  PTS:").append(p.score);
            if (p.id == localId) sb.append("  (YOU)");
        }
        tvRoomPlayers.setText(sb.toString());

        gameView.setEnemyColorMask(roomManager.getEnemyColorMask());
        gameView.setRoomHudText("ROOM " + roomCode + " · " + players.size() + "P");
    }

    /** Highlights the player's own color and greys out colors that other players already took. */
    private void updateColorPicker(int localId, List<LanRoomManager.PlayerInfo> players) {
        int myColor = LanRoomManager.COLOR_NONE;
        int takenMask = 0;
        for (LanRoomManager.PlayerInfo p : players) {
            if (p.id == localId) myColor = p.colorId;
            else if (p.colorId > 0) takenMask |= (1 << p.colorId);
        }
        bindColorButton(btnColorCyan, LanRoomManager.COLOR_CYAN, "CYAN", myColor, takenMask);
        bindColorButton(btnColorRed, LanRoomManager.COLOR_RED, "RED", myColor, takenMask);
        bindColorButton(btnColorGreen, LanRoomManager.COLOR_GREEN, "GREEN", myColor, takenMask);
        bindColorButton(btnColorYellow, LanRoomManager.COLOR_YELLOW, "YELLOW", myColor, takenMask);
        if (myColor > 0) {
            tvMyColor.setText("YOUR COLOR: " + LanRoomManager.colorName(myColor));
            tvMyColor.setTextColor(LanRoomManager.colorHex(myColor));
        } else {
            tvMyColor.setText("Choose your team color");
            tvMyColor.setTextColor(0xFFFFFFFF);
        }
    }

    private void bindColorButton(Button b, int colorId, String label, int myColor, int takenMask) {
        boolean mine = colorId == myColor;
        boolean taken = (takenMask & (1 << colorId)) != 0;
        b.setText(mine ? "\u2713 " + label : label);
        b.setEnabled(!taken);
        b.setAlpha(taken ? 0.3f : (mine ? 1f : 0.8f));
    }

    @Override
    public void onStatus(String message) {
        tvLobbyStatus.setText(message);
    }

    @Override
    public void onMatchStarted() {
        enterMatch();
    }

    @Override
    public void onDamageTaken(int amount, int newHp) {
        gameView.applyRemoteDamage(amount);
        gameView.setRemoteHp(newHp);
    }

    @Override
    public void onShotResult(boolean hit, boolean killed, int myScore) {
        gameView.setRemoteScore(myScore);
        if (hit) {
            gameView.onRemoteHitConfirmed(0.5f, 0.5f, killed);
        }
    }

    @Override
    public void onMatchReset() {
        gameView.requestMatchReset();
    }

    private void leaveMatchToLobby() {
        inMatch = false;
        practiceMode = false;
        if (pauseDialog != null) {
            pauseDialog.dismiss();
            pauseDialog = null;
        }
        roomManager.close();
        gameView.setEnemyColorMask(0);
        gameView.setRoomHudText("");
        gameView.setInputEnabled(false);
        gameView.setVisibility(View.GONE);
        btnLeaveMatch.setVisibility(View.GONE);
        showMenuGroup();
        lobbyPanel.setVisibility(View.VISIBLE);
    }

    @Override
    public void onDisconnected(String reason) {
        inMatch = false;
        if (pauseDialog != null) {
            pauseDialog.dismiss();
            pauseDialog = null;
        }
        gameView.setEnemyColorMask(0);
        gameView.setRoomHudText("");
        gameView.setInputEnabled(false);
        gameView.setVisibility(View.GONE);
        btnLeaveMatch.setVisibility(View.GONE);
        lobbyPanel.setVisibility(View.VISIBLE);
        showMenuGroup();
        tvLobbyStatus.setText(reason);
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (inMatch) {
            showPauseMenu();
        } else {
            super.onBackPressed();
        }
    }

    // =====================================================================================
    //  Immersive fullscreen & lifecycle
    // =====================================================================================
    private void enterImmersive() {
        WindowInsetsControllerCompat c =
                WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        if (c != null) {
            c.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            c.hide(WindowInsetsCompat.Type.systemBars());
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) enterImmersive();
    }

    @Override
    protected void onResume() {
        super.onResume();
        enterImmersive();
        if (hasCamera() && permissionPanel.getVisibility() == View.VISIBLE) {
            startCameraAndLobby();
        }
        gameView.onHostResume();
    }

    @Override
    protected void onPause() {
        gameView.onHostPause();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        if (roomManager != null) {
            roomManager.release();
            roomManager = null;
        }
        gameView.onHostDestroy();
        super.onDestroy();
    }
}
