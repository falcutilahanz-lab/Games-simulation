package com.example.lasertag;

import android.Manifest;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.WindowManager;
import android.view.animation.AnimationUtils;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Hosts the live camera preview, Canvas game overlay, finalized tactical UI screens
 * (Main Menu, Play/Multiplayer Entry, Join Room, Host/Joiner Team Lobby, Centered Game Mode
 * Modal, VS 3-2-1-GO Intro, Centered Pause Menu), and local Wi-Fi/hotspot room lobby.
 */
public class MainActivity extends AppCompatActivity implements LanRoomManager.Listener {

    private static final int MODE_UNSET = 0;
    private static final int MODE_LAST_STANDING = 1;
    private static final int MODE_ROUND = 2;

    private static final String[] TIMER_PRESETS = {"1 MIN", "3 MIN", "5 MIN", "10 MIN"};
    private static final String[] ROUND_PRESETS = {"1 ROUND", "BEST OF 3", "BEST OF 5", "BEST OF 7"};
    private static final String[] VS_COUNTDOWN_SEQ = {"3", "2", "1", "GO!"};

    private static final int[] ALL_COLOR_IDS = {
            LanRoomManager.COLOR_RED, LanRoomManager.COLOR_GREEN, LanRoomManager.COLOR_CYAN,
            LanRoomManager.COLOR_YELLOW, LanRoomManager.COLOR_BLUE, LanRoomManager.COLOR_PURPLE,
            LanRoomManager.COLOR_ORANGE, LanRoomManager.COLOR_PINK
    };

    private PreviewView previewView;
    private LaserGameView gameView;
    private View permissionPanel;
    private TextView permBody;
    private Button btnRetry;
    private Button btnSettings;

    // Lobby & Navigation Panels
    private View lobbyPanel;
    private View menuGroup;
    private View playGroup;
    private View joinGroup;
    private View roomGroup;
    private View settingsGroup;

    // Team Lobby UI
    private TextView tvRoleChip;
    private TextView tvRoomCode;
    private TextView tvRoomPlayers;
    private TextView tvTeamAHeader;
    private TextView tvTeamBHeader;
    private ImageButton btnEditTeamA;
    private ImageButton btnEditTeamB;
    private LinearLayout teamAContainer;
    private LinearLayout teamBContainer;
    private Button btnOpenGameMode;
    private Button btnStartMatch;
    private Button btnReadyToggle;

    // Centered Game Mode Modal
    private View gameModeOverlay;
    private View gameModeCard;
    private TextView tvGameModeReadOnly;
    private Button btnModeLastStanding;
    private Button btnModeRound;
    private TextView tvModeSelectPrompt;
    private View boxSetTimer;
    private View boxSetRound;
    private Button btnTimerCycle;
    private Button btnRoundCycle;
    private Button btnRespawnCycle;
    private static final int[] RESPAWN_PRESETS = {0, 3, 5, 10};
    private int respawnIndex = 0;
    private Button btnDmg10;
    private Button btnDmg20;
    private Button btnDmg25;
    private Button btnDmg50;

    // Settings UI
    private Button btnToggleHitMode;
    private Button btnSelectTeam;
    private Button btnSelectTeamColor;
    private Button btnToggleSfx;
    private Button btnToggleVib;

    // Text & inputs
    private TextView tvLobbyStatus;
    private TextView tvMatchScoreboard;
    private EditText etPlayerName;
    private EditText etRoomCode;
    private EditText etHostIp;

    // In-game HUD & Overlays
    private View btnLeaveMatchContainer;
    private Button btnLeaveMatch;
    private View pausePanel;
    private View pauseCard;
    private Button btnPauseSfx;
    private Button btnPauseVib;
    private Button btnPauseRetry;

    // VS Countdown Intro
    private View vsIntroPanel;
    private View vsIntroContent;
    private TextView tvVsTeamAName;
    private TextView tvVsTeamBName;
    private TextView tvVsCountdown;

    // State
    private LanRoomManager roomManager;
    private boolean cameraAttached = false;
    private boolean askedOnce = false;
    private boolean inMatch = false;
    private boolean isMatchPaused = false;
    private boolean settingsOpenedFromRoom = false;
    private boolean lastIsHost = true;
    private boolean localJoinerReady = false;
    private int lastLocalId = -1;
    private List<LanRoomManager.PlayerInfo> lastPlayers = new ArrayList<>();

    private String teamAName = "A TEAM";
    private String teamBName = "B TEAM";
    private int gameModeType = MODE_UNSET;
    private int timerPresetIndex = 1; // 3 MIN
    private int roundPresetIndex = 1; // BEST OF 3
    private boolean sfxEnabled = true;
    private boolean vibrateEnabled = true;
    private boolean requireColorMatch = true;
    private int shotDamage = 25;
    private int selectedTeamColor = LanRoomManager.COLOR_CYAN;
    private int selectedTeamId = LanRoomManager.TEAM_A;

    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private int vsStepIndex = 0;
    private final Runnable vsTickTask = new Runnable() {
        @Override
        public void run() {
            if (vsStepIndex < VS_COUNTDOWN_SEQ.length) {
                String label = VS_COUNTDOWN_SEQ[vsStepIndex];
                tvVsCountdown.setText(label);
                tvVsCountdown.setTextColor(ContextCompat.getColor(
                        MainActivity.this,
                        "GO!".equals(label) ? R.color.lt_action_start : R.color.lt_team_a));
                tvVsCountdown.startAnimation(
                        AnimationUtils.loadAnimation(MainActivity.this, R.anim.vs_pop_in));
                vsStepIndex++;
                uiHandler.postDelayed(this, "GO!".equals(label) ? 480L : 850L);
            } else {
                completeEnterMatch();
            }
        }
    };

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

        bindViews();
        roomManager = new LanRoomManager(this);
        loadSavedSettings();

        gameView.setShotListener((normAimX, normAimY, ammoRemaining, detectedColor) -> {
            if (roomManager != null && roomManager.isActive()) {
                roomManager.sendShot(detectedColor);
            }
        });

        wireListeners();

        enterImmersive();
        if (hasCamera()) {
            startCameraAndLobby();
        } else {
            requestPermissions();
        }
    }

    private void bindViews() {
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
        playGroup = findViewById(R.id.playGroup);
        joinGroup = findViewById(R.id.joinGroup);
        roomGroup = findViewById(R.id.roomGroup);
        settingsGroup = findViewById(R.id.settingsGroup);

        tvRoleChip = findViewById(R.id.tvRoleChip);
        tvRoomCode = findViewById(R.id.tvRoomCode);
        tvRoomPlayers = findViewById(R.id.tvRoomPlayers);
        tvTeamAHeader = findViewById(R.id.tvTeamAHeader);
        tvTeamBHeader = findViewById(R.id.tvTeamBHeader);
        btnEditTeamA = findViewById(R.id.btnEditTeamA);
        btnEditTeamB = findViewById(R.id.btnEditTeamB);
        teamAContainer = findViewById(R.id.teamAContainer);
        teamBContainer = findViewById(R.id.teamBContainer);
        btnOpenGameMode = findViewById(R.id.btnOpenGameMode);
        btnStartMatch = findViewById(R.id.btnStartMatch);
        btnReadyToggle = findViewById(R.id.btnReadyToggle);

        gameModeOverlay = findViewById(R.id.gameModeOverlay);
        gameModeCard = findViewById(R.id.gameModeCard);
        tvGameModeReadOnly = findViewById(R.id.tvGameModeReadOnly);
        btnModeLastStanding = findViewById(R.id.btnModeLastStanding);
        btnModeRound = findViewById(R.id.btnModeRound);
        tvModeSelectPrompt = findViewById(R.id.tvModeSelectPrompt);
        boxSetTimer = findViewById(R.id.boxSetTimer);
        boxSetRound = findViewById(R.id.boxSetRound);
        btnTimerCycle = findViewById(R.id.btnTimerCycle);
        btnRoundCycle = findViewById(R.id.btnRoundCycle);
        btnRespawnCycle = findViewById(R.id.btnRespawnCycle);
        btnDmg10 = findViewById(R.id.btnDmg10);
        btnDmg20 = findViewById(R.id.btnDmg20);
        btnDmg25 = findViewById(R.id.btnDmg25);
        btnDmg50 = findViewById(R.id.btnDmg50);

        btnToggleHitMode = findViewById(R.id.btnToggleHitMode);
        btnSelectTeam = findViewById(R.id.btnSelectTeam);
        btnSelectTeamColor = findViewById(R.id.btnSelectTeamColor);
        btnToggleSfx = findViewById(R.id.btnToggleSfx);
        btnToggleVib = findViewById(R.id.btnToggleVib);

        tvLobbyStatus = findViewById(R.id.tvLobbyStatus);
        tvMatchScoreboard = findViewById(R.id.tvMatchScoreboard);
        etPlayerName = findViewById(R.id.etPlayerName);
        etRoomCode = findViewById(R.id.etRoomCode);
        etHostIp = findViewById(R.id.etHostIp);

        btnLeaveMatchContainer = findViewById(R.id.btnLeaveMatchContainer);
        btnLeaveMatch = findViewById(R.id.btnLeaveMatch);
        pausePanel = findViewById(R.id.pausePanel);
        pauseCard = findViewById(R.id.pauseCard);
        btnPauseSfx = findViewById(R.id.btnPauseSfx);
        btnPauseVib = findViewById(R.id.btnPauseVib);
        btnPauseRetry = findViewById(R.id.btnPauseRetry);

        vsIntroPanel = findViewById(R.id.vsIntroPanel);
        vsIntroContent = findViewById(R.id.vsIntroContent);
        tvVsTeamAName = findViewById(R.id.tvVsTeamAName);
        tvVsTeamBName = findViewById(R.id.tvVsTeamBName);
        tvVsCountdown = findViewById(R.id.tvVsCountdown);
    }

    private void wireListeners() {
        btnRetry.setOnClickListener(v -> requestPermissions());
        btnSettings.setOnClickListener(v -> {
            Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        });

        // Main Menu
        findViewById(R.id.btnPlayMenu).setOnClickListener(v -> showPlayGroup());
        findViewById(R.id.btnSettingsOpen).setOnClickListener(v -> openSettingsPanel(false));
        findViewById(R.id.btnPractice).setOnClickListener(v -> {
            roomManager.close();
            lastIsHost = true;
            gameView.setEnemyColorMask(0);
            gameView.setRoomHudText("PRACTICE");
            startVsIntroAndEnterMatch();
        });

        // Play / Multiplayer Entry
        findViewById(R.id.btnPlayBack).setOnClickListener(v -> showMenuGroup());
        findViewById(R.id.btnHostRoom).setOnClickListener(v -> {
            localJoinerReady = false;
            showRoomGroup(true);
            roomManager.setPreferredTeamId(selectedTeamId);
            roomManager.setPreferredColorId(selectedTeamColor);
            roomManager.hostRoom(getNameInput());
        });
        findViewById(R.id.btnOpenJoin).setOnClickListener(v -> {
            hideAllLobbyGroups();
            joinGroup.setVisibility(View.VISIBLE);
            animatePanelIn(joinGroup);
            tvLobbyStatus.setText("Enter the 4-letter code from the host phone");
        });

        // Join Room
        findViewById(R.id.btnJoinBack).setOnClickListener(v -> showPlayGroup());
        findViewById(R.id.btnConnect).setOnClickListener(v -> {
            localJoinerReady = false;
            roomManager.joinRoom(
                    etRoomCode.getText().toString(),
                    getNameInput(),
                    etHostIp.getText().toString(),
                    selectedTeamColor,
                    selectedTeamId
            );
        });

        // Team Lobby Top Bar & Team Rename (Host only)
        findViewById(R.id.btnLeaveRoom).setOnClickListener(v -> {
            gameModeOverlay.setVisibility(View.GONE);
            roomManager.close();
            showMenuGroup();
        });
        findViewById(R.id.btnLobbySettings).setOnClickListener(v -> openSettingsPanel(true));
        btnEditTeamA.setOnClickListener(v -> showRenameTeamDialog(LanRoomManager.TEAM_A));
        btnEditTeamB.setOnClickListener(v -> showRenameTeamDialog(LanRoomManager.TEAM_B));

        // Centered Game Mode Modal
        btnOpenGameMode.setOnClickListener(v -> openGameModeModal());
        findViewById(R.id.btnCloseGameMode).setOnClickListener(
                v -> gameModeOverlay.setVisibility(View.GONE));
        gameModeOverlay.setOnClickListener(v -> gameModeOverlay.setVisibility(View.GONE));
        gameModeCard.setOnClickListener(v -> { /* consume clicks inside modal */ });

        btnModeLastStanding.setOnClickListener(v -> {
            if (!lastIsHost) return;
            gameModeType = MODE_LAST_STANDING;
            syncGameModeUI();
            saveSettings();
        });
        btnModeRound.setOnClickListener(v -> {
            if (!lastIsHost) return;
            gameModeType = MODE_ROUND;
            syncGameModeUI();
            saveSettings();
        });
        btnTimerCycle.setOnClickListener(v -> {
            if (!lastIsHost) return;
            timerPresetIndex = (timerPresetIndex + 1) % TIMER_PRESETS.length;
            syncGameModeUI();
            saveSettings();
        });
        btnRespawnCycle.setOnClickListener(v -> {
            if (!lastIsHost) return;
            respawnIndex = (respawnIndex + 1) % RESPAWN_PRESETS.length;
            syncGameModeUI();
            saveSettings();
        });
        btnRoundCycle.setOnClickListener(v -> {
            if (!lastIsHost) return;
            roundPresetIndex = (roundPresetIndex + 1) % ROUND_PRESETS.length;
            syncGameModeUI();
            saveSettings();
        });

        btnDmg10.setOnClickListener(v -> setDamageValue(10));
        btnDmg20.setOnClickListener(v -> setDamageValue(20));
        btnDmg25.setOnClickListener(v -> setDamageValue(25));
        btnDmg50.setOnClickListener(v -> setDamageValue(50));

        // Start Game (Host) & Ready Toggle (Joiner)
        btnStartMatch.setOnClickListener(v -> {
            if (gameModeType == MODE_UNSET) {
                tvLobbyStatus.setText("Select a game mode first.");
                return;
            }
            String waiting = roomManager.notReadyNames();
            if (!waiting.isEmpty()) {
                tvLobbyStatus.setText("Waiting for READY: " + waiting);
                return;
            }
            roomManager.setTeamNames(teamAName, teamBName);
            int seconds = gameModeType == MODE_LAST_STANDING
                    ? Integer.parseInt(TIMER_PRESETS[timerPresetIndex].split(" ")[0]) * 60 : 0;
            int bestOf = gameModeType == MODE_ROUND ? new int[]{1, 3, 5, 7}[roundPresetIndex] : 0;
            roomManager.setMatchRules(seconds, bestOf, seconds > 0 ? RESPAWN_PRESETS[respawnIndex] : 0);
            roomManager.startMatchAsHost();
        });
        btnReadyToggle.setOnClickListener(v -> {
            localJoinerReady = !localJoinerReady;
            roomManager.setReady(localJoinerReady);
            syncRoleControls(lastIsHost);
            renderTeamPanels(lastPlayers, lastLocalId);
        });

        // Settings Panel (no DMG duplication!)
        findViewById(R.id.btnSettingsBack).setOnClickListener(v -> {
            if (settingsOpenedFromRoom && roomManager != null && roomManager.isActive()) {
                showRoomGroup(lastIsHost);
            } else {
                showMenuGroup();
            }
        });
        btnSelectTeam.setOnClickListener(v -> showTeamPicker());
        btnSelectTeamColor.setOnClickListener(v -> showGlobalColorPicker());
        btnToggleHitMode.setOnClickListener(v -> {
            requireColorMatch = !requireColorMatch;
            roomManager.setRequireColorMatch(requireColorMatch);
            syncSettingsLabels();
            saveSettings();
        });
        btnToggleSfx.setOnClickListener(v -> toggleSfx());
        btnToggleVib.setOnClickListener(v -> toggleVibrate());

        // In-Game Pause Menu
        btnLeaveMatch.setOnClickListener(v -> showPauseMenu());
        btnPauseSfx.setOnClickListener(v -> toggleSfx());
        btnPauseVib.setOnClickListener(v -> toggleVibrate());
        btnPauseRetry.setOnClickListener(v -> {
            hidePauseMenu();
            roomManager.resetMatch();
        });
        findViewById(R.id.btnPauseResume).setOnClickListener(v -> hidePauseMenu());
        findViewById(R.id.btnPauseLeave).setOnClickListener(v -> {
            hidePauseMenu();
            leaveMatchToLobby();
        });
    }

    private void setDamageValue(int dmg) {
        if (!lastIsHost) return;
        shotDamage = dmg;
        roomManager.setShotDamage(shotDamage);
        syncGameModeUI();
        saveSettings();
    }

    private void toggleSfx() {
        sfxEnabled = !sfxEnabled;
        gameView.setSfxEnabled(sfxEnabled);
        syncSettingsLabels();
        saveSettings();
    }

    private void toggleVibrate() {
        vibrateEnabled = !vibrateEnabled;
        gameView.setVibrateEnabled(vibrateEnabled);
        syncSettingsLabels();
        saveSettings();
    }

    private void loadSavedSettings() {
        SharedPreferences prefs = getSharedPreferences("game_settings", MODE_PRIVATE);
        requireColorMatch = prefs.getBoolean("require_color_match", true);
        selectedTeamId = prefs.getInt("selected_team_id", LanRoomManager.TEAM_A);
        if (selectedTeamId != LanRoomManager.TEAM_A && selectedTeamId != LanRoomManager.TEAM_B) {
            selectedTeamId = LanRoomManager.TEAM_A;
        }
        selectedTeamColor = prefs.getInt("selected_team_color", LanRoomManager.COLOR_CYAN);
        if (selectedTeamColor < LanRoomManager.COLOR_RED || selectedTeamColor > LanRoomManager.COLOR_PINK) {
            selectedTeamColor = LanRoomManager.COLOR_CYAN;
        }
        shotDamage = prefs.getInt("shot_damage", 25);
        if (shotDamage != 10 && shotDamage != 20 && shotDamage != 25 && shotDamage != 50) {
            shotDamage = 25;
        }
        gameModeType = prefs.getInt("game_mode_type", MODE_UNSET);
        timerPresetIndex = prefs.getInt("timer_preset_index", 1);
        roundPresetIndex = prefs.getInt("round_preset_index", 1);
        respawnIndex = Math.max(0, Math.min(RESPAWN_PRESETS.length - 1, prefs.getInt("respawn_index", 0)));
        if (timerPresetIndex < 0 || timerPresetIndex >= TIMER_PRESETS.length) timerPresetIndex = 1;
        if (roundPresetIndex < 0 || roundPresetIndex >= ROUND_PRESETS.length) roundPresetIndex = 1;
        teamAName = prefs.getString("team_a_name", "A TEAM");
        teamBName = prefs.getString("team_b_name", "B TEAM");
        sfxEnabled = prefs.getBoolean("sfx_enabled", true);
        vibrateEnabled = prefs.getBoolean("vibrate_enabled", true);

        roomManager.setPreferredColorId(selectedTeamColor);
        roomManager.setPreferredTeamId(selectedTeamId);
        roomManager.setRequireColorMatch(requireColorMatch);
        roomManager.setShotDamage(shotDamage);
        gameView.setSfxEnabled(sfxEnabled);
        gameView.setVibrateEnabled(vibrateEnabled);

        syncTeamNames();
        syncSettingsLabels();
        syncGameModeUI();
    }

    private void saveSettings() {
        getSharedPreferences("game_settings", MODE_PRIVATE).edit()
                .putBoolean("require_color_match", requireColorMatch)
                .putInt("selected_team_id", selectedTeamId)
                .putInt("selected_team_color", selectedTeamColor)
                .putInt("shot_damage", shotDamage)
                .putInt("game_mode_type", gameModeType)
                .putInt("timer_preset_index", timerPresetIndex)
                .putInt("round_preset_index", roundPresetIndex)
                .putInt("respawn_index", respawnIndex)
                .putString("team_a_name", teamAName)
                .putString("team_b_name", teamBName)
                .putBoolean("sfx_enabled", sfxEnabled)
                .putBoolean("vibrate_enabled", vibrateEnabled)
                .apply();
    }

    private String teamDisplayName(int teamId) {
        return teamId == LanRoomManager.TEAM_B ? teamBName : teamAName;
    }

    private void syncTeamNames() {
        tvTeamAHeader.setText(teamAName);
        tvTeamBHeader.setText(teamBName);
        tvVsTeamAName.setText(teamAName);
        tvVsTeamBName.setText(teamBName);
    }

    private void syncSettingsLabels() {
        btnSelectTeam.setText("TEAM: " + teamDisplayName(selectedTeamId));
        btnSelectTeamColor.setText("COLOR: " + LanRoomManager.colorName(selectedTeamColor));
        btnToggleHitMode.setText(requireColorMatch ? "HIT: COLOR BADGE" : "HIT: FREE TEST");
        btnToggleSfx.setText(sfxEnabled ? "SFX: ON" : "SFX: OFF");
        btnToggleVib.setText(vibrateEnabled ? "VIBRATE: ON" : "VIBRATE: OFF");

        btnPauseSfx.setText(sfxEnabled ? "SOUND ON" : "MUTED");
        btnPauseSfx.setCompoundDrawablesWithIntrinsicBounds(
                sfxEnabled ? R.drawable.ic_sound : R.drawable.ic_sound_off, 0, 0, 0);
        btnPauseVib.setText(vibrateEnabled ? "VIB ON" : "VIB OFF");
    }

    private void syncGameModeUI() {
        boolean isHost = lastIsHost;
        tvGameModeReadOnly.setVisibility(isHost ? View.GONE : View.VISIBLE);
        btnModeLastStanding.setEnabled(isHost);
        btnModeRound.setEnabled(isHost);
        btnTimerCycle.setEnabled(isHost);
        btnRespawnCycle.setEnabled(isHost);
        btnRoundCycle.setEnabled(isHost);
        btnDmg10.setEnabled(isHost);
        btnDmg20.setEnabled(isHost);
        btnDmg25.setEnabled(isHost);
        btnDmg50.setEnabled(isHost);

        btnModeLastStanding.setSelected(gameModeType == MODE_LAST_STANDING);
        btnModeRound.setSelected(gameModeType == MODE_ROUND);

        tvModeSelectPrompt.setVisibility(gameModeType == MODE_UNSET ? View.VISIBLE : View.GONE);
        boxSetTimer.setVisibility(gameModeType == MODE_LAST_STANDING ? View.VISIBLE : View.GONE);
        boxSetRound.setVisibility(gameModeType == MODE_ROUND ? View.VISIBLE : View.GONE);

        btnTimerCycle.setText(TIMER_PRESETS[timerPresetIndex]);
        btnRespawnCycle.setText(RESPAWN_PRESETS[respawnIndex] == 0 ? "OFF" : RESPAWN_PRESETS[respawnIndex] + " SEC");
        btnRoundCycle.setText(ROUND_PRESETS[roundPresetIndex]);

        btnDmg10.setSelected(shotDamage == 10);
        btnDmg20.setSelected(shotDamage == 20);
        btnDmg25.setSelected(shotDamage == 25);
        btnDmg50.setSelected(shotDamage == 50);
    }

    private void syncRoleControls(boolean isHost) {
        tvRoleChip.setText(isHost ? "HOST" : "JOINER");
        tvRoleChip.setTextColor(ContextCompat.getColor(
                this, isHost ? R.color.lt_team_a : R.color.lt_warning));
        tvRoleChip.setBackgroundResource(
                isHost ? R.drawable.bg_header_team_a : R.drawable.bg_btn_warn);

        btnEditTeamA.setVisibility(isHost ? View.VISIBLE : View.INVISIBLE);
        btnEditTeamB.setVisibility(isHost ? View.VISIBLE : View.INVISIBLE);
        btnOpenGameMode.setText(isHost ? R.string.btn_game_mode : R.string.btn_view_mode);

        btnStartMatch.setVisibility(isHost ? View.VISIBLE : View.GONE);
        btnReadyToggle.setVisibility(isHost ? View.GONE : View.VISIBLE);
        btnPauseRetry.setVisibility(isHost ? View.VISIBLE : View.GONE);

        if (!isHost) {
            btnReadyToggle.setText(localJoinerReady ? R.string.btn_ready_done : R.string.btn_ready);
            btnReadyToggle.setBackgroundResource(
                    localJoinerReady ? R.drawable.bg_btn_start : R.drawable.bg_btn_warn);
            btnReadyToggle.setTextColor(ContextCompat.getColor(
                    this, localJoinerReady ? R.color.lt_text_on_accent : R.color.lt_warning));
        }
    }

    private void openGameModeModal() {
        syncGameModeUI();
        gameModeOverlay.setVisibility(View.VISIBLE);
        gameModeCard.startAnimation(AnimationUtils.loadAnimation(this, R.anim.panel_fade_in));
    }

    private void showRenameTeamDialog(int teamId) {
        if (!lastIsHost) return;
        EditText input = new EditText(this);
        input.setText(teamDisplayName(teamId));
        input.setSingleLine(true);
        input.setSelection(input.getText().length());
        new AlertDialog.Builder(this)
                .setTitle("Rename Team")
                .setView(input)
                .setPositiveButton("SAVE", (dialog, which) -> {
                    String next = input.getText().toString().trim().toUpperCase();
                    if (!next.isEmpty()) {
                        if (teamId == LanRoomManager.TEAM_B) teamBName = next;
                        else teamAName = next;
                        if (roomManager.isActive()) roomManager.setTeamNames(teamAName, teamBName);
                        syncTeamNames();
                        syncSettingsLabels();
                        saveSettings();
                        renderTeamPanels(lastPlayers, lastLocalId);
                    }
                })
                .setNegativeButton("CANCEL", null)
                .show();
    }

    private void showTeamPicker() {
        String[] teams = {teamAName, teamBName};
        int checked = selectedTeamId == LanRoomManager.TEAM_B ? 1 : 0;
        new AlertDialog.Builder(this)
                .setTitle("Choose Your Team")
                .setSingleChoiceItems(teams, checked, (dialog, which) -> {
                    selectedTeamId = which == 1 ? LanRoomManager.TEAM_B : LanRoomManager.TEAM_A;
                    roomManager.setPreferredTeamId(selectedTeamId);
                    syncSettingsLabels();
                    saveSettings();
                    dialog.dismiss();
                })
                .setNegativeButton("CANCEL", null)
                .show();
    }

    /** Enforces globally unique marker colors across the ENTIRE room (prevents hit confusion). */
    private void showGlobalColorPicker() {
        Set<Integer> takenGlobal = new HashSet<>();
        for (LanRoomManager.PlayerInfo p : lastPlayers) {
            if (p.id != lastLocalId && p.colorId > LanRoomManager.COLOR_NONE) {
                takenGlobal.add(p.colorId);
            }
        }

        List<Integer> availableIds = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        int checked = -1;
        for (int id : ALL_COLOR_IDS) {
            if (takenGlobal.contains(id)) continue;
            if (id == selectedTeamColor) checked = availableIds.size();
            availableIds.add(id);
            labels.add(LanRoomManager.colorName(id));
        }

        if (availableIds.isEmpty()) {
            new AlertDialog.Builder(this)
                    .setTitle("No Colors Left")
                    .setMessage("All 8 marker colors are currently in use in this room.")
                    .setPositiveButton("OK", null)
                    .show();
            return;
        }

        new AlertDialog.Builder(this)
                .setTitle("Choose Unique Marker Color")
                .setSingleChoiceItems(labels.toArray(new String[0]), checked, (dialog, which) -> {
                    selectedTeamColor = availableIds.get(which);
                    roomManager.setPreferredColorId(selectedTeamColor);
                    syncSettingsLabels();
                    saveSettings();
                    dialog.dismiss();
                })
                .setNegativeButton("CANCEL", null)
                .show();
    }

    private void showPauseMenu() {
        if (!inMatch || isMatchPaused) return;
        isMatchPaused = true;
        btnPauseRetry.setVisibility(lastIsHost ? View.VISIBLE : View.GONE);
        gameView.setInputEnabled(false);
        pausePanel.setVisibility(View.VISIBLE);
        pauseCard.startAnimation(AnimationUtils.loadAnimation(this, R.anim.panel_fade_in));
    }

    private void hidePauseMenu() {
        isMatchPaused = false;
        pausePanel.setVisibility(View.GONE);
        if (inMatch) gameView.setInputEnabled(true);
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
        if (hasCamera()) startCameraAndLobby();
        else showPermissionDenied();
    }

    private void showPermissionDenied() {
        uiHandler.removeCallbacks(vsTickTask);
        gameView.setVisibility(View.GONE);
        lobbyPanel.setVisibility(View.GONE);
        vsIntroPanel.setVisibility(View.GONE);
        pausePanel.setVisibility(View.GONE);
        btnLeaveMatchContainer.setVisibility(View.GONE);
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
            btnLeaveMatchContainer.setVisibility(View.GONE);
            btnLeaveMatch.setVisibility(View.GONE);
            showMenuGroup();
        } else {
            gameView.setVisibility(View.VISIBLE);
        }
    }

    private void hideAllLobbyGroups() {
        menuGroup.setVisibility(View.GONE);
        playGroup.setVisibility(View.GONE);
        joinGroup.setVisibility(View.GONE);
        roomGroup.setVisibility(View.GONE);
        settingsGroup.setVisibility(View.GONE);
        gameModeOverlay.setVisibility(View.GONE);
    }

    private void animatePanelIn(View v) {
        v.startAnimation(AnimationUtils.loadAnimation(this, R.anim.panel_fade_in));
    }

    private void showMenuGroup() {
        settingsOpenedFromRoom = false;
        hideAllLobbyGroups();
        menuGroup.setVisibility(View.VISIBLE);
        animatePanelIn(menuGroup);
        tvLobbyStatus.setText(R.string.lobby_subtitle);
    }

    private void showPlayGroup() {
        hideAllLobbyGroups();
        playGroup.setVisibility(View.VISIBLE);
        animatePanelIn(playGroup);
        tvLobbyStatus.setText("Enter your callsign, then host or join a match");
    }

    private void openSettingsPanel(boolean fromRoom) {
        settingsOpenedFromRoom = fromRoom;
        hideAllLobbyGroups();
        settingsGroup.setVisibility(View.VISIBLE);
        animatePanelIn(settingsGroup);
        tvLobbyStatus.setText("Audio, vibration & hit detection options");
    }

    private void showRoomGroup(boolean isHost) {
        lastIsHost = isHost;
        hideAllLobbyGroups();
        roomGroup.setVisibility(View.VISIBLE);
        syncRoleControls(isHost);
        syncGameModeUI();
    }

    private void startVsIntroAndEnterMatch() {
        uiHandler.removeCallbacks(vsTickTask);
        hidePauseMenu();
        gameView.setInputEnabled(false);
        lobbyPanel.setVisibility(View.GONE);
        gameModeOverlay.setVisibility(View.GONE);
        syncTeamNames();
        vsIntroPanel.setVisibility(View.VISIBLE);
        vsIntroContent.startAnimation(AnimationUtils.loadAnimation(this, R.anim.panel_fade_in));
        vsStepIndex = 0;
        uiHandler.post(vsTickTask);
    }

    private void completeEnterMatch() {
        vsIntroPanel.setVisibility(View.GONE);
        inMatch = true;
        isMatchPaused = false;
        lobbyPanel.setVisibility(View.GONE);
        pausePanel.setVisibility(View.GONE);
        btnLeaveMatchContainer.setVisibility(View.VISIBLE);
        btnLeaveMatch.setVisibility(View.VISIBLE);
        gameView.setVisibility(View.VISIBLE);
        tvMatchScoreboard.setVisibility(View.GONE); // HUD panel draws the team score now
        // Rejoining mid-match keeps the HP the host has on record (0 = still out).
        for (LanRoomManager.PlayerInfo p : lastPlayers) {
            if (p.id == roomManager.getLocalPlayerId()) gameView.setHpAfterReset(p.hp);
        }
        gameView.requestMatchReset();
        gameView.setInputEnabled(true);
        uiHandler.removeCallbacks(hudTick);
        uiHandler.post(hudTick);
    }

    private int markerColorHex(int colorId) {
        switch (colorId) {
            case LanRoomManager.COLOR_RED:    return Color.parseColor("#FF4D57");
            case LanRoomManager.COLOR_GREEN:  return Color.parseColor("#2CD97B");
            case LanRoomManager.COLOR_CYAN:   return Color.parseColor("#1AD1E5");
            case LanRoomManager.COLOR_YELLOW: return Color.parseColor("#FFD147");
            case LanRoomManager.COLOR_BLUE:   return Color.parseColor("#3B82F6");
            case LanRoomManager.COLOR_PURPLE: return Color.parseColor("#A855F7");
            case LanRoomManager.COLOR_ORANGE: return Color.parseColor("#FF8A3D");
            case LanRoomManager.COLOR_PINK:   return Color.parseColor("#FF5CA8");
            default:                          return Color.parseColor("#94A5BA");
        }
    }

    private void renderTeamPanels(List<LanRoomManager.PlayerInfo> players, int localId) {
        populateTeamCards(teamAContainer, players, LanRoomManager.TEAM_A, localId);
        populateTeamCards(teamBContainer, players, LanRoomManager.TEAM_B, localId);
    }

    private void populateTeamCards(LinearLayout container, List<LanRoomManager.PlayerInfo> players,
                                   int teamId, int localId) {
        container.removeAllViews();
        LayoutInflater inflater = LayoutInflater.from(this);
        int count = 0;

        for (LanRoomManager.PlayerInfo p : players) {
            if (p.teamId != teamId) continue;
            count++;
            View card = inflater.inflate(R.layout.item_team_player, container, false);
            ImageView ivAvatar = card.findViewById(R.id.ivPlayerAvatar);
            TextView tvName = card.findViewById(R.id.tvPlayerName);
            TextView tvHp = card.findViewById(R.id.tvPlayerHp);
            View swatch = card.findViewById(R.id.viewColorSwatch);
            TextView tvColorName = card.findViewById(R.id.tvPlayerColorName);

            int colorHex = markerColorHex(p.colorId);
            boolean isMe = p.id == localId;
            tvName.setText(isMe ? p.name + " (YOU)" : p.name);
            boolean lobbyReadyView = !inMatch && p.id != 1;
            tvHp.setText(lobbyReadyView
                    ? (p.ready ? "READY" : "NOT READY")
                    : (!inMatch ? "HOST" : p.hp + " HP"));
            tvColorName.setText(LanRoomManager.colorName(p.colorId));
            ivAvatar.setColorFilter(colorHex);

            if (swatch.getBackground() instanceof GradientDrawable) {
                GradientDrawable gd = (GradientDrawable) swatch.getBackground().mutate();
                gd.setColor(colorHex);
            } else {
                swatch.setBackgroundColor(colorHex);
            }
            if (isMe) {
                swatch.setOnClickListener(v -> showGlobalColorPicker());
            }
            container.addView(card);
        }

        // Subtle dashed OPEN SLOT cards for visual balance (up to 2 slots shown)
        int openSlots = Math.max(0, 2 - count);
        float density = getResources().getDisplayMetrics().density;
        for (int i = 0; i < openSlots; i++) {
            TextView slot = new TextView(this);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, (int) (46 * density));
            lp.bottomMargin = (int) (6 * density);
            slot.setLayoutParams(lp);
            slot.setBackgroundResource(R.drawable.bg_open_slot);
            slot.setGravity(Gravity.CENTER);
            slot.setText(R.string.label_waiting_player);
            slot.setTextColor(ContextCompat.getColor(this, R.color.lt_text_muted));
            slot.setTextSize(10f);
            slot.setLetterSpacing(0.1f);
            container.addView(slot);
        }

        // Quick SWITCH TEAM button on the opposing team panel
        if (selectedTeamId != teamId) {
            Button switchBtn = new Button(this);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, (int) (34 * density));
            switchBtn.setLayoutParams(lp);
            switchBtn.setBackgroundResource(R.drawable.bg_open_slot);
            switchBtn.setText("SWITCH TO " + teamDisplayName(teamId));
            switchBtn.setTextSize(10f);
            switchBtn.setAllCaps(true);
            switchBtn.setTextColor(ContextCompat.getColor(
                    this, teamId == LanRoomManager.TEAM_B ? R.color.lt_team_b : R.color.lt_team_a));
            switchBtn.setOnClickListener(v -> {
                selectedTeamId = teamId;
                roomManager.setPreferredTeamId(selectedTeamId);
                syncSettingsLabels();
                saveSettings();
                tvLobbyStatus.setText("Switched preference to " + teamDisplayName(teamId));
                renderTeamPanels(lastPlayers, lastLocalId);
            });
            container.addView(switchBtn);
        }
    }

    private String formatHudModeText() {
        int left = roomManager.getSecondsLeft();
        if (left >= 0) {
            return String.format(java.util.Locale.US, "%d:%02d · " + (roomManager.getRespawnSeconds() > 0 ? "RESPAWN" : "ALIVE"), left / 60, left % 60);
        }
        if (roomManager.getBestOf() > 0) {
            int round = roomManager.getWins(LanRoomManager.TEAM_A)
                    + roomManager.getWins(LanRoomManager.TEAM_B) + 1;
            return "ROUND " + round + " · BO" + roomManager.getBestOf();
        }
        return "ELIMINATION";
    }

    private void updateScoreboard() {
        int a = roomManager.getDepartedScore(LanRoomManager.TEAM_A);
        int b = roomManager.getDepartedScore(LanRoomManager.TEAM_B);
        for (LanRoomManager.PlayerInfo p : lastPlayers) {
            if (p.teamId == LanRoomManager.TEAM_B) b += p.score;
            else a += p.score;
        }
        gameView.setTeamScoreboard(teamAName, a, teamBName, b);
        gameView.setRespawnSeconds(roomManager.getRespawnSeconds());
        int n = lastPlayers.size();
        String[] names = new String[n];
        int[] teams = new int[n], hps = new int[n], pts = new int[n];
        for (int i = 0; i < n; i++) {
            LanRoomManager.PlayerInfo p = lastPlayers.get(i);
            names[i] = p.name; teams[i] = p.teamId; hps[i] = p.hp; pts[i] = p.score;
        }
        gameView.setSpectatorRows(names, teams, hps, pts);
        gameView.setRoomHudText(formatHudModeText());
    }

    private final Runnable hudTick = new Runnable() {
        @Override
        public void run() {
            if (!inMatch || roomManager == null) return;
            updateScoreboard();
            uiHandler.postDelayed(this, 500L);
        }
    };

    // =====================================================================================
    //  LanRoomManager.Listener (called on main thread)
    // =====================================================================================
    @Override
    public void onLobbyUpdated(String roomCode, String localIp, boolean isHost, int localId,
                               List<LanRoomManager.PlayerInfo> players) {
        lastIsHost = isHost;
        lastLocalId = localId;
        lastPlayers = new ArrayList<>(players);

        if (!inMatch && settingsGroup.getVisibility() != View.VISIBLE) {
            showRoomGroup(isHost);
        }
        tvRoomCode.setText(localIp != null && !localIp.isEmpty()
                ? "CODE " + roomCode + " · " + localIp
                : "CODE " + roomCode);

        renderTeamPanels(players, localId);

        StringBuilder sb = new StringBuilder();
        if (!isHost) {
            teamAName = roomManager.getTeamName(LanRoomManager.TEAM_A);
            teamBName = roomManager.getTeamName(LanRoomManager.TEAM_B);
            syncTeamNames();
        }
        for (LanRoomManager.PlayerInfo p : players) {
            if (p.id == localId && !isHost) localJoinerReady = p.ready;
            if (p.id == localId) {
                gameView.setRemoteScore(p.score);
                selectedTeamId = p.teamId;
            }
            if (sb.length() > 0) sb.append('\n');
            sb.append(p.name)
              .append(" [").append(teamDisplayName(p.teamId)).append(" / ")
              .append(LanRoomManager.colorName(p.colorId)).append("]")
              .append(" HP:").append(p.hp)
              .append(" PTS:").append(p.score);
            if (p.id == localId) sb.append(" (YOU)");
        }
        tvRoomPlayers.setText(sb.toString());

        updateScoreboard();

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
        
    }

    @Override
    public void onStatus(String message) {
        tvLobbyStatus.setText(message);
    }

    @Override
    public void onMatchStarted() {
        startVsIntroAndEnterMatch();
    }

    @Override
    public void onDamageTaken(int amount, int newHp) {
        gameView.setRemoteHp(newHp);
    }

    @Override
    public void onRespawned() {
        gameView.setRemoteHp(100f);
    }

    @Override
    public void onShotResult(boolean hit, boolean killed, int myScore) {
        gameView.setRemoteScore(myScore);
        if (hit) gameView.onRemoteHitConfirmed(0.5f, 0.5f, killed);
    }

    @Override
    public void onMatchEnded(int winningTeamId) {
        String winner = winningTeamId == 0 ? null : teamDisplayName(winningTeamId);
        new AlertDialog.Builder(this)
                .setTitle("MATCH COMPLETE")
                .setMessage((winner == null ? "DRAW!" : winner + " WINS!") + "\n\nFinal scores are shown on the scoreboard.")
                .setPositiveButton("OK", null)
                .show();
    }

    @Override
    public void onMatchReset() {
        gameView.requestMatchReset();
    }

    @Override
    public void onRoundEnded(int winningTeamId, int winsA, int winsB) {
        String result = winningTeamId == 0 ? "ROUND DRAW" : teamDisplayName(winningTeamId) + " TAKES THE ROUND";
        android.widget.Toast.makeText(this, result + "  (" + winsA + "-" + winsB + ")",
                android.widget.Toast.LENGTH_LONG).show();
    }

    private void leaveMatchToLobby() {
        uiHandler.removeCallbacks(vsTickTask);
        uiHandler.removeCallbacks(hudTick);
        inMatch = false;
        isMatchPaused = false;
        pausePanel.setVisibility(View.GONE);
        vsIntroPanel.setVisibility(View.GONE);
        roomManager.close();
        gameView.setEnemyColorMask(0);
        gameView.setRoomHudText("");
        tvMatchScoreboard.setVisibility(View.GONE);
        gameView.setInputEnabled(false);
        gameView.setVisibility(View.GONE);
        btnLeaveMatchContainer.setVisibility(View.GONE);
        btnLeaveMatch.setVisibility(View.GONE);
        showMenuGroup();
        lobbyPanel.setVisibility(View.VISIBLE);
    }

    @Override
    public void onDisconnected(String reason) {
        leaveMatchToLobby();
        tvLobbyStatus.setText(reason);
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (vsIntroPanel.getVisibility() == View.VISIBLE) {
            return; // let 3-2-1-GO finish cleanly
        } else if (inMatch) {
            if (isMatchPaused) hidePauseMenu();
            else showPauseMenu();
        } else if (gameModeOverlay.getVisibility() == View.VISIBLE) {
            gameModeOverlay.setVisibility(View.GONE);
        } else if (settingsGroup.getVisibility() == View.VISIBLE) {
            if (settingsOpenedFromRoom && roomManager != null && roomManager.isActive()) {
                showRoomGroup(lastIsHost);
            } else {
                showMenuGroup();
            }
        } else if (joinGroup.getVisibility() == View.VISIBLE) {
            showPlayGroup();
        } else if (playGroup.getVisibility() == View.VISIBLE) {
            showMenuGroup();
        } else if (roomGroup.getVisibility() == View.VISIBLE) {
            roomManager.close();
            showMenuGroup();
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
        uiHandler.removeCallbacks(vsTickTask);
        uiHandler.removeCallbacks(hudTick);
        if (roomManager != null) {
            roomManager.release();
            roomManager = null;
        }
        gameView.onHostDestroy();
        super.onDestroy();
    }
}
