package com.example.lasertag;

import android.os.Handler;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lightweight zero-dependency local Wi-Fi / hotspot multiplayer room manager.
 *
 * Host creates a 4-letter room code, opens a TCP server (port 45455), and broadcasts UDP beacons
 * (port 45454) every second so nearby phones on the same Wi-Fi/hotspot can auto-discover the room.
 * Clients can also enter the host IP manually if a hotspot blocks UDP broadcast packets.
 *
 * Line-based protocol:
 *   Client -> Host: JOIN|name
 *                   SHOT|targetColorId
 *                   RESET
 *   Host -> All:    WELCOME|playerId|roomCode|colorId
 *                   ROSTER|id,name,colorId,hp,score;...
 *                   START
 *                   DMG|targetId|amount|shooterId|newHp
 *                   KILL|targetId|shooterId
 *                   HITOK|shooterId|killed(0/1)
 *                   RESET
 *                   LEFT|playerId
 */
public final class LanRoomManager {

    public static final int TCP_PORT = 45455;
    public static final int UDP_PORT = 45454;
    public static final int MAX_PLAYERS = 6;
    public static final int MAX_HP = 100;
    public static final int SHOT_DAMAGE = 15;
    public static final int WIN_LAST_TEAM_STANDING = 0;
    public static final int WIN_HIGHEST_SCORE = 1;
    private static final int ROUND_DURATION_SECONDS = 90;
    private static final long NEXT_ROUND_DELAY_MS = 4500L;

    // Color IDs shared with LaserGameView YUV target detector
    public static final int COLOR_NONE = 0;
    public static final int COLOR_RED = 1;
    public static final int COLOR_GREEN = 2;
    public static final int COLOR_CYAN = 3;
    public static final int COLOR_YELLOW = 4;
    // Additional team IDs; these do not change camera detection colors.
    public static final int TEAM_PURPLE = 5;
    public static final int TEAM_ORANGE = 6;
    public static final int TEAM_PINK = 7;
    public static final int TEAM_BLACK = 8;
    public static final int TEAM_WHITE = 9;

    private static final String CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final int[] COLOR_CYCLE = { COLOR_CYAN, COLOR_RED, COLOR_GREEN, COLOR_YELLOW };

    public static final class PlayerInfo {
        public final int id;
        public final String name;
        public final int colorId;
        public int teamId;
        public int hp;
        public int score;

        public PlayerInfo(int id, String name, int colorId, int hp, int score) {
            this(id, name, colorId, COLOR_CYAN, hp, score);
        }

        public PlayerInfo(int id, String name, int colorId, int teamId, int hp, int score) {
            this.id = id;
            this.name = name;
            this.colorId = colorId;
            this.teamId = teamId;
            this.hp = hp;
            this.score = score;
        }
    }

    public interface Listener {
        void onLobbyUpdated(String roomCode, String localIp, boolean isHost, int localId, List<PlayerInfo> players);
        void onStatus(String message);
        void onMatchStarted();
        void onDamageTaken(int amount, int newHp);
        void onShotResult(boolean hit, boolean killed, int myScore);
        void onMatchReset();
        void onRoundStarted(int roundNumber, int bestOfRounds, int winCondition);
        void onRoundStatus(String message);
        void onRoundEnded(String message, boolean matchFinished);
        void onTeamColorChanged(int colorId);
        void onDisconnected(String reason);
    }

    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService ioPool = Executors.newCachedThreadPool();
    private final Random rnd = new Random();

    private volatile boolean active = false;
    private volatile boolean isHost = false;
    private volatile String roomCode = "";
    private volatile int localPlayerId = -1;
    private volatile int localColorId = COLOR_NONE;
    private volatile int localScore = 0;
    private volatile String localIp = "";
    private volatile int shotDamage = SHOT_DAMAGE;
    private volatile boolean requireColorMatch = true;
    // Shared cosmetic team color; independent from per-player color/detection logic.
    private volatile int teamColorId = COLOR_CYAN;

    // Host state
    private ServerSocket serverSocket;
    private DatagramSocket beaconSocket;
    private Thread acceptThread;
    private Thread beaconThread;
    private final CopyOnWriteArrayList<ClientSession> sessions = new CopyOnWriteArrayList<>();
    private final List<PlayerInfo> hostPlayers = new ArrayList<>();
    private int nextId = 2;

    // Client state
    private Socket clientSocket;
    private BufferedWriter clientOut;
    private Thread clientReadThread;
    private Thread discoverThread;
    private final List<PlayerInfo> cachedPlayers = new ArrayList<>();

    // Host-authoritative match / round state.
    private volatile int bestOfRounds = 3;
    private volatile int winCondition = WIN_LAST_TEAM_STANDING;
    private volatile int currentRound = 1;
    private final int[] teamRoundWins = new int[10];
    private volatile boolean roundInProgress = false;
    private volatile boolean matchFinished = false;
    private int roundSecondsRemaining = ROUND_DURATION_SECONDS;
    private Runnable roundTimerRunnable;
    private Runnable nextRoundRunnable;

    private final class ClientSession {
        final int id;
        final Socket socket;
        final BufferedWriter out;
        final ExecutorService sendQueue = Executors.newSingleThreadExecutor();
        volatile boolean alive = true;

        ClientSession(int id, Socket socket, BufferedWriter out) {
            this.id = id;
            this.socket = socket;
            this.out = out;
        }

        void send(String line) {
            if (!alive) return;
            sendQueue.execute(() -> {
                try {
                    synchronized (out) {
                        out.write(line);
                        out.write('\n');
                        out.flush();
                    }
                } catch (IOException e) {
                    close();
                }
            });
        }

        void close() {
            alive = false;
            sendQueue.shutdownNow();
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    public LanRoomManager(Listener listener) {
        this.listener = listener;
    }

    public static String colorName(int colorId) {
        switch (colorId) {
            case COLOR_RED:    return "RED";
            case COLOR_GREEN:  return "GREEN";
            case COLOR_CYAN:   return "CYAN";
            case COLOR_YELLOW: return "YELLOW";
            case TEAM_PURPLE: return "PURPLE";
            case TEAM_ORANGE: return "ORANGE";
            case TEAM_PINK: return "PINK";
            case TEAM_BLACK: return "BLACK";
            case TEAM_WHITE: return "WHITE";
            default:           return "NONE";
        }
    }

    public static int colorHex(int colorId) {
        switch (colorId) {
            case COLOR_RED:    return 0xFFFF3B30;
            case COLOR_GREEN:  return 0xFF34C759;
            case COLOR_CYAN:   return 0xFF00E5FF;
            case COLOR_YELLOW: return 0xFFFFCC00;
            case TEAM_PURPLE: return 0xFFB56BFF;
            case TEAM_ORANGE: return 0xFFFF8A00;
            case TEAM_PINK: return 0xFFFF69B4;
            case TEAM_BLACK: return 0xFF20242A;
            case TEAM_WHITE: return 0xFFF5F5F5;
            default:           return 0xFFFFFFFF;
        }
    }

    public static String colorSymbol(int colorId) {
        switch (colorId) {
            case COLOR_RED: return "🔴";
            case COLOR_GREEN: return "🟢";
            case COLOR_CYAN: return "🔵";
            case COLOR_YELLOW: return "🟡";
            case TEAM_PURPLE: return "🟣";
            case TEAM_ORANGE: return "🟠";
            case TEAM_PINK: return "🩷";
            case TEAM_BLACK: return "⚫";
            case TEAM_WHITE: return "⚪";
            default: return "⚪";
        }
    }

    public static String teamLabel(int teamId) { return colorSymbol(teamId) + " " + colorName(teamId); }

    public boolean isActive() { return active; }
    public boolean isHost() { return isHost; }
    public String getRoomCode() { return roomCode; }
    public int getLocalPlayerId() { return localPlayerId; }
    public int getLocalColorId() { return localColorId; }
    public String getLocalIp() { return localIp; }
    public int getShotDamage() { return shotDamage; }
    public void setShotDamage(int dmg) { shotDamage = Math.max(5, Math.min(100, dmg)); }
    public boolean isRequireColorMatch() { return requireColorMatch; }
    public int getTeamColorId() { return teamColorId; }
    public void setTeamColor(int colorId) {
        if (!isHost || !active) return;
        if (!isValidTeam(colorId)) return;
        teamColorId = colorId;
        broadcastToAll("TEAMCOLOR|" + colorId);
        main.post(() -> listener.onTeamColorChanged(colorId));
    }

    /** Host-only team assignment. Team IDs are separate from player detection colors. */
    public void assignPlayerTeam(int playerId, int teamId) {
        if (!isHost || !active) return;
        if (!isValidTeam(teamId)) return;
        boolean changed = false;
        synchronized (hostPlayers) {
            for (PlayerInfo p : hostPlayers) {
                if (p.id == playerId) {
                    p.teamId = teamId;
                    changed = true;
                    break;
                }
            }
        }
        if (changed) broadcastRoster();
    }

    private static boolean isValidTeam(int teamId) {
        return teamId >= COLOR_RED && teamId <= TEAM_WHITE;
    }
    public void setRequireColorMatch(boolean req) { requireColorMatch = req; }

    /** Bitmask of living enemy colors (bit 1<<colorId). */
    public synchronized int getEnemyColorMask() {
        int mask = 0;
        for (PlayerInfo p : cachedPlayers) {
            if (p.id != localPlayerId && p.hp > 0 && p.colorId > 0) {
                mask |= (1 << p.colorId);
            }
        }
        return mask;
    }

    public int getPlayerCount() {
        synchronized (cachedPlayers) { return cachedPlayers.size(); }
    }

    /** Compact live team scoreboard for the in-game HUD. */
    public String getScoreboardText() {
        int[] scores = new int[10];
        boolean[] present = new boolean[10];
        synchronized (cachedPlayers) {
            for (PlayerInfo p : cachedPlayers) {
                if (isValidTeam(p.teamId)) {
                    present[p.teamId] = true;
                    scores[p.teamId] += p.score;
                }
            }
        }
        StringBuilder out = new StringBuilder("ROUND ").append(currentRound).append("/").append(bestOfRounds).append("  ");
        boolean first = true;
        for (int team = 1; team <= TEAM_WHITE; team++) {
            if (!present[team]) continue;
            if (!first) out.append(" | ");
            out.append(teamLabel(team)).append(" ").append(scores[team]);
            first = false;
        }
        out.append("  · SERIES ");
        first = true;
        for (int team = 1; team <= TEAM_WHITE; team++) {
            if (teamRoundWins[team] <= 0) continue;
            if (!first) out.append(" ");
            out.append(teamLabel(team)).append(" ").append(teamRoundWins[team]);
            first = false;
        }
        if (first) out.append("0");
        if (winCondition == WIN_HIGHEST_SCORE) out.append("  · ").append(roundSecondsRemaining).append("s");
        return out.toString();
    }

    public List<PlayerInfo> getPlayersSnapshot() {
        synchronized (cachedPlayers) {
            List<PlayerInfo> snapshot = new ArrayList<>();
            for (PlayerInfo p : cachedPlayers) {
                snapshot.add(new PlayerInfo(p.id, p.name, p.colorId, p.teamId, p.hp, p.score));
            }
            return snapshot;
        }
    }

    // =====================================================================================
    //  HOST
    // =====================================================================================
    public void hostRoom(String rawName) {
        close();
        active = true;
        isHost = true;
        roomCode = generateCode();
        localPlayerId = 1;
        localColorId = COLOR_CYCLE[0];
        localScore = 0;
        localIp = findLocalIpv4();

        String name = sanitize(rawName, "HOST");
        synchronized (hostPlayers) {
            hostPlayers.clear();
            hostPlayers.add(new PlayerInfo(1, name, localColorId, MAX_HP, 0));
        }
        nextId = 2;
        syncCachedFromHost();

        postStatus("Room " + roomCode + " ready. Share code or IP: " + (localIp.isEmpty() ? "N/A" : localIp));
        postLobby();

        acceptThread = new Thread(this::runHostAccept, "LanHostAccept");
        acceptThread.start();
        beaconThread = new Thread(this::runHostBeacon, "LanHostBeacon");
        beaconThread.start();
    }

    public void startMatchAsHost(int bestOf, int condition) {
        if (!active || !isHost) return;
        if (getPlayerCount() < 2) {
            postStatus("At least 2 players are needed to start.");
            return;
        }
        bestOfRounds = Math.max(1, Math.min(15, bestOf));
        if (bestOfRounds % 2 == 0) bestOfRounds++;
        winCondition = condition == WIN_HIGHEST_SCORE ? WIN_HIGHEST_SCORE : WIN_LAST_TEAM_STANDING;
        if (winCondition == WIN_LAST_TEAM_STANDING && !hasAtLeastTwoTeams()) {
            postStatus("Assign players to at least two teams before starting.");
            return;
        }
        currentRound = 1;
        for (int i = 0; i < teamRoundWins.length; i++) teamRoundWins[i] = 0;
        matchFinished = false;
        if (nextRoundRunnable != null) main.removeCallbacks(nextRoundRunnable);
        startRoundAsHost();
    }

    /** Host-only restart: replay the current round without clearing match wins. */
    public void resetMatch() {
        if (!active || !isHost || matchFinished) return;
        if (nextRoundRunnable != null) main.removeCallbacks(nextRoundRunnable);
        startRoundAsHost();
    }

    private void startRoundAsHost() {
        if (!active || !isHost || matchFinished) return;
        cancelRoundTimer();
        resetHostMatchState();
        roundInProgress = true;
        roundSecondsRemaining = ROUND_DURATION_SECONDS;
        broadcastToAll("MATCHCFG|" + bestOfRounds + "|" + winCondition + "|" + currentRound + "|" + winsCsv());
        broadcastToAll("ROUNDSTART|" + currentRound);
        broadcastRoster();
        main.post(() -> listener.onRoundStarted(currentRound, bestOfRounds, winCondition));
        if (winCondition == WIN_HIGHEST_SCORE) startRoundTimer();
    }

    private void startRoundTimer() {
        cancelRoundTimer();
        roundTimerRunnable = new Runnable() {
            @Override public void run() {
                if (!active || !isHost || !roundInProgress || winCondition != WIN_HIGHEST_SCORE) return;
                roundSecondsRemaining--;
                broadcastToAll("TICK|" + roundSecondsRemaining);
                main.post(() -> listener.onRoundStatus("ROUND " + currentRound + "/" + bestOfRounds
                        + " · " + roundSecondsRemaining + "s remaining"));
                if (roundSecondsRemaining <= 0) {
                    finishRound(highestScoringTeam());
                } else {
                    main.postDelayed(this, 1000L);
                }
            }
        };
        main.postDelayed(roundTimerRunnable, 1000L);
    }

    private void cancelRoundTimer() {
        if (roundTimerRunnable != null) main.removeCallbacks(roundTimerRunnable);
        roundTimerRunnable = null;
    }

    private void finishRound(int winnerTeam) {
        if (!isHost || !roundInProgress || matchFinished) return;
        roundInProgress = false;
        cancelRoundTimer();
        if (isValidTeam(winnerTeam)) teamRoundWins[winnerTeam]++;
        int winsNeeded = (bestOfRounds / 2) + 1;
        boolean finalRound = (isValidTeam(winnerTeam) && teamRoundWins[winnerTeam] >= winsNeeded)
                || currentRound >= bestOfRounds;
        matchFinished = finalRound;
        String result = roundResultText(winnerTeam, finalRound);
        broadcastToAll("ROUNDEND|" + winnerTeam + "|" + currentRound + "|" + winsCsv() + "|" + (finalRound ? 1 : 0));
        main.post(() -> listener.onRoundEnded(result, finalRound));
        if (!finalRound) {
            nextRoundRunnable = () -> {
                if (active && isHost && !matchFinished) {
                    currentRound++;
                    startRoundAsHost();
                }
            };
            main.postDelayed(nextRoundRunnable, NEXT_ROUND_DELAY_MS);
        }
    }

    private boolean hasAtLeastTwoTeams() {
        boolean[] present = new boolean[10];
        int count = 0;
        synchronized (hostPlayers) {
            for (PlayerInfo p : hostPlayers) {
                if (isValidTeam(p.teamId) && !present[p.teamId]) {
                    present[p.teamId] = true;
                    count++;
                }
            }
        }
        return count >= 2;
    }

    private void checkLastTeamStanding() {
        if (!isHost || !roundInProgress || winCondition != WIN_LAST_TEAM_STANDING) return;
        boolean[] aliveTeams = new boolean[10];
        int aliveCount = 0;
        int lastTeam = 0;
        synchronized (hostPlayers) {
            for (PlayerInfo p : hostPlayers) {
                if (p.hp > 0 && isValidTeam(p.teamId)) {
                    if (!aliveTeams[p.teamId]) aliveCount++;
                    aliveTeams[p.teamId] = true;
                    lastTeam = p.teamId;
                }
            }
        }
        if (aliveCount <= 1) finishRound(aliveCount == 1 ? lastTeam : 0);
    }

    private int highestScoringTeam() {
        int[] scores = new int[10];
        boolean[] present = new boolean[10];
        synchronized (hostPlayers) {
            for (PlayerInfo p : hostPlayers) {
                if (isValidTeam(p.teamId)) {
                    present[p.teamId] = true;
                    scores[p.teamId] += p.score;
                }
            }
        }
        int winner = 0, best = -1;
        boolean tie = false;
        for (int team = 1; team < present.length; team++) {
            if (!present[team]) continue;
            if (scores[team] > best) { best = scores[team]; winner = team; tie = false; }
            else if (scores[team] == best) tie = true;
        }
        return tie ? 0 : winner;
    }

    private String winsCsv() {
        StringBuilder csv = new StringBuilder();
        for (int team = 1; team <= TEAM_WHITE; team++) {
            if (team > 1) csv.append(',');
            csv.append(teamRoundWins[team]);
        }
        return csv.toString();
    }

    private void applyWinsCsv(String csv) {
        String[] values = csv.split(",");
        for (int i = 1; i <= TEAM_WHITE; i++) teamRoundWins[i] = values.length >= i ? parseIntSafe(values[i - 1], 0) : 0;
    }

    private String roundResultText(int winnerTeam, boolean finalMatch) {
        StringBuilder out = new StringBuilder(finalMatch ? "MATCH COMPLETE" : "ROUND " + currentRound + " COMPLETE");
        out.append(" · ");
        out.append(isValidTeam(winnerTeam) ? teamLabel(winnerTeam) + " TEAM WINS" : "DRAW");
        out.append("\nSeries: ");
        boolean first = true;
        for (int team = 1; team <= TEAM_WHITE; team++) {
            if (teamRoundWins[team] > 0) {
                if (!first) out.append("  ");
                out.append(colorName(team)).append(" ").append(teamRoundWins[team]);
                first = false;
            }
        }
        if (first) out.append("No round wins yet");
        if (!finalMatch) out.append("\nNext round starts shortly...");
        return out.toString();
    }

    private void resetHostMatchState() {
        synchronized (hostPlayers) {
            for (PlayerInfo p : hostPlayers) {
                p.hp = MAX_HP;
                p.score = 0;
            }
        }
        localScore = 0;
        syncCachedFromHost();
    }

    private void runHostAccept() {
        try {
            serverSocket = new ServerSocket(TCP_PORT);
            serverSocket.setReuseAddress(true);
            while (active && isHost) {
                Socket sock = serverSocket.accept();
                if (!active) {
                    sock.close();
                    break;
                }
                sock.setTcpNoDelay(true);
                ioPool.execute(() -> handleHostClient(sock));
            }
        } catch (IOException e) {
            if (active) postDisconnected("Host socket closed");
        }
    }

    private void handleHostClient(Socket sock) {
        ClientSession session = null;
        try {
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
            BufferedWriter out = new BufferedWriter(
                    new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8));

            String joinLine = in.readLine();
            if (joinLine == null || !joinLine.startsWith("JOIN|")) {
                sock.close();
                return;
            }
            int pid;
            int colorId;
            String pname = sanitize(joinLine.substring(5), "PLAYER");
            synchronized (hostPlayers) {
                if (roundInProgress || matchFinished) {
                    out.write("IN_PROGRESS\n");
                    out.flush();
                    sock.close();
                    return;
                }
                if (hostPlayers.size() >= MAX_PLAYERS) {
                    out.write("FULL\n");
                    out.flush();
                    sock.close();
                    return;
                }
                pid = nextId++;
                colorId = pickNextColor();
                int teamId = pickNextTeam();
                hostPlayers.add(new PlayerInfo(pid, pname, colorId, teamId, MAX_HP, 0));
            }
            session = new ClientSession(pid, sock, out);
            sessions.add(session);
            session.send("WELCOME|" + pid + "|" + roomCode + "|" + colorId);
            session.send("TEAMCOLOR|" + teamColorId);
            broadcastRoster();

            String line;
            while (active && session.alive && (line = in.readLine()) != null) {
                if (line.startsWith("SHOT|")) {
                    int targetColor = parseIntSafe(line.substring(5), COLOR_NONE);
                    processShotOnHost(pid, targetColor);
                } // Match controls are host-only; clients cannot reset or change round state.
            }
        } catch (IOException ignored) {
        } finally {
            if (session != null) {
                sessions.remove(session);
                session.close();
                synchronized (hostPlayers) {
                    for (int i = hostPlayers.size() - 1; i >= 0; i--) {
                        if (hostPlayers.get(i).id == session.id) hostPlayers.remove(i);
                    }
                }
                broadcastToAll("LEFT|" + session.id);
                broadcastRoster();
                checkLastTeamStanding();
            } else {
                try { sock.close(); } catch (IOException ignored) {}
            }
        }
    }

    private void runHostBeacon() {
        try {
            beaconSocket = new DatagramSocket();
            beaconSocket.setBroadcast(true);
            InetAddress bcast = InetAddress.getByName("255.255.255.255");
            while (active && isHost) {
                int count;
                synchronized (hostPlayers) { count = hostPlayers.size(); }
                String msg = "LT_BEACON|" + roomCode + "|" + TCP_PORT + "|" + count;
                byte[] data = msg.getBytes(StandardCharsets.UTF_8);
                try {
                    beaconSocket.send(new DatagramPacket(data, data.length, bcast, UDP_PORT));
                } catch (IOException ignored) {}
                // Also try subnet broadcast (helps on some Android hotspots)
                InetAddress subnetBcast = findSubnetBroadcast();
                if (subnetBcast != null && !subnetBcast.equals(bcast)) {
                    try {
                        beaconSocket.send(new DatagramPacket(data, data.length, subnetBcast, UDP_PORT));
                    } catch (IOException ignored) {}
                }
                try { Thread.sleep(1000L); } catch (InterruptedException e) { break; }
            }
        } catch (IOException ignored) {
        } finally {
            if (beaconSocket != null) {
                beaconSocket.close();
                beaconSocket = null;
            }
        }
    }

    private int pickNextTeam() {
        int[] counts = new int[10];
        for (PlayerInfo p : hostPlayers) if (isValidTeam(p.teamId)) counts[p.teamId]++;
        int[] order = { COLOR_CYAN, COLOR_RED, COLOR_GREEN, COLOR_YELLOW,
                TEAM_PURPLE, TEAM_ORANGE, TEAM_PINK, TEAM_WHITE };
        int selected = order[0];
        for (int team : order) if (counts[team] < counts[selected]) selected = team;
        return selected;
    }

    private int pickNextColor() {
        // Prefer an unused color from COLOR_CYCLE
        for (int c : COLOR_CYCLE) {
            boolean used = false;
            for (PlayerInfo p : hostPlayers) {
                if (p.colorId == c) { used = true; break; }
            }
            if (!used) return c;
        }
        return COLOR_CYCLE[(nextId - 1) % COLOR_CYCLE.length];
    }

    private void processShotOnHost(int shooterId, int targetColorId) {
        boolean needColor = requireColorMatch;
        if (needColor && targetColorId == COLOR_NONE) return;
        int dmg = shotDamage;
        PlayerInfo shooter = null;
        PlayerInfo target = null;
        synchronized (hostPlayers) {
            for (PlayerInfo p : hostPlayers) {
                if (p.id == shooterId) shooter = p;
                if (p.id != shooterId && p.hp > 0 && target == null) {
                    if (!needColor || p.colorId == targetColorId) {
                        target = p;
                    }
                }
            }
            if (shooter == null || target == null || shooter.hp <= 0) return;

            target.hp = Math.max(0, target.hp - dmg);
            boolean killed = target.hp == 0;
            shooter.score += killed ? 100 : dmg;

            int newHp = target.hp;
            int newScore = shooter.score;
            int targetId = target.id;
            if (shooterId == localPlayerId) localScore = newScore;

            broadcastToAll("DMG|" + targetId + "|" + dmg + "|" + shooterId + "|" + newHp);
            broadcastToAll("HITOK|" + shooterId + "|" + (killed ? "1" : "0") + "|" + newScore);
            if (killed) {
                broadcastToAll("KILL|" + targetId + "|" + shooterId);
            }

            if (targetId == localPlayerId) {
                main.post(() -> listener.onDamageTaken(dmg, newHp));
            }
            if (shooterId == localPlayerId) {
                main.post(() -> listener.onShotResult(true, killed, newScore));
            }
        }
        broadcastRoster();
        checkLastTeamStanding();
    }

    private void broadcastRoster() {
        StringBuilder sb = new StringBuilder("ROSTER|");
        synchronized (hostPlayers) {
            for (int i = 0; i < hostPlayers.size(); i++) {
                PlayerInfo p = hostPlayers.get(i);
                if (i > 0) sb.append(';');
                sb.append(p.id).append(',')
                  .append(p.name).append(',')
                  .append(p.colorId).append(',')
                  .append(p.hp).append(',')
                  .append(p.score).append(',')
                  .append(p.teamId);
            }
        }
        broadcastToAll(sb.toString());
        syncCachedFromHost();
        postLobby();
    }

    private void broadcastToAll(String line) {
        for (ClientSession s : sessions) s.send(line);
    }

    private void syncCachedFromHost() {
        synchronized (cachedPlayers) {
            cachedPlayers.clear();
            synchronized (hostPlayers) {
                for (PlayerInfo p : hostPlayers) {
                    cachedPlayers.add(new PlayerInfo(p.id, p.name, p.colorId, p.teamId, p.hp, p.score));
                }
            }
        }
    }

    // =====================================================================================
    //  CLIENT / JOIN
    // =====================================================================================
    public void joinRoom(String rawCode, String rawName, String optionalHostIp) {
        close();
        String code = rawCode == null ? "" : rawCode.trim().toUpperCase();
        if (code.length() != 4) {
            postStatus("Enter a 4-letter room code.");
            return;
        }
        active = true;
        isHost = false;
        roomCode = code;
        localIp = findLocalIpv4();
        String name = sanitize(rawName, "PLAYER");
        String manualIp = optionalHostIp == null ? "" : optionalHostIp.trim();

        if (!manualIp.isEmpty()) {
            postStatus("Connecting to " + manualIp + "...");
            ioPool.execute(() -> connectClient(manualIp, TCP_PORT, name));
        } else {
            postStatus("Searching Wi-Fi for room " + code + "...");
            discoverThread = new Thread(() -> discoverAndConnect(code, name), "LanDiscover");
            discoverThread.start();
        }
    }

    private void discoverAndConnect(String code, String name) {
        DatagramSocket ds = null;
        try {
            ds = new DatagramSocket(null);
            ds.setReuseAddress(true);
            ds.bind(new InetSocketAddress(UDP_PORT));
            ds.setSoTimeout(7000);
            byte[] buf = new byte[256];
            long deadline = System.currentTimeMillis() + 7000L;
            while (active && System.currentTimeMillis() < deadline) {
                DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                ds.receive(pkt);
                String msg = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                if (msg.startsWith("LT_BEACON|")) {
                    String[] parts = msg.split("\\|");
                    if (parts.length >= 3 && code.equals(parts[1])) {
                        String hostIp = pkt.getAddress().getHostAddress();
                        int port = parseIntSafe(parts[2], TCP_PORT);
                        connectClient(hostIp, port, name);
                        return;
                    }
                }
            }
            if (active) {
                postDisconnected("Room " + code + " not found. Try entering Host IP.");
            }
        } catch (SocketTimeoutException e) {
            if (active) postDisconnected("Room " + code + " not found. Try entering Host IP.");
        } catch (IOException e) {
            if (active) postDisconnected("Discovery error. Try entering Host IP.");
        } finally {
            if (ds != null) ds.close();
        }
    }

    private void connectClient(String hostIp, int port, String name) {
        try {
            Socket sock = new Socket();
            sock.connect(new InetSocketAddress(hostIp, port), 4000);
            sock.setTcpNoDelay(true);
            clientSocket = sock;
            clientOut = new BufferedWriter(
                    new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8));
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));

            sendClientLine("JOIN|" + name);
            clientReadThread = Thread.currentThread();

            String line;
            while (active && (line = in.readLine()) != null) {
                handleClientLine(line);
            }
            if (active) postDisconnected("Disconnected from host");
        } catch (IOException e) {
            if (active) postDisconnected("Could not connect to " + hostIp);
        }
    }

    private void handleClientLine(String line) {
        if (line.equals("FULL")) {
            postDisconnected("Room is full (max " + MAX_PLAYERS + " players).");
        } else if (line.equals("IN_PROGRESS")) {
            postDisconnected("A match is already in progress. Join after it ends.");
        } else if (line.startsWith("WELCOME|")) {
            String[] p = line.split("\\|");
            if (p.length >= 4) {
                localPlayerId = parseIntSafe(p[1], -1);
                roomCode = p[2];
                localColorId = parseIntSafe(p[3], COLOR_RED);
                localScore = 0;
                postStatus("Joined " + roomCode + "! Wear/show " + colorName(localColorId) + ".");
            }
        } else if (line.startsWith("TEAMCOLOR|")) {
            int selected = parseIntSafe(line.substring(10), COLOR_CYAN);
            if (isValidTeam(selected)) {
                teamColorId = selected;
                main.post(() -> listener.onTeamColorChanged(selected));
            }
        } else if (line.startsWith("MATCHCFG|")) {
            String[] p = line.split("\\|");
            if (p.length >= 5) {
                bestOfRounds = Math.max(1, parseIntSafe(p[1], 3));
                winCondition = parseIntSafe(p[2], WIN_LAST_TEAM_STANDING);
                currentRound = Math.max(1, parseIntSafe(p[3], 1));
                applyWinsCsv(p[4]);
            }
        } else if (line.startsWith("ROUNDSTART|")) {
            currentRound = parseIntSafe(line.substring(11), 1);
            roundSecondsRemaining = ROUND_DURATION_SECONDS;
            roundInProgress = true;
            main.post(() -> listener.onRoundStarted(currentRound, bestOfRounds, winCondition));
        } else if (line.startsWith("TICK|")) {
            int seconds = parseIntSafe(line.substring(5), 0);
            roundSecondsRemaining = seconds;
            main.post(() -> listener.onRoundStatus("ROUND " + currentRound + "/" + bestOfRounds
                    + " · " + seconds + "s remaining"));
        } else if (line.startsWith("ROUNDEND|")) {
            String[] p = line.split("\\|");
            if (p.length >= 5) {
                int winner = parseIntSafe(p[1], 0);
                currentRound = parseIntSafe(p[2], currentRound);
                applyWinsCsv(p[3]);
                boolean finished = "1".equals(p[4]);
                roundInProgress = false;
                String result = roundResultText(winner, finished);
                main.post(() -> listener.onRoundEnded(result, finished));
            }
        } else if (line.startsWith("ROSTER|")) {
            parseRoster(line.substring(7));
            postLobby();
        } else if (line.equals("START")) {
            main.post(listener::onMatchStarted);
        } else if (line.startsWith("DMG|")) {
            String[] p = line.split("\\|");
            if (p.length >= 5) {
                int targetId = parseIntSafe(p[1], -1);
                int amount = parseIntSafe(p[2], SHOT_DAMAGE);
                int newHp = parseIntSafe(p[4], MAX_HP);
                if (targetId == localPlayerId) {
                    main.post(() -> listener.onDamageTaken(amount, newHp));
                }
            }
        } else if (line.startsWith("HITOK|")) {
            String[] p = line.split("\\|");
            if (p.length >= 4) {
                int shooterId = parseIntSafe(p[1], -1);
                boolean killed = "1".equals(p[2]);
                int newScore = parseIntSafe(p[3], localScore);
                if (shooterId == localPlayerId) {
                    localScore = newScore;
                    main.post(() -> listener.onShotResult(true, killed, newScore));
                }
            }
        } else if (line.equals("RESET")) {
            localScore = 0;
            main.post(listener::onMatchReset);
        }
    }

    private void parseRoster(String payload) {
        synchronized (cachedPlayers) {
            cachedPlayers.clear();
            if (payload.isEmpty()) return;
            String[] entries = payload.split(";");
            for (String e : entries) {
                String[] f = e.split(",");
                if (f.length >= 5) {
                    int team = f.length >= 6 ? parseIntSafe(f[5], COLOR_CYAN) : COLOR_CYAN;
                    if (!isValidTeam(team)) team = COLOR_CYAN;
                    cachedPlayers.add(new PlayerInfo(
                            parseIntSafe(f[0], -1),
                            f[1],
                            parseIntSafe(f[2], COLOR_NONE),
                            team,
                            parseIntSafe(f[3], MAX_HP),
                            parseIntSafe(f[4], 0)
                    ));
                }
            }
        }
    }

    private void sendClientLine(String line) {
        BufferedWriter out = clientOut;
        if (out == null) return;
        ioPool.execute(() -> {
            try {
                synchronized (out) {
                    out.write(line);
                    out.write('\n');
                    out.flush();
                }
            } catch (IOException e) {
                if (active) postDisconnected("Connection lost");
            }
        });
    }

    // =====================================================================================
    //  Local shot forwarding
    // =====================================================================================
    public void sendShot(int detectedColorId) {
        if (!active) return;
        if (requireColorMatch && detectedColorId == COLOR_NONE) return;
        if (isHost) {
            ioPool.execute(() -> processShotOnHost(localPlayerId, detectedColorId));
        } else {
            sendClientLine("SHOT|" + detectedColorId);
        }
    }

    // =====================================================================================
    //  Cleanup & helpers
    // =====================================================================================
    public void close() {
        cancelRoundTimer();
        if (nextRoundRunnable != null) main.removeCallbacks(nextRoundRunnable);
        nextRoundRunnable = null;
        roundInProgress = false;
        matchFinished = false;
        active = false;
        isHost = false;
        roomCode = "";
        localPlayerId = -1;
        localColorId = COLOR_NONE;
        teamColorId = COLOR_CYAN;

        for (ClientSession s : sessions) s.close();
        sessions.clear();
        if (serverSocket != null) {
            try { serverSocket.close(); } catch (IOException ignored) {}
            serverSocket = null;
        }
        if (beaconSocket != null) {
            beaconSocket.close();
            beaconSocket = null;
        }
        if (clientSocket != null) {
            try { clientSocket.close(); } catch (IOException ignored) {}
            clientSocket = null;
        }
        clientOut = null;
        if (acceptThread != null) { acceptThread.interrupt(); acceptThread = null; }
        if (beaconThread != null) { beaconThread.interrupt(); beaconThread = null; }
        if (discoverThread != null) { discoverThread.interrupt(); discoverThread = null; }
        if (clientReadThread != null) { clientReadThread.interrupt(); clientReadThread = null; }

        synchronized (cachedPlayers) { cachedPlayers.clear(); }
        synchronized (hostPlayers) { hostPlayers.clear(); }
    }

    public void release() {
        close();
        ioPool.shutdownNow();
    }

    private void postStatus(String msg) {
        main.post(() -> listener.onStatus(msg));
    }

    private void postLobby() {
        final List<PlayerInfo> snapshot;
        synchronized (cachedPlayers) {
            snapshot = new ArrayList<>(cachedPlayers);
        }
        final String rc = roomCode;
        final String ip = localIp;
        final boolean h = isHost;
        final int lid = localPlayerId;
        main.post(() -> listener.onLobbyUpdated(rc, ip, h, lid, snapshot));
    }

    private void postDisconnected(String reason) {
        close();
        main.post(() -> listener.onDisconnected(reason));
    }

    private String generateCode() {
        StringBuilder sb = new StringBuilder(4);
        for (int i = 0; i < 4; i++) {
            sb.append(CODE_CHARS.charAt(rnd.nextInt(CODE_CHARS.length())));
        }
        return sb.toString();
    }

    private static String sanitize(String s, String fallback) {
        if (s == null) return fallback;
        String clean = s.replace('|', ' ').replace(';', ' ').replace(',', ' ').trim();
        if (clean.isEmpty()) return fallback;
        return clean.length() > 12 ? clean.substring(0, 12) : clean;
    }

    private static int parseIntSafe(String s, int def) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    private static String findLocalIpv4() {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return "";
    }

    private static InetAddress findSubnetBroadcast() {
        try {
            for (NetworkInterface nif : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!nif.isUp() || nif.isLoopback()) continue;
                for (java.net.InterfaceAddress ia : nif.getInterfaceAddresses()) {
                    if (ia.getAddress() instanceof Inet4Address && ia.getBroadcast() != null) {
                        return ia.getBroadcast();
                    }
                }
            }
        } catch (Exception ignored) {}
        return null;
    }
}