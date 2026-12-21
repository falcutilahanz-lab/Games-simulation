package com.example.lasertag;

import android.Manifest;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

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
    private Button btnRestartMatch;
    private Button btnTeamColor;
    private LinearLayout greenTeamList;
    private LinearLayout redTeamList;

    private LanRoomManager roomManager;
    private boolean cameraAttached = false;
    private boolean askedOnce = false;
    private boolean inMatch = false;
    private boolean sfxEnabled = true;
    private boolean vibrateEnabled = true;
    private boolean requireColorMatch = true;
    private int shotDamage = 15;
    private AlertDialog pauseDialog;
    private String roundHudText = "";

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
        btnRestartMatch = findViewById(R.id.btnRestartMatch);
        btnTeamColor = findViewById(R.id.btnTeamColor);
        greenTeamList = findViewById(R.id.greenTeamList);
        redTeamList = findViewById(R.id.redTeamList);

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
                    etHostIp.getText().toString()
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

        btnToggleHitMode.setOnClickListener(v -> {
            requireColorMatch = !requireColorMatch;
            roomManager.setRequireColorMatch(requireColorMatch);
            btnToggleHitMode.setText(requireColorMatch ? "HIT: COLOR BADGE" : "HIT: FREE TEST");
            saveSettings();
        });

        btnToggleDamage.setOnClickListener(v -> {
            if (shotDamage == 10) shotDamage = 15;
            else if (shotDamage == 15) shotDamage = 20;
            else shotDamage = 10;
            roomManager.setShotDamage(shotDamage);
            btnToggleDamage.setText("DMG: " + shotDamage + " (LOWER = MORE HP)");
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

        btnStartMatch.setOnClickListener(v -> showMatchSettingsDialog());

        findViewById(R.id.btnLeaveRoom).setOnClickListener(v -> {
            roomManager.close();
            showMenuGroup();
        });

        btnLeaveMatch.setOnClickListener(v -> showPauseMenu());
        btnRestartMatch.setOnClickListener(v -> {
            if (roomManager != null && roomManager.isActive()) {
                roomManager.resetMatch();
            } else {
                gameView.requestMatchReset();
            }
        });
        btnTeamColor.setOnClickListener(v -> {
            if (roomManager == null || !roomManager.isHost()) return;
            int current = roomManager.getTeamColorId();
            int next = current >= LanRoomManager.TEAM_WHITE ? LanRoomManager.COLOR_RED : current + 1;
            roomManager.setTeamColor(next);
        });

        tvRoomPlayers.setOnClickListener(v -> showTeamAssignmentDialog());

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
        shotDamage = prefs.getInt("shot_damage", 15);
        if (shotDamage != 10 && shotDamage != 15 && shotDamage != 20) shotDamage = 15;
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
            btnRestartMatch.setVisibility(View.GONE);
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
        btnRestartMatch.setVisibility(roomManager != null && roomManager.isHost() ? View.VISIBLE : View.GONE);
        gameView.setVisibility(View.VISIBLE);
        gameView.requestMatchReset();
        gameView.setInputEnabled(true);
    }

    private void showMatchSettingsDialog() {
        if (roomManager == null || !roomManager.isHost()) return;
        if (roomManager.getPlayerCount() < 2) {
            Toast.makeText(this, "At least 2 players are needed.", Toast.LENGTH_SHORT).show();
            return;
        }
        String[] options = {"Best of 3", "Best of 5", "Best of 7", "Custom rounds"};
        new AlertDialog.Builder(this)
                .setTitle("Choose match length")
                .setItems(options, (dialog, which) -> {
                    int[] rounds = {3, 5, 7};
                    if (which < 3) showWinConditionDialog(rounds[which]);
                    else showCustomRoundsDialog();
                })
                .setNegativeButton("CANCEL", null)
                .show();
    }

    private void showCustomRoundsDialog() {
        EditText input = new EditText(this);
        input.setInputType(InputType.TYPE_CLASS_NUMBER);
        input.setSingleLine(true);
        input.setText("9");
        new AlertDialog.Builder(this)
                .setTitle("Custom best-of rounds (1–15)")
                .setView(input)
                .setNegativeButton("BACK", (dialog, which) -> showMatchSettingsDialog())
                .setPositiveButton("NEXT", (dialog, which) -> {
                    int rounds;
                    try { rounds = Integer.parseInt(input.getText().toString().trim()); }
                    catch (NumberFormatException e) { rounds = 0; }
                    if (rounds < 1 || rounds > 15) {
                        Toast.makeText(this, "Enter a number from 1 to 15.", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (rounds % 2 == 0) rounds = Math.min(15, rounds + 1);
                    showWinConditionDialog(rounds);
                })
                .show();
    }

    private void showWinConditionDialog(int bestOf) {
        String[] options = {"Last Team Standing", "Highest Score (90 seconds)"};
        new AlertDialog.Builder(this)
                .setTitle("Choose how to win")
                .setItems(options, (dialog, which) -> {
                    int condition = which == 1 ? LanRoomManager.WIN_HIGHEST_SCORE
                            : LanRoomManager.WIN_LAST_TEAM_STANDING;
                    roomManager.startMatchAsHost(bestOf, condition);
                })
                .setNegativeButton("CANCEL", null)
                .show();
    }

    private void showTeamAssignmentDialog() {
        if (roomManager == null || !roomManager.isHost() || !roomManager.isActive()) return;
        // Use the latest lobby roster; only the host can change team assignments.
        List<LanRoomManager.PlayerInfo> roster = roomManager.getPlayersSnapshot();
        if (roster.isEmpty()) return;
        String[] playerNames = new String[roster.size()];
        for (int i = 0; i < roster.size(); i++) {
            LanRoomManager.PlayerInfo p = roster.get(i);
            playerNames[i] = LanRoomManager.colorSymbol(p.teamId) + "  " + p.name + " — " + LanRoomManager.colorName(p.teamId) + " TEAM";
        }
        new AlertDialog.Builder(this)
                .setTitle("Choose a player")
                .setItems(playerNames, (dialog, which) -> {
                    LanRoomManager.PlayerInfo selected = roster.get(which);
                    String[] teams = {
                            "🔴 Red Team", "🟢 Green Team", "🔵 Blue/Cyan Team",
                            "🟡 Yellow Team", "🟣 Purple Team", "🟠 Orange Team",
                            "🩷 Pink Team", "⚫ Black Team", "⚪ White Team"
                    };
                    int[] teamIds = {
                            LanRoomManager.COLOR_RED, LanRoomManager.COLOR_GREEN,
                            LanRoomManager.COLOR_CYAN, LanRoomManager.COLOR_YELLOW,
                            LanRoomManager.TEAM_PURPLE, LanRoomManager.TEAM_ORANGE,
                            LanRoomManager.TEAM_PINK, LanRoomManager.TEAM_BLACK,
                            LanRoomManager.TEAM_WHITE
                    };
                    new AlertDialog.Builder(this)
                            .setTitle("Assign " + selected.name + " to")
                            .setItems(teams, (teamDialog, teamIndex) ->
                                    roomManager.assignPlayerTeam(selected.id, teamIds[teamIndex]))
                            .show();
                })
                .setNegativeButton("CLOSE", null)
                .show();
    }


    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }

    private GradientDrawable lobbyShape(int fill, int stroke) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(fill);
        shape.setCornerRadius(dp(14));
        shape.setStroke(dp(1), stroke);
        return shape;
    }

    private void renderTeamCards(List<LanRoomManager.PlayerInfo> players, boolean isHost, int localId) {
        if (greenTeamList == null || redTeamList == null) return;
        greenTeamList.removeAllViews();
        redTeamList.removeAllViews();

        int[] teamIds = {
                LanRoomManager.COLOR_RED, LanRoomManager.COLOR_GREEN,
                LanRoomManager.COLOR_CYAN, LanRoomManager.COLOR_YELLOW,
                LanRoomManager.TEAM_PURPLE, LanRoomManager.TEAM_ORANGE,
                LanRoomManager.TEAM_PINK, LanRoomManager.TEAM_BLACK,
                LanRoomManager.TEAM_WHITE
        };
        LinearLayout[] columns = {greenTeamList, redTeamList};
        for (int i = 0; i < teamIds.length; i++) {
            final int teamId = teamIds[i];
            LinearLayout parent = columns[i % 2];
            int accent = LanRoomManager.colorHex(teamId);
            int count = 0;
            for (LanRoomManager.PlayerInfo player : players) {
                if (player.teamId == teamId) count++;
            }
            if (count == 0) continue;

            LinearLayout group = new LinearLayout(this);
            group.setOrientation(LinearLayout.VERTICAL);
            group.setPadding(dp(8), dp(8), dp(8), dp(8));
            group.setBackground(lobbyShape(Color.rgb(17, 29, 36), accent));
            LinearLayout.LayoutParams groupParams = new LinearLayout.LayoutParams(-1, -2);
            groupParams.topMargin = dp(8);
            parent.addView(group, groupParams);
            addTeamHeader(group, LanRoomManager.colorName(teamId) + " TEAM", count, accent);

            for (LanRoomManager.PlayerInfo player : players) {
                if (player.teamId != teamId) continue;
                final int playerId = player.id;
                String name = player.name == null ? "?" : player.name.trim();
                LinearLayout card = new LinearLayout(this);
                card.setGravity(Gravity.CENTER_VERTICAL);
                card.setOrientation(LinearLayout.HORIZONTAL);
                card.setPadding(dp(8), dp(7), dp(8), dp(7));
                card.setBackground(lobbyShape(Color.rgb(17, 29, 36), accent));
                LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(-1, dp(54));
                cardParams.topMargin = dp(6);
                group.addView(card, cardParams);

                TextView avatar = new TextView(this);
                avatar.setText(name.isEmpty() ? "?" : name.substring(0, 1).toUpperCase());
                avatar.setTextColor(accent);
                avatar.setTextSize(16);
                avatar.setTypeface(Typeface.DEFAULT_BOLD);
                avatar.setGravity(Gravity.CENTER);
                avatar.setBackground(lobbyShape(Color.TRANSPARENT, accent));
                card.addView(avatar, new LinearLayout.LayoutParams(dp(36), dp(36)));

                TextView playerName = new TextView(this);
                playerName.setText(name + (playerId == localId ? "  (YOU)" : ""));
                playerName.setTextColor(Color.WHITE);
                playerName.setTextSize(14);
                playerName.setSingleLine(true);
                playerName.setEllipsize(TextUtils.TruncateAt.END);
                playerName.setPadding(dp(10), 0, dp(6), 0);
                card.addView(playerName, new LinearLayout.LayoutParams(0, -2, 1f));

                TextView status = new TextView(this);
                status.setText(playerId == localId ? "YOU" : "PLAYER");
                status.setTextColor(accent);
                status.setTextSize(9);
                status.setTypeface(Typeface.DEFAULT_BOLD);
                card.addView(status);
                if (isHost) {
                    card.setOnClickListener(v -> showTeamPicker(playerId, name));
                }
            }
        }
    }

    private void showTeamPicker(int playerId, String playerName) {
        String[] labels = {
                "🔴 RED", "🟢 GREEN", "🔵 BLUE / CYAN", "🟡 YELLOW",
                "🟣 PURPLE", "🟠 ORANGE", "🩷 PINK", "⚫ BLACK", "⚪ WHITE"
        };
        int[] ids = {
                LanRoomManager.COLOR_RED, LanRoomManager.COLOR_GREEN,
                LanRoomManager.COLOR_CYAN, LanRoomManager.COLOR_YELLOW,
                LanRoomManager.TEAM_PURPLE, LanRoomManager.TEAM_ORANGE,
                LanRoomManager.TEAM_PINK, LanRoomManager.TEAM_BLACK,
                LanRoomManager.TEAM_WHITE
        };
        new AlertDialog.Builder(this).setTitle("Move " + playerName)
                .setItems(labels, (dialog, which) -> roomManager.assignPlayerTeam(playerId, ids[which]))
                .setNegativeButton("CANCEL", null).show();
    }

    private void addTeamHeader(LinearLayout parent, String title, int count, int accent) {
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        TextView heading = new TextView(this);
        heading.setText("●  " + title);
        heading.setTextColor(accent);
        heading.setTextSize(16);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(heading, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView total = new TextView(this);
        total.setText(count + " PLAYERS");
        total.setTextColor(Color.WHITE);
        total.setTextSize(11);
        total.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(total);
        parent.addView(header);
    }

    // =====================================================================================
    //  LanRoomManager.Listener (called on main thread)
    @Override
    public void onLobbyUpdated(String roomCode, String localIp, boolean isHost, int localId,
                               List<LanRoomManager.PlayerInfo> players) {
        showRoomGroup(isHost);
        tvRoomCode.setText(localIp != null && !localIp.isEmpty() ? "CODE " + roomCode + "  (" + localIp + ")" : "CODE " + roomCode);

        StringBuilder sb = new StringBuilder();
        for (LanRoomManager.PlayerInfo p : players) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(p.name)
              .append("  [").append(LanRoomManager.colorName(p.colorId)).append("]")
              .append("  ").append(LanRoomManager.teamLabel(p.teamId)).append(" TEAM")
              .append("  HP:").append(p.hp)
              .append("  PTS:").append(p.score);
            if (p.id == localId) sb.append("  (YOU)");
        }
        tvRoomPlayers.setText(sb.toString());
        renderTeamCards(players, isHost, localId);

        gameView.setEnemyColorMask(roomManager.getEnemyColorMask());
        if (inMatch) {
            roundHudText = roomManager.getScoreboardText();
            gameView.setRoomHudText(roundHudText);
        } else {
            gameView.setRoomHudText("ROOM " + roomCode + " · " + players.size() + "P · TEAM " + LanRoomManager.colorName(roomManager.getTeamColorId()));
        }
        btnRestartMatch.setVisibility(inMatch && isHost ? View.VISIBLE : View.GONE);
        btnTeamColor.setText("TEAM COLOR: " + LanRoomManager.teamLabel(roomManager.getTeamColorId()));
        btnTeamColor.setEnabled(isHost);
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
    public void onRoundStarted(int roundNumber, int bestOfRounds, int winCondition) {
        if (!inMatch) enterMatch();
        else {
            gameView.requestMatchReset();
            gameView.setInputEnabled(true);
        }
        roundHudText = roomManager != null ? roomManager.getScoreboardText()
                : "ROUND " + roundNumber + "/" + bestOfRounds;
        gameView.setRoomHudText(roundHudText);
        btnRestartMatch.setVisibility(roomManager != null && roomManager.isHost() ? View.VISIBLE : View.GONE);
    }

    @Override
    public void onRoundStatus(String message) {
        roundHudText = message;
        gameView.setRoomHudText(roundHudText);
    }

    @Override
    public void onRoundEnded(String message, boolean matchFinished) {
        gameView.setInputEnabled(false);
        roundHudText = matchFinished ? "MATCH COMPLETE" : "ROUND COMPLETE";
        gameView.setRoomHudText(roundHudText);
        if (matchFinished) {
            new AlertDialog.Builder(this)
                    .setTitle("Match Results")
                    .setMessage(message)
                    .setCancelable(false)
                    .setPositiveButton("BACK TO LOBBY", (dialog, which) -> leaveMatchToLobby())
                    .show();
        } else {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        }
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

    @Override
    public void onTeamColorChanged(int colorId) {
        btnTeamColor.setText("TEAM COLOR: " + LanRoomManager.teamLabel(colorId));
        gameView.setRoomHudText(inMatch ? roomManager.getScoreboardText()
                : "ROOM " + roomManager.getRoomCode() + " · TEAM " + LanRoomManager.colorName(colorId));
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
        gameView.setInputEnabled(false);
        gameView.setVisibility(View.GONE);
        btnLeaveMatch.setVisibility(View.GONE);
        btnRestartMatch.setVisibility(View.GONE);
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
        btnRestartMatch.setVisibility(View.GONE);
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
