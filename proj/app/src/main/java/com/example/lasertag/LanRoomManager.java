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
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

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
 *                   PROFILE|colorId|teamId
 *                   PING (both directions, every 2s)
 *   Host -> All:    RULES|seconds|bestOf|winsA|winsB|leftScoreA|leftScoreB|colorMatch
 *                   ROUNDEND|winner|winsA|winsB
 *                   END|winner (0 = draw)
 *                   IN_MATCH (join refused)
 *    WELCOME|playerId|roomCode|colorId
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
    public static final int SHOT_DAMAGE = 25;

    public static final long COUNTDOWN_MS = 3100L;
    private static final long INTERMISSION_MS = 4000L;
    private static final int TIMEOUT_MS = 10000;

    // Color IDs shared with LaserGameView YUV target detector
    public static final int COLOR_NONE = 0;
    public static final int COLOR_RED = 1;
    public static final int COLOR_GREEN = 2;
    public static final int COLOR_CYAN = 3;
    public static final int COLOR_YELLOW = 4;
    public static final int COLOR_BLUE = 5;
    public static final int COLOR_PURPLE = 6;
    public static final int COLOR_ORANGE = 7;
    public static final int COLOR_PINK = 8;

    public static final int TEAM_A = 1;
    public static final int TEAM_B = 2;

    private static final String CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final int[] COLOR_CYCLE = { COLOR_CYAN, COLOR_RED, COLOR_GREEN, COLOR_YELLOW,
            COLOR_BLUE, COLOR_PURPLE, COLOR_ORANGE, COLOR_PINK };

    public static final class PlayerInfo {
        public final int id;
        public final String name;
        public final int colorId;
        public final int teamId;
        public int hp;
        public int score;
        public int hits;
        public boolean ready;

        public PlayerInfo(int id, String name, int colorId, int teamId, int hp, int score) {
            this(id, name, colorId, teamId, hp, score, 0);
        }

        public PlayerInfo(int id, String name, int colorId, int teamId, int hp, int score, int hits) {
            this.id = id;
            this.name = name;
            this.colorId = colorId;
            this.teamId = teamId;
            this.hp = hp;
            this.score = score;
            this.hits = hits;
        }
    }

    public interface Listener {
        void onLobbyUpdated(String roomCode, String localIp, boolean isHost, int localId, List<PlayerInfo> players);
        void onStatus(String message);
        void onMatchStarted();
        void onDamageTaken(int amount, int newHp);
        void onShotResult(boolean hit, boolean killed, int myScore);
        void onMatchEnded(int winningTeamId);
        void onMatchReset();
        void onRoundEnded(int winningTeamId, int winsA, int winsB);
        void onRespawned();
        void onReturnToLobby();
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
    private volatile int preferredColorId = COLOR_CYAN;
    private volatile int preferredTeamId = TEAM_A;
    private volatile int localTeamId = TEAM_A;
    private volatile int localScore = 0;
    private volatile boolean matchFinished = false;
    private volatile String localIp = "";
    private volatile int shotDamage = SHOT_DAMAGE;
    private volatile boolean requireColorMatch = true;

    // Host state
    private ServerSocket serverSocket;
    private DatagramSocket beaconSocket;
    private Thread acceptThread;
    private Thread beaconThread;
    private final CopyOnWriteArrayList<ClientSession> sessions = new CopyOnWriteArrayList<>();
    private final List<PlayerInfo> hostPlayers = new ArrayList<>();
    private int nextId = 2;

    // Match state (host is authoritative; clients mirror it for the HUD)
    private final ScheduledExecutorService ticker = Executors.newSingleThreadScheduledExecutor();
    private volatile int generation = 0;
    private volatile int ruleSeconds = 0, ruleBestOf = 0, winsA = 0, winsB = 0, leftA = 0, leftB = 0;
    private volatile boolean matchRunning = false, roundActive = false, teamMatch = false;
    private volatile long liveAt = 0L, endsAt = 0L;
    private int pingTick = 0;
    private volatile String teamAName = "A TEAM", teamBName = "B TEAM";
    private volatile int respawnSeconds = 0;
    private static final long AWAY_GRACE_MS = 45000L;      // rejoin window after a drop
    private static final long RESPAWN_PROTECT_MS = 2000L;  // no damage right after respawn
    // All three maps are guarded by hostPlayers.
    private final Map<Integer, Long> awayUntil = new HashMap<>();
    private final Map<Integer, Long> protectUntil = new HashMap<>();
    private final Map<Integer, ClientSession> sessionById = new HashMap<>();

    // Client state
    private ExecutorService clientSender;
    private Socket clientSocket;
    private BufferedWriter clientOut;
    private Thread clientReadThread;
    private Thread discoverThread;
    private final List<PlayerInfo> cachedPlayers = new ArrayList<>();

    private final class ClientSession {
        final int id;
        final Socket socket;
        final BufferedWriter out;
        volatile boolean alive = true;
        private final ExecutorService sender = Executors.newSingleThreadExecutor();

        ClientSession(int id, Socket socket, BufferedWriter out) {
            this.id = id;
            this.socket = socket;
            this.out = out;
        }

        void send(String line) {
            if (!alive) return;
            try { sender.execute(() -> {
                try {
                    synchronized (out) {
                        out.write(line);
                        out.write('\n');
                        out.flush();
                    }
                } catch (IOException e) {
                    close();
                }
            }); } catch (RejectedExecutionException ignored) {}
        }

        void close() {
            alive = false;
            sender.shutdown();
            try { socket.close(); } catch (IOException ignored) {}
        }
    }

    public LanRoomManager(Listener listener) {
        this.listener = listener;
        ticker.scheduleWithFixedDelay(this::tick, 200L, 200L, TimeUnit.MILLISECONDS);
    }

    public static String colorName(int colorId) {
        switch (colorId) {
            case COLOR_RED:    return "RED";
            case COLOR_GREEN:  return "GREEN";
            case COLOR_CYAN:   return "CYAN";
            case COLOR_YELLOW: return "YELLOW";
            case COLOR_BLUE:   return "BLUE";
            case COLOR_PURPLE: return "PURPLE";
            case COLOR_ORANGE: return "ORANGE";
            case COLOR_PINK:   return "PINK";
            default:           return "NONE";
        }
    }

    public static int colorHex(int colorId) {
        switch (colorId) {
            case COLOR_RED:    return 0xFFFF3B30;
            case COLOR_GREEN:  return 0xFF34C759;
            case COLOR_CYAN:   return 0xFF00E5FF;
            case COLOR_YELLOW: return 0xFFFFCC00;
            case COLOR_BLUE:   return 0xFF2979FF;
            case COLOR_PURPLE: return 0xFFAA00FF;
            case COLOR_ORANGE: return 0xFFFF9100;
            case COLOR_PINK:   return 0xFFFF4081;
            default:           return 0xFFFFFFFF;
        }
    }

    public boolean isActive() { return active; }
    public boolean isHost() { return isHost; }
    public String getRoomCode() { return roomCode; }
    public int getLocalPlayerId() { return localPlayerId; }
    public int getLocalColorId() { return localColorId; }
    public void setPreferredColorId(int colorId) {
        if (colorId >= COLOR_RED && colorId <= COLOR_PINK && colorId != preferredColorId) {
            preferredColorId = colorId;
            requestProfile(colorId, localTeamId);
        }
    }
    public void setPreferredTeamId(int teamId) {
        if (teamId == TEAM_A || teamId == TEAM_B) {
            preferredTeamId = teamId;
            requestProfile(localColorId, teamId);
        }
    }
    public int getLocalTeamId() { return localTeamId; }
    public static String teamName(int teamId) { return teamId == TEAM_B ? "TEAM B" : "TEAM A"; }
    public String getLocalIp() { return localIp; }
    public int getShotDamage() { return shotDamage; }
    public void setShotDamage(int dmg) { shotDamage = Math.max(5, Math.min(100, dmg)); }
    public boolean isRequireColorMatch() { return requireColorMatch; }
    public void setRequireColorMatch(boolean req) { requireColorMatch = req; }

    /** Bitmask of living enemy colors (bit 1<<colorId). */
    public int getEnemyColorMask() {
        int mask = 0;
        synchronized (cachedPlayers) {
            for (PlayerInfo p : cachedPlayers) {
                if (p.id != localPlayerId && p.teamId != localTeamId && p.hp > 0 && p.colorId > 0) {
                    mask |= (1 << p.colorId);
                }
            }
        }
        return mask;
    }

    /** bestOf 0 = single elimination round; seconds 0 = no time limit. Call before starting. */
    public void setMatchRules(int seconds, int bestOf) { setMatchRules(seconds, bestOf, 0); }

    /** respawnSecs > 0 only applies to timed single-round matches (Last Standing + timer). */
    public void setMatchRules(int seconds, int bestOf, int respawnSecs) {
        ruleSeconds = Math.max(0, seconds);
        ruleBestOf = Math.max(0, bestOf);
        respawnSeconds = Math.max(0, respawnSecs);
    }
    public int getRespawnSeconds() { return respawnMode() ? respawnSeconds : 0; }
    private boolean respawnMode() { return respawnSeconds > 0 && ruleSeconds > 0 && ruleBestOf == 0; }
    public String getTeamName(int teamId) { return teamId == TEAM_B ? teamBName : teamAName; }

    /** Host only: team names are shared so every phone shows the same ones. */
    public void setTeamNames(String a, String b) {
        teamAName = sanitizeTeam(a, "A TEAM");
        teamBName = sanitizeTeam(b, "B TEAM");
        if (active && isHost) {
            broadcastRules();
            postLobby();
        }
    }

    /** Client: mark this player ready / not ready for the host's lobby. */
    public void setReady(boolean ready) {
        if (active && !isHost) sendClientLine("READY|" + (ready ? 1 : 0));
    }

    /** Names of connected non-host players that are not ready yet. */
    public String notReadyNames() {
        StringBuilder sb = new StringBuilder();
        synchronized (hostPlayers) {
            for (PlayerInfo p : hostPlayers) {
                if (p.id == localPlayerId || p.ready) continue;
                if (sb.length() > 0) sb.append(", ");
                sb.append(p.name);
            }
        }
        return sb.toString();
    }

    private static String sanitizeTeam(String s, String fallback) {
        if (s == null) return fallback;
        String c = s.replace('|', ' ').trim();
        return c.isEmpty() ? fallback : (c.length() > 16 ? c.substring(0, 16) : c);
    }

    public int getBestOf() { return ruleBestOf; }
    public int getWins(int teamId) { return teamId == TEAM_B ? winsB : winsA; }
    /** Points scored by players who have since left, so team totals do not drop. */
    public int getDepartedScore(int teamId) { return teamId == TEAM_B ? leftB : leftA; }
    /** Whole seconds left in a timed round, or -1 if there is no time limit. */
    public int getSecondsLeft() {
        if (ruleSeconds <= 0 || endsAt <= 0L) return -1;
        long ms = Math.min(endsAt - now(), ruleSeconds * 1000L);
        return (int) Math.max(0L, (ms + 999L) / 1000L);
    }

    private static long now() { return System.nanoTime() / 1_000_000L; }

    public synchronized int getPlayerCount() {
        return cachedPlayers.size();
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
        localColorId = preferredColorId;
        localTeamId = preferredTeamId;
        localScore = 0;
        localIp = findLocalIpv4();
        ruleSeconds = 0;
        ruleBestOf = 0;
        respawnSeconds = 0;
        teamAName = "A TEAM";
        teamBName = "B TEAM";

        String name = sanitize(rawName, "HOST");
        synchronized (hostPlayers) {
            hostPlayers.clear();
            hostPlayers.add(new PlayerInfo(1, name, localColorId, localTeamId, MAX_HP, 0));
        }
        nextId = 2;
        syncCachedFromHost();

        postStatus("Room " + roomCode + " ready. Share code or IP: " + (localIp.isEmpty() ? "N/A" : localIp));
        postLobby();

        final int gen = generation;
        acceptThread = new Thread(() -> runHostAccept(gen), "LanHostAccept");
        acceptThread.start();
        beaconThread = new Thread(this::runHostBeacon, "LanHostBeacon");
        beaconThread.start();
    }

    public void startMatchAsHost() {
        if (!active || !isHost) return;
        synchronized (hostPlayers) {
            int a = count(TEAM_A, false), b = count(TEAM_B, false);
            // A lone host may start a practice run; 2+ players need both teams.
            if (hostPlayers.size() > 1 && (a == 0 || b == 0)) {
                postStatus("Both teams need at least one player.");
                return;
            }
            teamMatch = a > 0 && b > 0;
            matchRunning = true;
            winsA = winsB = leftA = leftB = 0;
            for (PlayerInfo p : hostPlayers) {
                p.score = 0;
                p.hits = 0;
            }
            localScore = 0;
            startRound();
        }
    }

    /** Host only, after a match ended: everyone goes back to the lobby to pick mode/time again. */
    public void returnToLobby() {
        if (!active || !isHost) return;
        synchronized (hostPlayers) {
            if (matchRunning) return;
            matchFinished = false;
            roundActive = false;
            endsAt = 0L;
            winsA = winsB = leftA = leftB = 0;
            localScore = 0;
            protectUntil.clear();
            for (Integer id : new ArrayList<>(awayUntil.keySet())) removePlayerLocked(id); // drop players who never came back
            awayUntil.clear();
            for (PlayerInfo p : hostPlayers) {
                p.hp = MAX_HP;
                p.score = 0;
                p.hits = 0;
            }
            broadcastToAll("LOBBY");
            broadcastRules();
            broadcastRoster();
            postIfCurrent(listener::onReturnToLobby);
        }
    }

    /** Host only: restarts the whole match for everyone. */
    public void resetMatch() {
        if (active && isHost) startMatchAsHost();
    }

    private void startRound() {
        synchronized (hostPlayers) {
            for (PlayerInfo p : hostPlayers) p.hp = MAX_HP;
            protectUntil.clear();
            matchFinished = false;
            roundActive = true;
            liveAt = now() + COUNTDOWN_MS;
            endsAt = ruleSeconds > 0 ? liveAt + ruleSeconds * 1000L : 0L;
            broadcastRules();
            broadcastRoster();
            broadcastToAll("START");
            postIfCurrent(listener::onMatchStarted);
        }
    }

    private String rulesLine() {
        return "RULES|" + ruleSeconds + "|" + ruleBestOf + "|" + winsA + "|" + winsB
                + "|" + leftA + "|" + leftB + "|" + (requireColorMatch ? 1 : 0)
                + "|" + teamAName + "|" + teamBName + "|" + respawnSeconds;
    }

    private void broadcastRules() {
        broadcastToAll(rulesLine());
    }

    private int count(int teamId, boolean aliveOnly) {
        int n = 0;
        for (PlayerInfo p : hostPlayers) {
            if (p.teamId == teamId && (!aliveOnly || p.hp > 0)) n++;
        }
        return n;
    }

    /** Caller holds hostPlayers. */
    private void checkRoundOver() {
        if (!matchRunning || !teamMatch) return;
        int a = count(TEAM_A, false), b = count(TEAM_B, false);
        if (a == 0 || b == 0) {                 // a whole team left the room
            endMatch(a > 0 ? TEAM_A : b > 0 ? TEAM_B : 0);
            return;
        }
        if (!roundActive || respawnMode()) return;   // respawn: only the clock ends the match
        boolean aliveA = count(TEAM_A, true) > 0, aliveB = count(TEAM_B, true) > 0;
        if (!aliveA || !aliveB) finishRound(aliveA ? TEAM_A : aliveB ? TEAM_B : 0);
    }

    /** Time limit: more survivors wins, then more total HP, otherwise a draw. */
    private int timeUpWinner() {
        if (respawnMode()) {                       // respawn: kills/score decide
            int a = leftA, b = leftB;
            for (PlayerInfo p : hostPlayers) {
                if (p.teamId == TEAM_A) a += p.score; else b += p.score;
            }
            return a > b ? TEAM_A : b > a ? TEAM_B : 0;
        }
        int diff = count(TEAM_A, true) - count(TEAM_B, true);
        if (diff == 0) {
            for (PlayerInfo p : hostPlayers) diff += p.teamId == TEAM_A ? p.hp : -p.hp;
        }
        return diff > 0 ? TEAM_A : diff < 0 ? TEAM_B : 0;
    }

    private void finishRound(int winner) {
        roundActive = false;
        endsAt = 0L;
        if (winner == TEAM_A) winsA++;
        else if (winner == TEAM_B) winsB++;
        int needed = ruleBestOf / 2 + 1;
        if (ruleBestOf <= 1 || winsA >= needed || winsB >= needed) {
            endMatch(winner);
            return;
        }
        broadcastRoster();
        broadcastRules();
        broadcastToAll("ROUNDEND|" + winner + "|" + winsA + "|" + winsB);
        final int a = winsA, b = winsB, gen = generation;
        final long roundStamp = liveAt;
        postIfCurrent(() -> listener.onRoundEnded(winner, a, b));
        ticker.schedule(() -> {
            synchronized (hostPlayers) {
                // Skip if the room closed or the host restarted in the meantime.
                if (gen == generation && matchRunning && !roundActive && liveAt == roundStamp) startRound();
            }
        }, INTERMISSION_MS, TimeUnit.MILLISECONDS);
    }

    private void endMatch(int winner) {
        broadcastRoster();                     // final scores first, so every phone shows the same totals
        matchRunning = false;
        roundActive = false;
        matchFinished = true;
        endsAt = 0L;
        broadcastRules();
        broadcastToAll("END|" + winner);
        postIfCurrent(() -> listener.onMatchEnded(winner));
    }

    private void tick() {
        try {
            if (!active) return;
            if (++pingTick % 10 == 0) {
                if (isHost) broadcastToAll("PING");
                else sendClientLine("PING");
            }
            if (!isHost) return;
            synchronized (hostPlayers) {
                if (roundActive && endsAt > 0L && now() >= endsAt) {
                    finishRound(timeUpWinner());
                    broadcastRoster();
                }
            }
        } catch (RuntimeException ignored) {}
    }

    private void requestProfile(int colorId, int teamId) {
        if (!active || localPlayerId < 0) return;
        if (!isHost) sendClientLine("PROFILE|" + colorId + "|" + teamId);
        else ioPool.execute(() -> applyProfile(localPlayerId, colorId, teamId));
    }

    /** Lobby-only team/color change; colors stay unique across the room. */
    private void applyProfile(int playerId, int colorId, int teamId) {
        synchronized (hostPlayers) {
            if (matchRunning || (teamId != TEAM_A && teamId != TEAM_B)
                    || colorId < COLOR_RED || colorId > COLOR_PINK) return;
            int index = -1;
            for (int i = 0; i < hostPlayers.size(); i++) {
                PlayerInfo p = hostPlayers.get(i);
                if (p.id == playerId) index = i;
                else if (p.colorId == colorId) return;
            }
            if (index < 0) return;
            PlayerInfo old = hostPlayers.get(index);
            hostPlayers.set(index, new PlayerInfo(old.id, old.name, colorId, teamId,
                    old.hp, old.score, old.hits));
            hostPlayers.get(index).ready = old.ready;
            if (playerId == localPlayerId) {
                localColorId = colorId;
                localTeamId = teamId;
            }
            broadcastRoster();
        }
    }

    private void runHostAccept(int gen) {
        try (ServerSocket server = new ServerSocket()) {
            server.setReuseAddress(true);       // must be set before bind
            server.bind(new InetSocketAddress(TCP_PORT));
            if (gen != generation) return;
            serverSocket = server;
            while (gen == generation) {
                Socket sock = server.accept();
                if (!active) {
                    sock.close();
                    break;
                }
                sock.setTcpNoDelay(true);
                ioPool.execute(() -> handleHostClient(sock, gen));
            }
        } catch (IOException e) {
            if (gen == generation) postDisconnected("Host socket closed");
        }
    }

    private void handleHostClient(Socket sock, int gen) {
        ClientSession session = null;
        try {
            sock.setSoTimeout(TIMEOUT_MS);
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
            int teamId;
            String[] joinParts = joinLine.split("\\|", 4);
            String pname = sanitize(joinParts.length > 1 ? joinParts[1] : "PLAYER", "PLAYER");
            int requestedColor = joinParts.length > 2
                    ? parseIntSafe(joinParts[2], COLOR_NONE) : COLOR_NONE;
            int requestedTeam = joinParts.length > 3
                    ? parseIntSafe(joinParts[3], TEAM_A) : TEAM_A;
            if (requestedTeam != TEAM_A && requestedTeam != TEAM_B) requestedTeam = TEAM_A;
            boolean isRejoin = false;
            synchronized (hostPlayers) {
                if (gen != generation) {
                    sock.close();
                    return;
                }
                if (matchRunning) {
                    // Only a player who was already in this match may come back (same name).
                    PlayerInfo back = null;
                    for (PlayerInfo p : hostPlayers) {
                        if (p.id != localPlayerId && p.name.equalsIgnoreCase(pname)) { back = p; break; }
                    }
                    if (back == null) {
                        out.write("IN_MATCH\n");
                        out.flush();
                        sock.close();
                        return;
                    }
                    ClientSession old = sessionById.remove(back.id);
                    if (old != null) old.close();
                    awayUntil.remove(back.id);
                    pid = back.id;
                    colorId = back.colorId;
                    teamId = back.teamId;
                    isRejoin = true;
                } else {
                    if (hostPlayers.size() >= MAX_PLAYERS) {
                        out.write("FULL\n");
                        out.flush();
                        sock.close();
                        return;
                    }
                    colorId = pickNextColor(requestedColor);
                    if (colorId == COLOR_NONE) {
                        out.write("COLORS_FULL\n");
                        out.flush();
                        sock.close();
                        return;
                    }
                    pid = nextId++;
                    for (PlayerInfo p : hostPlayers) {
                        if (p.name.equalsIgnoreCase(pname)) {     // keep names distinguishable
                            pname = pname.substring(0, Math.min(10, pname.length())) + " " + pid;
                            break;
                        }
                    }
                    teamId = requestedTeam;
                    hostPlayers.add(new PlayerInfo(pid, pname, colorId, teamId, MAX_HP, 0));
                }
                session = new ClientSession(pid, sock, out);
                sessions.add(session);
                sessionById.put(pid, session);
            }
            session.send("WELCOME|" + pid + "|" + roomCode + "|" + colorId + "|" + teamId);
            if (isRejoin) {
                session.send(rulesLine());
                broadcastRoster();
                session.send("START");
                long left = endsAt > 0L ? Math.max(0L, endsAt - now()) : -1L;
                if (left >= 0L) session.send("TIME|" + left);
            } else {
                broadcastRules();
                broadcastRoster();
            }

            String line;
            while (active && session.alive && (line = in.readLine()) != null) {
                if (line.startsWith("SHOT|")) {
                    int targetColor = parseIntSafe(line.substring(5), COLOR_NONE);
                    if (gen == generation) processShotOnHost(pid, targetColor);
                } else if (line.startsWith("READY|")) {
                    synchronized (hostPlayers) {
                        for (PlayerInfo p : hostPlayers) {
                            if (p.id == pid) p.ready = line.endsWith("|1");
                        }
                    }
                    if (gen == generation) broadcastRoster();
                } else if (line.startsWith("PROFILE|")) {
                    String[] p = line.split("\\|");
                    if (p.length >= 3 && gen == generation) {
                        applyProfile(pid, parseIntSafe(p[1], 0), parseIntSafe(p[2], 0));
                    }
                }
            }
        } catch (IOException ignored) {
        } finally {
            if (session != null) {
                final ClientSession s = session;
                synchronized (hostPlayers) {
                    sessions.remove(s);
                    boolean current = sessionById.get(s.id) == s;   // false if the player already reconnected
                    if (current) sessionById.remove(s.id);
                    s.close();
                    if (current && gen == generation) {
                        if (matchRunning) {
                            // Keep the slot (HP, score, team) so the player can rejoin.
                            final long exp = now() + AWAY_GRACE_MS;
                            final int id = s.id;
                            awayUntil.put(id, exp);
                            try {
                                ticker.schedule(() -> {
                                    synchronized (hostPlayers) {
                                        Long cur = awayUntil.get(id);
                                        if (gen == generation && cur != null && cur == exp) {
                                            awayUntil.remove(id);
                                            removePlayerLocked(id);
                                        }
                                    }
                                }, AWAY_GRACE_MS, TimeUnit.MILLISECONDS);
                            } catch (RuntimeException ignored) {}
                        } else {
                            removePlayerLocked(s.id);
                        }
                    }
                }
            } else {
                try { sock.close(); } catch (IOException ignored) {}
            }
        }
    }

    /** Caller holds hostPlayers. */
    private void removePlayerLocked(int id) {
        for (int i = hostPlayers.size() - 1; i >= 0; i--) {
            PlayerInfo p = hostPlayers.get(i);
            if (p.id != id) continue;
            if (p.teamId == TEAM_B) leftB += p.score;
            else leftA += p.score;
            hostPlayers.remove(i);
            broadcastToAll("LEFT|" + id);
            broadcastRules();
            broadcastRoster();
            checkRoundOver();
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

    private int pickNextColor(int requestedColor) {
        for (PlayerInfo p : hostPlayers) {
            if (p.colorId == requestedColor) {
                requestedColor = COLOR_NONE;
                break;
            }
        }
        if (requestedColor >= COLOR_RED && requestedColor <= COLOR_PINK) return requestedColor;
        for (int color : COLOR_CYCLE) {
            boolean used = false;
            for (PlayerInfo p : hostPlayers) {
                if (p.colorId == color) { used = true; break; }
            }
            if (!used) return color;
        }
        return COLOR_NONE;
    }

    private void processShotOnHost(int shooterId, int targetColorId) {
        boolean needColor = requireColorMatch;
        if (needColor && (targetColorId < COLOR_RED || targetColorId > COLOR_PINK)) return;
        int dmg = shotDamage;
        PlayerInfo shooter = null;
        PlayerInfo target = null;
        synchronized (hostPlayers) {
            for (PlayerInfo p : hostPlayers) {
                if (p.id == shooterId) {
                    shooter = p;
                    break;
                }
            }
            if (!roundActive || now() < liveAt || shooter == null || shooter.hp <= 0) return;
            if (endsAt > 0L && now() >= endsAt) return;
            for (PlayerInfo p : hostPlayers) {
                Long prot = protectUntil.get(p.id);
                if (prot != null && prot > now()) continue;          // just respawned
                if (p.id != shooterId && p.teamId != shooter.teamId && p.hp > 0) {
                    if (!needColor || p.colorId == targetColorId) {
                        target = p;
                        break;
                    }
                }
            }
            if (target == null) return;

            target.hp = Math.max(0, target.hp - dmg);
            boolean killed = target.hp == 0;
            shooter.score += killed ? 100 : dmg;
            shooter.hits += 1;

            int newHp = target.hp;
            int newScore = shooter.score;
            int targetId = target.id;
            if (shooterId == localPlayerId) localScore = newScore;

            broadcastToAll("DMG|" + targetId + "|" + dmg + "|" + shooterId + "|" + newHp);
            broadcastToAll("HITOK|" + shooterId + "|" + (killed ? "1" : "0") + "|" + newScore);
            if (killed) {
                broadcastToAll("KILL|" + targetId + "|" + shooterId);
            }

            if (killed && respawnMode()) scheduleRespawn(targetId);
            if (targetId == localPlayerId) {
                postIfCurrent(() -> listener.onDamageTaken(dmg, newHp));
            }
            if (shooterId == localPlayerId) {
                postIfCurrent(() -> listener.onShotResult(true, killed, newScore));
            }

            broadcastRoster();
            checkRoundOver();
        }
    }

    private void scheduleRespawn(int id) {
        final int gen = generation;
        try {
            ticker.schedule(() -> {
                synchronized (hostPlayers) {
                    if (gen != generation || !roundActive || !respawnMode()) return;
                    for (PlayerInfo p : hostPlayers) {
                        if (p.id == id && p.hp == 0) {
                            p.hp = MAX_HP;
                            protectUntil.put(id, now() + RESPAWN_PROTECT_MS);
                            broadcastToAll("RESPAWN|" + id);
                            broadcastRoster();
                            if (id == localPlayerId) postIfCurrent(listener::onRespawned);
                        }
                    }
                }
            }, respawnSeconds, TimeUnit.SECONDS);
        } catch (RuntimeException ignored) {}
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
                  .append(p.teamId).append(',')
                  .append(p.hp).append(',')
                  .append(p.score).append(',')
                  .append(p.hits).append(',').append(p.ready ? 1 : 0);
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
                    cachedPlayers.add(new PlayerInfo(p.id, p.name, p.colorId, p.teamId, p.hp, p.score, p.hits));
                    cachedPlayers.get(cachedPlayers.size() - 1).ready = p.ready;
                }
            }
        }
    }

    // =====================================================================================
    //  CLIENT / JOIN
    // =====================================================================================
    public void joinRoom(String rawCode, String rawName, String optionalHostIp) {
        joinRoom(rawCode, rawName, optionalHostIp, preferredColorId);
    }

    public void joinRoom(String rawCode, String rawName, String optionalHostIp, int requestedColorId) {
        joinRoom(rawCode, rawName, optionalHostIp, requestedColorId, preferredTeamId);
    }

    public void joinRoom(String rawCode, String rawName, String optionalHostIp, int requestedColorId, int requestedTeamId) {
        setPreferredColorId(requestedColorId);
        setPreferredTeamId(requestedTeamId);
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
            final int gen = generation;
            ioPool.execute(() -> connectClient(manualIp, TCP_PORT, name, preferredColorId, preferredTeamId, gen));
        } else {
            postStatus("Searching Wi-Fi for room " + code + "...");
            final int gen = generation;
            discoverThread = new Thread(() -> discoverAndConnect(code, name, preferredColorId, preferredTeamId, gen), "LanDiscover");
            discoverThread.start();
        }
    }

    private void discoverAndConnect(String code, String name, int requestedColorId, int requestedTeamId, int gen) {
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
                        connectClient(hostIp, port, name, requestedColorId, requestedTeamId, gen);
                        return;
                    }
                }
            }
            if (gen == generation) {
                postDisconnected("Room " + code + " not found. Try entering Host IP.");
            }
        } catch (SocketTimeoutException e) {
            if (gen == generation) postDisconnected("Room " + code + " not found. Try entering Host IP.");
        } catch (IOException e) {
            if (gen == generation) postDisconnected("Discovery error. Try entering Host IP.");
        } finally {
            if (ds != null) ds.close();
        }
    }

    private void connectClient(String hostIp, int port, String name, int requestedColorId,
                               int requestedTeamId, int gen) {
        try (Socket sock = new Socket()) {
            sock.connect(new InetSocketAddress(hostIp, port), 4000);
            if (gen != generation) return;
            sock.setTcpNoDelay(true);
            sock.setSoTimeout(TIMEOUT_MS);
            clientSocket = sock;
            clientSender = Executors.newSingleThreadExecutor();
            clientOut = new BufferedWriter(
                    new OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8));
            BufferedReader in = new BufferedReader(
                    new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));

            sendClientLine("JOIN|" + name + "|" + requestedColorId + "|" + requestedTeamId);
            clientReadThread = Thread.currentThread();

            String line;
            while (gen == generation && (line = in.readLine()) != null) {
                handleClientLine(line);
            }
            if (gen == generation) postDisconnected("Disconnected from host");
        } catch (IOException e) {
            if (gen == generation) {
                postDisconnected(localPlayerId < 0 ? "Could not connect to " + hostIp : "Connection to host lost");
            }
        }
    }

    private void handleClientLine(String line) {
        if (line.equals("FULL")) {
            postDisconnected("Room is full (max " + MAX_PLAYERS + " players).");
        } else if (line.equals("IN_MATCH")) {
            postDisconnected("A match is in progress. To rejoin, use the same name you played with.");
        } else if (line.startsWith("RULES|")) {
            String[] p = line.split("\\|");
            if (p.length >= 8) {
                ruleSeconds = parseIntSafe(p[1], 0);
                ruleBestOf = parseIntSafe(p[2], 0);
                winsA = parseIntSafe(p[3], 0);
                winsB = parseIntSafe(p[4], 0);
                leftA = parseIntSafe(p[5], 0);
                leftB = parseIntSafe(p[6], 0);
                requireColorMatch = !"0".equals(p[7]);
                if (p.length >= 10) {
                    teamAName = p[8];
                    teamBName = p[9];
                    postLobby();
                }
                if (p.length >= 11) respawnSeconds = parseIntSafe(p[10], 0);
            }
        } else if (line.equals("LOBBY")) {
            matchFinished = false;
            endsAt = 0L;
            winsA = winsB = leftA = leftB = 0;
            postIfCurrent(listener::onReturnToLobby);
        } else if (line.startsWith("RESPAWN|")) {
            if (parseIntSafe(line.substring(8), -1) == localPlayerId) postIfCurrent(listener::onRespawned);
        } else if (line.startsWith("TIME|")) {
            int ms = parseIntSafe(line.substring(5), -1);
            if (ms >= 0 && ruleSeconds > 0) endsAt = now() + ms;
        } else if (line.startsWith("ROUNDEND|")) {
            String[] p = line.split("\\|");
            if (p.length >= 4) {
                endsAt = 0L;
                int w = parseIntSafe(p[1], 0), a = parseIntSafe(p[2], 0), b = parseIntSafe(p[3], 0);
                postIfCurrent(() -> listener.onRoundEnded(w, a, b));
            }
        } else if (line.equals("COLORS_FULL")) {
            postDisconnected("All team colors are already taken. Try another room.");
        } else if (line.startsWith("WELCOME|")) {
            String[] p = line.split("\\|");
            if (p.length >= 4) {
                localPlayerId = parseIntSafe(p[1], -1);
                roomCode = p[2];
                localColorId = parseIntSafe(p[3], COLOR_RED);
                localTeamId = p.length >= 5 ? parseIntSafe(p[4], TEAM_A) : TEAM_A;
                localScore = 0;
                postStatus("Joined " + roomCode + " as " + teamName(localTeamId) + ". Wear/show " + colorName(localColorId) + ".");
            }
        } else if (line.startsWith("ROSTER|")) {
            parseRoster(line.substring(7));
            postLobby();
        } else if (line.equals("START")) {
            matchFinished = false;
            endsAt = ruleSeconds > 0 ? now() + COUNTDOWN_MS + ruleSeconds * 1000L : 0L;
            postIfCurrent(listener::onMatchStarted);
        } else if (line.startsWith("END|")) {
            String[] p = line.split("\\|");
            int winner = p.length >= 2 ? parseIntSafe(p[1], TEAM_A) : TEAM_A;
            matchFinished = true;
            endsAt = 0L;
            postIfCurrent(() -> listener.onMatchEnded(winner));
        } else if (line.startsWith("DMG|")) {
            String[] p = line.split("\\|");
            if (p.length >= 5) {
                int targetId = parseIntSafe(p[1], -1);
                int amount = parseIntSafe(p[2], SHOT_DAMAGE);
                int newHp = parseIntSafe(p[4], MAX_HP);
                if (targetId == localPlayerId) {
                    postIfCurrent(() -> listener.onDamageTaken(amount, newHp));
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
                    postIfCurrent(() -> listener.onShotResult(true, killed, newScore));
                }
            }
        } else if (line.equals("RESET")) {
            localScore = 0;
            matchFinished = false;
            postIfCurrent(listener::onMatchReset);
        }
    }

    private void parseRoster(String payload) {
        synchronized (cachedPlayers) {
            cachedPlayers.clear();
            if (payload.isEmpty()) return;
            String[] entries = payload.split(";");
            for (String e : entries) {
                String[] f = e.split(",");
                if (f.length >= 6) {
                    cachedPlayers.add(new PlayerInfo(
                            parseIntSafe(f[0], -1),
                            f[1],
                            parseIntSafe(f[2], COLOR_NONE),
                            parseIntSafe(f[3], TEAM_A),
                            parseIntSafe(f[4], MAX_HP),
                            parseIntSafe(f[5], 0),
                            f.length >= 7 ? parseIntSafe(f[6], 0) : 0
                    ));
                    PlayerInfo me = cachedPlayers.get(cachedPlayers.size() - 1);
                    me.ready = f.length >= 8 && "1".equals(f[7].trim());
                    if (me.id == localPlayerId) {
                        localTeamId = me.teamId;
                        localColorId = me.colorId;
                    }
                }
            }
        }
    }

    private void sendClientLine(String line) {
        BufferedWriter out = clientOut;
        ExecutorService sender = clientSender;
        if (out == null || sender == null) return;
        final int gen = generation;
        try {
            sender.execute(() -> {
                try {
                    out.write(line);
                    out.write('\n');
                    out.flush();
                } catch (IOException e) {
                    if (gen == generation) postDisconnected("Connection lost");
                }
            });
        } catch (RejectedExecutionException ignored) {}
    }

    // =====================================================================================
    //  Local shot forwarding
    // =====================================================================================
    public void sendShot(int detectedColorId) {
        if (!active) return;
        if (requireColorMatch && (detectedColorId < COLOR_RED || detectedColorId > COLOR_PINK)) return;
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
        synchronized (hostPlayers) {
            generation++;
            awayUntil.clear();
            protectUntil.clear();
            sessionById.clear();
            matchRunning = roundActive = false;
            winsA = winsB = leftA = leftB = 0;
            endsAt = 0L;
        }
        if (clientSender != null) { clientSender.shutdown(); clientSender = null; }
        active = false;
        isHost = false;
        roomCode = "";
        localPlayerId = -1;
        localColorId = COLOR_NONE;
        matchFinished = false;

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
        ticker.shutdownNow();
    }

    /** Drops events that belong to a room which has since been closed. */
    private void postIfCurrent(Runnable r) {
        final int gen = generation;
        main.post(() -> { if (gen == generation) r.run(); });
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
        postIfCurrent(() -> listener.onLobbyUpdated(rc, ip, h, lid, snapshot));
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

    /** Wi-Fi / hotspot interfaces first, so the mobile-data address is not advertised. */
    private static List<NetworkInterface> lanInterfaces() throws java.net.SocketException {
        List<NetworkInterface> all = Collections.list(NetworkInterface.getNetworkInterfaces());
        all.sort((a, b) -> Boolean.compare(!isWifi(a), !isWifi(b)));
        return all;
    }

    private static boolean isWifi(NetworkInterface n) {
        String name = n.getName();
        return name.startsWith("wlan") || name.startsWith("swlan") || name.startsWith("ap");
    }

    private static String findLocalIpv4() {
        try {
            for (NetworkInterface nif : lanInterfaces()) {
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
            for (NetworkInterface nif : lanInterfaces()) {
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