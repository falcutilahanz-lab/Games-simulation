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
    private Button btnSelectTeam;
    private Button btnSelectTeamColor;
    private Button btnToggleDamage;
    private Button btnToggleSfx;
    private Button btnToggleVib;
    private TextView tvLobbyStatus;
    private TextView tvRoomCode;
    private TextView tvRoomPlayers;
    private TextView tvMatchScoreboard;
    private EditText etPlayerName;
    private EditText etRoomCode;
    private EditText etHostIp;
    private Button btnStartMatch;
    private Button btnLeaveMatch;

    private LanRoomManager roomManager;
    private boolean cameraAttached = false;
    private boolean askedOnce = false;
    private boolean inMatch = false;
    private boolean sfxEnabled = true;
    private boolean vibrateEnabled = true;
    private boolean requireColorMatch = true;
    private int shotDamage = 25;
    private int selectedTeamColor = LanRoomManager.COLOR_CYAN;
    private int selectedTeamId = LanRoomManager.TEAM_A;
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
        btnSelectTeam = findViewById(R.id.btnSelectTeam);
        btnSelectTeamColor = findViewById(R.id.btnSelectTeamColor);
        btnToggleDamage = findViewById(R.id.btnToggleDamage);
        btnToggleSfx = findViewById(R.id.btnToggleSfx);
        btnToggleVib = findViewById(R.id.btnToggleVib);
        tvLobbyStatus = findViewById(R.id.tvLobbyStatus);
        tvRoomCode = findViewById(R.id.tvRoomCode);
        tvRoomPlayers = findViewById(R.id.tvRoomPlayers);
        tvMatchScoreboard = findViewById(R.id.tvMatchScoreboard);
        etPlayerName = findViewById(R.id.etPlayerName);
        etRoomCode = findViewById(R.id.etRoomCode);
        etHostIp = findViewById(R.id.etHostIp);
        btnStartMatch = findViewById(R.id.btnStartMatch);
        btnLeaveMatch = findViewById(R.id.btnLeaveMatch);

        roomManager = new LanRoomManager(this);
        loadSavedSettings();
        gameView.setShotListener((normAimX, normAimY, ammoRemaining, detectedColor) -> {
            if (roomManager != null && roomManager.isActive()) {
                roomManager.sendShot(detectedColor);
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
            showRoomGroup(true);
            roomManager.setPreferredTeamId(selectedTeamId);
            roomManager.setPreferredColorId(selectedTeamColor);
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
            roomManager.joinRoom(
                    etRoomCode.getText().toString(),
                    getNameInput(),
                    etHostIp.getText().toString(),
                    selectedTeamColor,
                    selectedTeamId
            );
        });

        findViewById(R.id.btnPractice).setOnClickListener(v -> {
            roomManager.close();
            gameView.setEnemyColorMask(0);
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

        btnSelectTeam.setOnClickListener(v -> showTeamPicker());
        btnSelectTeamColor.setOnClickListener(v -> showTeamColorPicker());

        btnToggleHitMode.setOnClickListener(v -> {
            requireColorMatch = !requireColorMatch;
            roomManager.setRequireColorMatch(requireColorMatch);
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
        selectedTeamId = prefs.getInt("selected_team_id", LanRoomManager.TEAM_A);
        if (selectedTeamId != LanRoomManager.TEAM_A && selectedTeamId != LanRoomManager.TEAM_B) {
            selectedTeamId = LanRoomManager.TEAM_A;
        }
        selectedTeamColor = prefs.getInt("selected_team_color", LanRoomManager.COLOR_CYAN);
        if (selectedTeamColor < LanRoomManager.COLOR_RED || selectedTeamColor > LanRoomManager.COLOR_PINK) {
            selectedTeamColor = LanRoomManager.COLOR_CYAN;
        }
        roomManager.setPreferredColorId(selectedTeamColor);
        roomManager.setPreferredTeamId(selectedTeamId);
        shotDamage = prefs.getInt("shot_damage", 25);
        if (shotDamage != 20 && shotDamage != 25 && shotDamage != 50) shotDamage = 25;
        sfxEnabled = prefs.getBoolean("sfx_enabled", true);
        vibrateEnabled = prefs.getBoolean("vibrate_enabled", true);

        roomManager.setRequireColorMatch(requireColorMatch);
        roomManager.setShotDamage(shotDamage);
        gameView.setSfxEnabled(sfxEnabled);
        gameView.setVibrateEnabled(vibrateEnabled);
        btnSelectTeam.setText("TEAM: " + LanRoomManager.teamName(selectedTeamId));
        btnSelectTeamColor.setText("MARKER COLOR: " + LanRoomManager.colorName(selectedTeamColor));
        btnToggleHitMode.setText(requireColorMatch ? "HIT: COLOR BADGE" : "HIT: FREE TEST");
        btnToggleDamage.setText("DMG: " + shotDamage);
        btnToggleSfx.setText(sfxEnabled ? "SFX: ON" : "SFX: OFF");
        btnToggleVib.setText(vibrateEnabled ? "VIBRATE: ON" : "VIBRATE: OFF");
    }

    private void saveSettings() {
        getSharedPreferences("game_settings", MODE_PRIVATE).edit()
                .putBoolean("require_color_match", requireColorMatch)
                .putInt("selected_team_id", selectedTeamId)
                .putInt("selected_team_color", selectedTeamColor)
                .putInt("shot_damage", shotDamage)
                .putBoolean("sfx_enabled", sfxEnabled)
                .putBoolean("vibrate_enabled", vibrateEnabled)
                .apply();
    }

    private void showTeamPicker() {
        String[] teams = {"Team A", "Team B"};
        int checked = selectedTeamId == LanRoomManager.TEAM_B ? 1 : 0;
        new AlertDialog.Builder(this)
                .setTitle("Choose Your Team")
                .setSingleChoiceItems(teams, checked, (dialog, which) -> {
                    selectedTeamId = which == 1 ? LanRoomManager.TEAM_B : LanRoomManager.TEAM_A;
                    roomManager.setPreferredTeamId(selectedTeamId);
                    btnSelectTeam.setText("TEAM: " + LanRoomManager.teamName(selectedTeamId));
                    saveSettings();
                    dialog.dismiss();
                })
                .setNegativeButton("CANCEL", null)
                .show();
    }

    private void showTeamColorPicker() {
        String[] names = {"Red", "Green", "Cyan", "Yellow", "Blue", "Purple", "Orange", "Pink"};
        int[] ids = {
                LanRoomManager.COLOR_RED, LanRoomManager.COLOR_GREEN, LanRoomManager.COLOR_CYAN,
                LanRoomManager.COLOR_YELLOW, LanRoomManager.COLOR_BLUE, LanRoomManager.COLOR_PURPLE,
                LanRoomManager.COLOR_ORANGE, LanRoomManager.COLOR_PINK
        };
        int checked = 0;
        for (int i = 0; i < ids.length; i++) if (ids[i] == selectedTeamColor) checked = i;
        new AlertDialog.Builder(this)
                .setTitle("Choose Your Marker Color")
                .setSingleChoiceItems(names, checked, (dialog, which) -> {
                    selectedTeamColor = ids[which];
                    roomManager.setPreferredColorId(selectedTeamColor);
                    btnSelectTeamColor.setText("MARKER COLOR: " + LanRoomManager.colorName(selectedTeamColor));
                    saveSettings();
                    dialog.dismiss();
                })
                .setNegativeButton("CANCEL", null)
                .show();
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
        tvMatchScoreboard.setVisibility(roomManager.isActive() ? View.VISIBLE : View.GONE);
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
        tvRoomCode.setText(localIp != null && !localIp.isEmpty() ? "CODE " + roomCode + "  (" + localIp + ")" : "CODE " + roomCode);

        // Rebuilt from the host's authoritative roster after every confirmed hit.
        int teamAScore = 0, teamBScore = 0, teamAHits = 0, teamBHits = 0;
        StringBuilder scoreboard = new StringBuilder();
        for (LanRoomManager.PlayerInfo p : players) {
            if (p.teamId == LanRoomManager.TEAM_A) {
                teamAScore += p.score;
                teamAHits += p.hits;
            } else if (p.teamId == LanRoomManager.TEAM_B) {
                teamBScore += p.score;
                teamBHits += p.hits;
            }
        }
        scoreboard.append("TEAM A  ").append(teamAScore).append(" PTS  ·  ")
                .append(teamAHits).append(" HITS")
                .append("\nTEAM B  ").append(teamBScore).append(" PTS  ·  ")
                .append(teamBHits).append(" HITS");
        for (LanRoomManager.PlayerInfo p : players) {
            scoreboard.append("\n").append(p.name).append(" (")
                    .append(LanRoomManager.teamName(p.teamId)).append(")  ")
                    .append(p.score).append(" PTS / ").append(p.hits).append(" HITS");
        }
        tvMatchScoreboard.setText(scoreboard.toString());

        StringBuilder sb = new StringBuilder();
        for (LanRoomManager.PlayerInfo p : players) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(p.name)
              .append("  [").append(LanRoomManager.teamName(p.teamId)).append(" / ")
              .append(LanRoomManager.colorName(p.colorId)).append("]")
              .append("  HP:").append(p.hp)
              .append("  PTS:").append(p.score);
            if (p.id == localId) sb.append("  (YOU)");
        }
        tvRoomPlayers.setText(sb.toString());

        String[] namesByColor = new String[9];
        int[] teamsByColor = new int[9];
        int[] hpByColor = new int[9];
        for (LanRoomManager.PlayerInfo p : players) {
            if (p.colorId > LanRoomManager.COLOR_NONE && p.colorId <= LanRoomManager.COLOR_PINK) {
                namesByColor[p.colorId] = p.name;
                teamsByColor[p.colorId] = p.teamId;
                hpByColor[p.colorId] = p.hp;
            }
        }
        gameView.setTargetPlayers(namesByColor, teamsByColor, hpByColor);
        gameView.setEnemyColorMask(roomManager.getEnemyColorMask());
        gameView.setRoomHudText("ROOM " + roomCode + " · " + players.size() + "P");
        if (inMatch && roomManager.isActive()) tvMatchScoreboard.setVisibility(View.VISIBLE);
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
    public void onMatchEnded(int winningTeamId) {
        String winner = LanRoomManager.teamName(winningTeamId);
        new AlertDialog.Builder(this)
                .setTitle("MATCH COMPLETE")
                .setMessage(winner + " WINS!\n\nFinal scores are shown on the scoreboard.")
                .setPositiveButton("OK", null)
                .show();
    }

    @Override
    public void onMatchReset() {
        tvMatchScoreboard.setVisibility(View.GONE);
        gameView.requestMatchReset();
    }

    private void leaveMatchToLobby() {
        inMatch = false;
        if (pauseDialog != null) {
            pauseDialog.dismiss();
            pauseDialog = null;
        }
        roomManager.close();
        gameView.setEnemyColorMask(0);
        gameView.setRoomHudText("");
        tvMatchScoreboard.setVisibility(View.GONE);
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
        tvMatchScoreboard.setVisibility(View.GONE);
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
