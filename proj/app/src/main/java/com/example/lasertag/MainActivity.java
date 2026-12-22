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
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.animation.AnimationUtils;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.SeekBar;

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
    private LinearLayout audioControlsContainer;
    private float backgroundMusicVolume = 0.55f;
    private float battleMusicVolume = 0.55f;
    private float voiceVolume = 1.0f;
    private float sfxVolume = 1.0f;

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
    private View resultPanel, resultIconFrame, resultIconCircle, resultButtons;
    private ImageView ivResultIcon;
    private TextView tvResultKicker, tvResultTitle, tvResultSub, tvResultStats, tvResultNext;
    private Button btnResultAgain, btnResultLobby, btnResultLeave;
    private int roundCountLeft = 0;
    private final Runnable roundCountTask = new Runnable() {
        @Override
        public void run() {
            if (resultPanel.getVisibility() != View.VISIBLE || roundCountLeft <= 0) return;
            tvResultNext.setText("NEXT ROUND IN " + roundCountLeft);
            roundCountLeft--;
            uiHandler.postDelayed(this, 1000L);
        }
    };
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
    private VoiceAnnouncementManager voiceAnnouncements;
    private MusicManager musicManager;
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
        voiceAnnouncements = new VoiceAnnouncementManager(this, "voice_announcement");
        musicManager = new MusicManager(this, "background_music", "battle_music");
        loadSavedSettings();
        buildAudioControls();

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
        audioControlsContainer = findViewById(R.id.audioControlsContainer);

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
        resultPanel = findViewById(R.id.resultPanel);
        resultIconFrame = findViewById(R.id.resultIconFrame);
        resultIconCircle = findViewById(R.id.resultIconCircle);
        resultButtons = findViewById(R.id.resultButtons);
        ivResultIcon = findViewById(R.id.ivResultIcon);
        tvResultKicker = findViewById(R.id.tvResultKicker);
        tvResultTitle = findViewById(R.id.tvResultTitle);
        tvResultSub = findViewById(R.id.tvResultSub);
        tvResultStats = findViewById(R.id.tvResultStats);
        tvResultNext = findViewById(R.id.tvResultNext);
        btnResultAgain = findViewById(R.id.btnResultAgain);
        btnResultLobby = findViewById(R.id.btnResultLobby);
        btnResultLeave = findViewById(R.id.btnResultLeave);
        btnResultAgain.setOnClickListener(v -> {
            if (!lastIsHost) return;
            resultPanel.setVisibility(View.GONE);
            roomManager.resetMatch();                 // same settings, new match
        });
        btnResultLobby.setOnClickListener(v -> {
            if (lastIsHost) roomManager.returnToLobby();   // pick mode / time again
        });
        btnResultLeave.setOnClickListener(v -> {
            resultPanel.setVisibility(View.GONE);
            leaveMatchToLobby();
        });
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


    private interface AudioVolumeSetter {
        void set(float value);
    }

    /** Builds four independent, persistent audio level controls. */
    private void buildAudioControls() {
        audioControlsContainer.removeAllViews();
        addAudioSlider("BACKGROUND MUSIC", backgroundMusicVolume,
                value -> {
                    backgroundMusicVolume = value;
                    musicManager.setBackgroundVolume(value);
                });
        addAudioSlider("BATTLE MUSIC", battleMusicVolume,
                value -> {
                    battleMusicVolume = value;
                    musicManager.setBattleVolume(value);
                });
        addAudioSlider("VOICE ANNOUNCEMENTS", voiceVolume,
                value -> {
                    voiceVolume = value;
                    voiceAnnouncements.setVolume(value);
                });
        addAudioSlider("SOUND EFFECTS", sfxVolume,
                value -> {
                    sfxVolume = value;
                    gameView.setSfxVolume(value);
                });
    }

    private void addAudioSlider(String label, float initialValue, AudioVolumeSetter setter) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, dp(3), 0, dp(2));

        TextView heading = new TextView(this);
        heading.setTextColor(ContextCompat.getColor(this, R.color.lt_text_primary));
        heading.setTextSize(10f);
        heading.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
        heading.setText(label + "  ·  " + Math.round(initialValue * 100f) + "%");
        row.addView(heading, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        SeekBar slider = new SeekBar(this);
        slider.setMax(100);
        slider.setProgress(Math.round(initialValue * 100f));
        slider.setContentDescription(label + " volume");
        row.addView(slider, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(30)));

        slider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                float value = progress / 100f;
                heading.setText(label + "  ·  " + progress + "%");
                if (fromUser) {
                    setter.set(value);
                    saveSettings();
                }
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {}
        });

        audioControlsContainer.addView(row, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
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
        backgroundMusicVolume = prefs.getFloat("background_music_volume", 0.55f);
        battleMusicVolume = prefs.getFloat("battle_music_volume", 0.55f);
        voiceVolume = prefs.getFloat("voice_volume", 1.0f);
        sfxVolume = prefs.getFloat("sfx_volume", 1.0f);

        roomManager.setPreferredColorId(selectedTeamColor);
        roomManager.setPreferredTeamId(selectedTeamId);
        roomManager.setRequireColorMatch(requireColorMatch);
        roomManager.setShotDamage(shotDamage);
        gameView.setSfxEnabled(sfxEnabled);
        gameView.setSfxVolume(sfxVolume);
        gameView.setVibrateEnabled(vibrateEnabled);
        musicManager.setBackgroundVolume(backgroundMusicVolume);
        musicManager.setBattleVolume(battleMusicVolume);
        voiceAnnouncements.setVolume(voiceVolume);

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
                .putFloat("background_music_volume", backgroundMusicVolume)
                .putFloat("battle_music_volume", battleMusicVolume)
                .putFloat("voice_volume", voiceVolume)
                .putFloat("sfx_volume", sfxVolume)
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
    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private android.graphics.drawable.GradientDrawable shape(int fill, int stroke, int strokeDp, boolean oval, int radiusDp) {
        android.graphics.drawable.GradientDrawable g = new android.graphics.drawable.GradientDrawable();
        g.setShape(oval ? android.graphics.drawable.GradientDrawable.OVAL
                : android.graphics.drawable.GradientDrawable.RECTANGLE);
        g.setColor(fill);
        if (!oval) g.setCornerRadius(dp(radiusDp));
        if (strokeDp > 0) g.setStroke(dp(strokeDp), stroke);
        return g;
    }

    private void showGlobalColorPicker() {
        java.util.Map<Integer, String> takenBy = new java.util.HashMap<>();
        for (LanRoomManager.PlayerInfo p : lastPlayers) {
            if (p.id != lastLocalId && p.colorId > LanRoomManager.COLOR_NONE) takenBy.put(p.colorId, p.name);
        }

        final android.app.Dialog dialog = new android.app.Dialog(this);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);

        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
        card.setPadding(dp(22), dp(16), dp(22), dp(16));
        card.setBackground(shape(0xFF141B24, 0xFF42546C, 1, false, 10));

        TextView title = new TextView(this);
        title.setText("MARKER COLOR");
        title.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
        title.setLetterSpacing(0.16f);
        title.setTextSize(16f);
        title.setTextColor(0xFFECF2F8);
        card.addView(title);

        TextView hint = new TextView(this);
        hint.setText("Enemies aim at this color to hit you. Each color is unique.");
        hint.setTypeface(android.graphics.Typeface.MONOSPACE);
        hint.setTextSize(11f);
        hint.setTextColor(0xFF94A5BA);
        hint.setGravity(android.view.Gravity.CENTER);
        LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hp.topMargin = dp(4);
        hp.bottomMargin = dp(12);
        card.addView(hint, hp);

        LinearLayout row = null;
        for (int n = 0; n < ALL_COLOR_IDS.length; n++) {
            if (n % 4 == 0) {
                row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(android.view.Gravity.CENTER);
                LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                rp.topMargin = n == 0 ? 0 : dp(10);
                card.addView(row, rp);
            }
            final int id = ALL_COLOR_IDS[n];
            final boolean taken = takenBy.containsKey(id);
            final boolean selected = id == selectedTeamColor;
            int col = markerColorHex(id);

            LinearLayout cell = new LinearLayout(this);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(android.view.Gravity.CENTER_HORIZONTAL);
            cell.setPadding(dp(6), dp(6), dp(6), dp(6));
            cell.setBackground(shape(selected ? 0xFF1C2532 : 0x00000000,
                    selected ? col : 0x00000000, selected ? 2 : 0, false, 8));

            FrameLayout swatchWrap = new FrameLayout(this);
            View swatch = new View(this);
            swatch.setBackground(shape(col, taken ? 0xFF2B384A : 0xFFECF2F8, taken ? 1 : 2, true, 0));
            swatch.setAlpha(taken ? 0.25f : 1f);
            swatchWrap.addView(swatch, new FrameLayout.LayoutParams(dp(46), dp(46)));
            if (selected || taken) {
                TextView mark = new TextView(this);
                mark.setText(taken ? "X" : "\u2713");
                mark.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
                mark.setTextSize(20f);
                mark.setTextColor(taken ? 0xFF94A5BA : 0xFF081016);
                mark.setGravity(android.view.Gravity.CENTER);
                swatchWrap.addView(mark, new FrameLayout.LayoutParams(dp(46), dp(46)));
            }
            cell.addView(swatchWrap, new LinearLayout.LayoutParams(dp(46), dp(46)));

            TextView label = new TextView(this);
            label.setText(LanRoomManager.colorName(id));
            label.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
            label.setTextSize(10f);
            label.setTextColor(taken ? 0xFF66768C : 0xFFECF2F8);
            label.setGravity(android.view.Gravity.CENTER);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(4);
            cell.addView(label, lp);

            TextView sub = new TextView(this);
            String who = taken ? takenBy.get(id) : (selected ? "YOURS" : " ");
            sub.setText(who.length() > 8 ? who.substring(0, 8) : who);
            sub.setTypeface(android.graphics.Typeface.MONOSPACE);
            sub.setTextSize(9f);
            sub.setTextColor(selected ? col : 0xFF66768C);
            sub.setGravity(android.view.Gravity.CENTER);
            cell.addView(sub);

            if (!taken) {
                cell.setOnClickListener(v -> {
                    selectedTeamColor = id;
                    roomManager.setPreferredColorId(id);
                    syncSettingsLabels();
                    saveSettings();
                    dialog.dismiss();
                });
            }
            LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(dp(72), ViewGroup.LayoutParams.WRAP_CONTENT);
            cp.leftMargin = dp(3);
            cp.rightMargin = dp(3);
            row.addView(cell, cp);
        }

        android.widget.Button close = new android.widget.Button(this);
        close.setText("CLOSE");
        close.setAllCaps(true);
        close.setTypeface(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD);
        close.setTextSize(12f);
        close.setTextColor(0xFFECF2F8);
        close.setBackground(shape(0xFF1C2532, 0xFF42546C, 1, false, 6));
        close.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(dp(200), dp(38));
        bp.topMargin = dp(14);
        card.addView(close, bp);

        android.widget.ScrollView scroll = new android.widget.ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.addView(card);
        dialog.setContentView(scroll);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0x00000000));
            dialog.getWindow().setDimAmount(0.65f);
        }
        dialog.show();
    }

    private void showPauseMenu() {
        if (!inMatch || isMatchPaused) return;
        if (musicManager != null) musicManager.pause();
        isMatchPaused = true;
        btnPauseRetry.setVisibility(lastIsHost ? View.VISIBLE : View.GONE);
        gameView.setInputEnabled(false);
        pausePanel.setVisibility(View.VISIBLE);
        pauseCard.startAnimation(AnimationUtils.loadAnimation(this, R.anim.panel_fade_in));
    }

    private void hidePauseMenu() {
        isMatchPaused = false;
        if (inMatch && musicManager != null) musicManager.resume();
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
        if (musicManager != null) musicManager.playBackground();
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
        if (musicManager != null) musicManager.playBackground();
        lastIsHost = isHost;
        hideAllLobbyGroups();
        roomGroup.setVisibility(View.VISIBLE);
        syncRoleControls(isHost);
        syncGameModeUI();
    }

    private void startVsIntroAndEnterMatch() {
        uiHandler.removeCallbacks(vsTickTask);
        uiHandler.removeCallbacks(roundCountTask);
        resultPanel.setVisibility(View.GONE);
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
        if (musicManager != null) musicManager.playBattle();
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

    private int teamTotal(int teamId) {
        int t = roomManager.getDepartedScore(teamId);
        for (LanRoomManager.PlayerInfo p : lastPlayers) {
            if (p.teamId == teamId) t += p.score;
        }
        return t;
    }

    private void updateScoreboard() {
        int a = teamTotal(LanRoomManager.TEAM_A);
        int b = teamTotal(LanRoomManager.TEAM_B);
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
        showResult(true, winningTeamId, roomManager.getWins(LanRoomManager.TEAM_A),
                roomManager.getWins(LanRoomManager.TEAM_B));
    }

    @Override
    public void onMatchReset() {
        gameView.requestMatchReset();
    }

    @Override
    public void onRoundEnded(int winningTeamId, int winsA, int winsB) {
        showResult(false, winningTeamId, winsA, winsB);
    }

    @Override
    public void onReturnToLobby() {
        uiHandler.removeCallbacks(roundCountTask);
        uiHandler.removeCallbacks(hudTick);
        uiHandler.removeCallbacks(vsTickTask);
        resultPanel.setVisibility(View.GONE);
        pausePanel.setVisibility(View.GONE);
        vsIntroPanel.setVisibility(View.GONE);
        inMatch = false;
        isMatchPaused = false;
        gameView.setInputEnabled(false);
        gameView.setRoomHudText("");
        gameView.setVisibility(View.GONE);
        btnLeaveMatchContainer.setVisibility(View.GONE);
        btnLeaveMatch.setVisibility(View.GONE);
        lobbyPanel.setVisibility(View.VISIBLE);
        showRoomGroup(lastIsHost);                 // host can change mode / time, then START again
    }

    /** Round banner (between rounds) or final result (match over), centered on screen. */
    private void showResult(boolean isFinal, int winner, int winsA, int winsB) {
        if (isFinal && musicManager != null) musicManager.playBackground();
        uiHandler.removeCallbacks(roundCountTask);
        pausePanel.setVisibility(View.GONE);
        isMatchPaused = false;
        gameView.setInputEnabled(false);

        boolean a = winner == LanRoomManager.TEAM_A, b = winner == LanRoomManager.TEAM_B;
        int color = b ? 0xFFFF4D57 : a ? 0xFF1AD1E5 : 0xFF94A5BA;
        ivResultIcon.setImageResource(b ? R.drawable.ic_team_b : a ? R.drawable.ic_team_a : R.drawable.ic_target);
        resultIconFrame.setBackgroundResource(b ? R.drawable.bg_panel_team_b : a ? R.drawable.bg_panel_team_a : R.drawable.bg_panel_dark);
        resultIconCircle.setBackgroundResource(b ? R.drawable.bg_vs_circle_b : a ? R.drawable.bg_vs_circle_a : R.drawable.bg_input_box);
        tvResultTitle.setTextColor(color);
        tvResultTitle.setText(winner == 0 ? "DRAW" : teamDisplayName(winner) + " WINS");

        boolean bestOf = roomManager.getBestOf() > 0;
        String score = bestOf
                ? teamAName + "  " + winsA + " - " + winsB + "  " + teamBName
                : teamAName + "  " + teamTotal(LanRoomManager.TEAM_A) + " - "
                        + teamTotal(LanRoomManager.TEAM_B) + "  " + teamBName;
        if (isFinal) {
            tvResultKicker.setText("MATCH COMPLETE");
            tvResultSub.setText((bestOf ? "FINAL · " : "TEAM SCORE · ") + score);
            tvResultStats.setText(buildStats());
            tvResultStats.setVisibility(View.VISIBLE);
            resultButtons.setVisibility(View.VISIBLE);
            btnResultAgain.setVisibility(lastIsHost ? View.VISIBLE : View.GONE);
            btnResultLobby.setVisibility(lastIsHost ? View.VISIBLE : View.GONE);
            tvResultNext.setText(lastIsHost ? "" : "WAITING FOR THE HOST...");
            tvResultNext.setVisibility(lastIsHost ? View.GONE : View.VISIBLE);
        } else {
            tvResultKicker.setText("ROUND " + (winsA + winsB) + " COMPLETE");
            tvResultSub.setText(score);
            tvResultStats.setVisibility(View.GONE);
            resultButtons.setVisibility(View.GONE);
            tvResultNext.setVisibility(View.VISIBLE);
            roundCountLeft = 4;
            uiHandler.post(roundCountTask);
        }
        resultPanel.setVisibility(View.VISIBLE);
        resultPanel.bringToFront();
        findViewById(R.id.resultCard).startAnimation(AnimationUtils.loadAnimation(this, R.anim.panel_fade_in));
    }

    private CharSequence buildStats() {
        List<LanRoomManager.PlayerInfo> sorted = new ArrayList<>(lastPlayers);
        java.util.Collections.sort(sorted, (x, y) -> y.score - x.score);
        android.text.SpannableStringBuilder sb = new android.text.SpannableStringBuilder();
        for (int i = 0; i < Math.min(4, sorted.size()); i++) {
            LanRoomManager.PlayerInfo p = sorted.get(i);
            String name = p.name.length() > 10 ? p.name.substring(0, 10) : p.name;
            String line = String.format(java.util.Locale.US, "%d. %-10s %4d PTS %3d HITS", i + 1, name, p.score, p.hits);
            int start = sb.length();
            sb.append(line);
            sb.setSpan(new android.text.style.ForegroundColorSpan(
                    p.teamId == LanRoomManager.TEAM_B ? 0xFFFF4D57 : 0xFF1AD1E5),
                    start, start + 3 + Math.min(10, Math.max(name.length(), 10)), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (i < Math.min(4, sorted.size()) - 1) sb.append('\n');
        }
        return sb;
    }

    private void leaveMatchToLobby() {
        uiHandler.removeCallbacks(roundCountTask);
        resultPanel.setVisibility(View.GONE);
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
        if (vsIntroPanel.getVisibility() == View.VISIBLE || resultPanel.getVisibility() == View.VISIBLE) {
            return; // let 3-2-1-GO / the result screen finish cleanly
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
        if (musicManager != null) musicManager.resume();
        enterImmersive();
        if (hasCamera() && permissionPanel.getVisibility() == View.VISIBLE) {
            startCameraAndLobby();
        }
        gameView.onHostResume();
    }

    @Override
    protected void onPause() {
        if (voiceAnnouncements != null) voiceAnnouncements.stop();
        if (musicManager != null) musicManager.pause();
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
        if (voiceAnnouncements != null) {
            voiceAnnouncements.release();
            voiceAnnouncements = null;
        }
        if (musicManager != null) {
            musicManager.release();
            musicManager = null;
        }
        gameView.onHostDestroy();
        super.onDestroy();
    }
}
