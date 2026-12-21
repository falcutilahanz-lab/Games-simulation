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
    public static final int MAX_PLAYERS = 4; // one unique badge color per player (4 colors exist)
    public static final int MAX_HP = 100;
    public static final int SHOT_DAMAGE = 25;

    // Color IDs shared with LaserGameView YUV target detector
    public static final int COLOR_NONE = 0;
    public static final int COLOR_RED = 1;
    public static final int COLOR_GREEN = 2;
    public static final int COLOR_CYAN = 3;
    public static final int COLOR_YELLOW = 4;

    private static final String CODE_CHARS = "ABCDEFGHJKLMNPQRSTUVWXYZ";
    private static final int[] COLOR_CYCLE = { COLOR_CYAN, COLOR_RED, COLOR_GREEN, COLOR_YELLOW };

    public static final class PlayerInfo {
        public final int id;
        public final String name;
        public int colorId; // mutable: players can change color in the lobby
        public int hp;
        public int score;

        public PlayerInfo(int id, String name, int colorId, int hp, int score) {
            this.id = id;
            this.name = name;
            this.colorId = colorId;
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
    private volatile boolean matchRunning = false;
    private volatile ExecutorService clientSendExec;

    private final class ClientSession {
        final int id;
        final Socket socket;
        final BufferedWriter out;
        volatile boolean alive = true;

        ClientSession(int id, Socket socket, BufferedWriter out) {
            this.id = id;
            this.socket = socket;
            this.out = out;
        }

        // One single-thread queue per client so messages arrive in the order they were sent
        // (WELCOME -> ROSTER -> START -> DMG ...). The shared cached pool could reorder them.
        private final ExecutorService sendQueue = Executors.newSingleThreadExecutor();

        void send(String line) {
            if (!alive) return;
            try {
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
            } catch (RuntimeException ignored) {
                // queue already shut down
            }
        }

        void close() {
            alive = false;
            sendQueue.shutdown();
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
            default:           return "NONE";
        }
    }

    public static int colorHex(int colorId) {
        switch (colorId) {
            case COLOR_RED:    return 0xFFFF3B30;
            case COLOR_GREEN:  return 0xFF34C759;
            case COLOR_CYAN:   return 0xFF00E5FF;
            case COLOR_YELLOW: return 0xFFFFCC00;
            default:           return 0xFFFFFFFF;
        }
    }

    public boolean isActive() { return active; }
    public boolean isHost() { return isHost; }
    public String getRoomCode() { return roomCode; }
    public int getLocalPlayerId() { return localPlayerId; }
    public int getLocalColorId() { return localColorId; }
    public String getLocalIp() { return localIp; }
    public int getShotDamage() { return shotDamage; }
    public void setShotDamage(int dmg) { shotDamage = Math.max(5, Math.min(100, dmg)); }
    public boolean isRequireColorMatch() { return requireColorMatch; }
    public void setRequireColorMatch(boolean req) { requireColorMatch = req; }

    /** Bitmask of living enemy colors (bit 1<<colorId). */
    public int getEnemyColorMask() {
        final int me = localPlayerId;
        if (me < 0) return 0; // we do not know who we are yet -> never count our own color as an enemy
        int mask = 0;
        synchronized (cachedPlayers) {
            for (PlayerInfo p : cachedPlayers) {
                if (p.id != me && p.hp > 0 && p.colorId > 0) {
                    mask |= (1 << p.colorId);
                }
            }
        }
        return mask;
    }

    public int getPlayerCount() {
        synchronized (cachedPlayers) {
            return cachedPlayers.size();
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

    public void startMatchAsHost() {
        if (!active || !isHost) return;
        matchRunning = true;
        resetHostMatchState();
        broadcastToAll("START");
        broadcastRoster();
        main.post(listener::onMatchStarted);
    }

    public void resetMatch() {
        if (!active) return;
        if (isHost) {
            resetHostMatchState();
            broadcastToAll("RESET");
            broadcastRoster();
            main.post(listener::onMatchReset);
        } else {
            sendClientLine("RESET");
        }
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
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(TCP_PORT));
            serverSocket = ss;
            while (active && isHost) {
                Socket sock = ss.accept();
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
                if (hostPlayers.size() >= MAX_PLAYERS) {
                    out.write("FULL\n");
                    out.flush();
                    sock.close();
                    return;
                }
                pid = nextId++;
                colorId = pickNextColor();
                hostPlayers.add(new PlayerInfo(pid, pname, colorId, MAX_HP, 0));
            }
            session = new ClientSession(pid, sock, out);
            sessions.add(session);
            session.send("WELCOME|" + pid + "|" + roomCode + "|" + colorId);
            broadcastRoster();

            String line;
            while (active && session.alive && (line = in.readLine()) != null) {
                if (line.startsWith("SHOT|")) {
                    int targetColor = parseIntSafe(line.substring(5), COLOR_NONE);
                    processShotOnHost(pid, targetColor);
                } else if (line.startsWith("COLOR|")) {
                    if (matchRunning) session.send("MSG|Color is locked during a match.");
                    else changeColorOnHost(pid, parseIntSafe(line.substring(6), COLOR_NONE));
                } else if (line.equals("RESET")) {
                    resetMatch();
                }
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
                  .append(p.score);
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
                    cachedPlayers.add(new PlayerInfo(p.id, p.name, p.colorId, p.hp, p.score));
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

            clientSendExec = Executors.newSingleThreadExecutor();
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
        } else if (line.startsWith("WELCOME|")) {
            String[] p = line.split("\\|");
            if (p.length >= 4) {
                localPlayerId = parseIntSafe(p[1], -1);
                roomCode = p[2];
                localColorId = parseIntSafe(p[3], COLOR_RED);
                localScore = 0;
                postStatus("Joined " + roomCode + "! Wear/show " + colorName(localColorId) + ".");
            }
        } else if (line.startsWith("ROSTER|")) {
            parseRoster(line.substring(7));
            postLobby();
        } else if (line.equals("START")) {
            matchRunning = true;
            main.post(listener::onMatchStarted);
        } else if (line.startsWith("MSG|")) {
            postStatus(line.substring(4));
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
                    int rid = parseIntSafe(f[0], -1);
                    int rcolor = parseIntSafe(f[2], COLOR_NONE);
                    if (rid == localPlayerId && rcolor > 0) localColorId = rcolor;
                    cachedPlayers.add(new PlayerInfo(
                            rid,
                            f[1],
                            rcolor,
                            parseIntSafe(f[3], MAX_HP),
                            parseIntSafe(f[4], 0)
                    ));
                }
            }
        }
    }

    private void sendClientLine(String line) {
        BufferedWriter out = clientOut;
        ExecutorService ex = clientSendExec;
        if (out == null || ex == null) return;
        try {
            ex.execute(() -> {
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
        } catch (RuntimeException ignored) {
            // connection already closed
        }
    }

    // =====================================================================================
    //  Team color selection (lobby only, one unique color per player)
    // =====================================================================================
    public void requestColor(int colorId) {
        if (!active || colorId < COLOR_RED || colorId > COLOR_YELLOW) return;
        if (matchRunning) {
            postStatus("Color is locked during a match.");
            return;
        }
        if (isHost) {
            ioPool.execute(() -> changeColorOnHost(localPlayerId, colorId));
        } else {
            sendClientLine("COLOR|" + colorId);
        }
    }

    private void changeColorOnHost(int playerId, int colorId) {
        if (colorId < COLOR_RED || colorId > COLOR_YELLOW) return;
        boolean taken = false;
        boolean changed = false;
        synchronized (hostPlayers) {
            for (PlayerInfo p : hostPlayers) {
                if (p.id != playerId && p.colorId == colorId) { taken = true; break; }
            }
            if (!taken) {
                for (PlayerInfo p : hostPlayers) {
                    if (p.id == playerId && p.colorId != colorId) {
                        p.colorId = colorId;
                        changed = true;
                    }
                }
            }
        }
        if (taken) {
            String msg = colorName(colorId) + " is already taken.";
            if (playerId == localPlayerId) {
                postStatus(msg);
            } else {
                for (ClientSession cs : sessions) {
                    if (cs.id == playerId) cs.send("MSG|" + msg);
                }
            }
            return;
        }
        if (changed) {
            if (playerId == localPlayerId) localColorId = colorId;
            broadcastRoster();
        }
    }

    // =====================================================================================
    //  Local shot forwarding
    // =====================================================================================
    public void sendShot(int detectedColorId) {
        if (!active) return;
        // The HOST decides whether a badge color is required (host's HIT mode), so clients always
        // send their shot and let the host accept or ignore it.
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
        active = false;
        isHost = false;
        roomCode = "";
        localPlayerId = -1;
        localColorId = COLOR_NONE;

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
        ExecutorService cex = clientSendExec;
        clientSendExec = null;
        if (cex != null) cex.shutdownNow();
        matchRunning = false;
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