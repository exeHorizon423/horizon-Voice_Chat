package dev.horizonvoice.core;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The whole server side of docs/PROTOCOL.md: a TCP control server and a UDP voice relay.
 *
 * <p>Never touches the Minecraft main thread. All social and call state changes happen under one
 * lock (each change is tiny); network writes only enqueue, so the lock is never held while waiting
 * for a socket. The UDP relay path takes no lock.
 */
public final class VoiceServer {
    static final int MAX_CONNECTIONS = 1024;
    static final int MAX_UDP_PACKET = 1200;
    static final int MAX_NAME = 32;
    static final int MAX_PLAYERS_LIST = 200;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final VoiceConfig cfg;
    private final PlayerDirectory directory;
    private final Logger log;

    private final Object lock = new Object();
    private final Map<String, Session> byName = new ConcurrentHashMap<>();
    private final Map<Integer, Session> byId = new ConcurrentHashMap<>();
    private final Map<String, Set<String>> friends = new HashMap<>();
    private final Map<String, Set<String>> incoming = new HashMap<>();
    private final Map<String, Set<String>> outgoing = new HashMap<>();
    private final Map<String, String> display = new HashMap<>();
    private final AtomicInteger connCount = new AtomicInteger();
    private final Conn.Listener handler = new Handler();

    private ServerSocket tcp;
    private DatagramSocket udp;
    private ExecutorService exec;
    private ScheduledThreadPoolExecutor scheduler;
    private volatile boolean stopping;
    private boolean started;

    public VoiceServer(VoiceConfig cfg, PlayerDirectory directory, Logger log) {
        this.cfg = cfg;
        this.directory = directory;
        this.log = log != null ? log : Logger.getLogger("HorizonVoice");
    }

    // ------------------------------------------------------------ life cycle

    public synchronized void start() throws IOException {
        if (started) {
            throw new IllegalStateException("already started");
        }
        loadFriends();
        InetAddress bind = cfg.bindAddress() == null || cfg.bindAddress().isBlank()
                ? null : InetAddress.getByName(cfg.bindAddress());
        ServerSocket t = new ServerSocket();
        DatagramSocket u = null;
        try {
            t.setReuseAddress(true);
            t.bind(new InetSocketAddress(bind, cfg.tcpPort()));
            u = new DatagramSocket(null);
            u.setReuseAddress(true);
            u.setReceiveBufferSize(1 << 20);
            u.bind(new InetSocketAddress(bind, cfg.udpPort()));
        } catch (IOException | RuntimeException e) {
            try {
                t.close();
            } catch (IOException ignored) {
                // nothing to do
            }
            if (u != null) {
                u.close();
            }
            throw e;
        }
        tcp = t;
        udp = u;
        stopping = false;
        exec = Executors.newVirtualThreadPerTaskExecutor();
        scheduler = new ScheduledThreadPoolExecutor(1, r -> {
            Thread th = new Thread(r, "hv-timer");
            th.setDaemon(true);
            return th;
        });
        scheduler.setRemoveOnCancelPolicy(true);
        Thread.ofPlatform().daemon().name("hv-accept").start(this::acceptLoop);
        Thread.ofPlatform().daemon().name("hv-udp").start(this::udpLoop);
        started = true;
        log.info("Voice server listening: tcp " + tcpPort() + ", udp " + udpPort());
    }

    public synchronized void stop() {
        if (!started) {
            return;
        }
        started = false;
        stopping = true;
        try {
            tcp.close();
        } catch (IOException ignored) {
            // nothing to do
        }
        udp.close();
        for (Session s : byId.values()) {
            s.conn.close();
        }
        scheduler.shutdownNow();
        exec.shutdownNow();
        try {
            exec.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        byId.clear();
        byName.clear();
        log.info("Voice server stopped");
    }

    public int tcpPort() {
        return tcp == null ? -1 : tcp.getLocalPort();
    }

    public int udpPort() {
        return udp == null ? -1 : udp.getLocalPort();
    }

    public int onlineCount() {
        return byName.size();
    }

    public List<String> onlineNames() {
        List<String> l = new ArrayList<>();
        for (Session s : byId.values()) {
            l.add(s.name);
        }
        l.sort(String.CASE_INSENSITIVE_ORDER);
        return l;
    }

    // ------------------------------------------------------------ TCP

    private void acceptLoop() {
        while (!stopping) {
            try {
                Socket sock = tcp.accept();
                if (connCount.incrementAndGet() > MAX_CONNECTIONS) {
                    connCount.decrementAndGet();
                    sock.close();
                    continue;
                }
                Conn c = new Conn(sock, handler, cfg.helloTimeoutMs(), cfg.idleTimeoutMs());
                try {
                    exec.execute(c::readLoop);
                    exec.execute(c::writeLoop);
                } catch (RuntimeException e) {
                    connCount.decrementAndGet();
                    c.close();
                }
            } catch (IOException e) {
                if (stopping) {
                    return;
                }
                pause();
            } catch (Throwable t) {
                if (stopping) {
                    return;
                }
                log.log(Level.WARNING, "accept failed", t);
                pause();
            }
        }
    }

    private static void pause() {
        try {
            Thread.sleep(50);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private final class Handler implements Conn.Listener {
        @Override
        public void onFrame(Conn c, Map<String, Object> msg) {
            try {
                dispatch(c, msg);
            } catch (Throwable t) {
                log.log(Level.WARNING, "frame handler failed", t);
                c.send(Conn.error("bad_frame", "internal error"));
            }
        }

        @Override
        public void onClosed(Conn c) {
            connCount.decrementAndGet();
            Session s = c.session;
            if (s != null) {
                synchronized (lock) {
                    removeSession(s);
                }
            }
        }
    }

    private void dispatch(Conn c, Map<String, Object> msg) {
        String t = Json.str(msg, "t");
        if (t == null) {
            c.send(Conn.error("bad_frame", "missing t"));
            return;
        }
        Session s = c.session;
        if (s == null) {
            if (!t.equals("hello")) {
                c.sendAndClose(Conn.error("bad_frame", "send hello first"));
                return;
            }
            hello(c, msg);
            return;
        }
        switch (t) {
            case "hello":
                c.send(Conn.error("bad_frame", "already logged in"));
                break;
            case "ping": {
                Long n = Json.num(msg, "n");
                c.send(obj("t", "pong", "n", n == null ? 0L : n));
                break;
            }
            case "players":
                sendPlayers(s);
                break;
            case "friend_add": {
                String arg = nameArg(c, msg);
                if (arg != null) {
                    friendAdd(s, arg);
                }
                break;
            }
            case "friend_accept": {
                String arg = nameArg(c, msg);
                if (arg != null) {
                    friendAccept(s, arg);
                }
                break;
            }
            case "friend_remove": {
                String arg = nameArg(c, msg);
                if (arg != null) {
                    friendRemove(s, arg);
                }
                break;
            }
            case "call_start": {
                String arg = nameArg(c, msg);
                if (arg != null) {
                    callStart(s, arg);
                }
                break;
            }
            case "call_accept": {
                String arg = nameArg(c, msg);
                if (arg != null) {
                    callAccept(s, arg, false);
                }
                break;
            }
            case "call_decline": {
                String arg = nameArg(c, msg);
                if (arg != null) {
                    callAccept(s, arg, true);
                }
                break;
            }
            case "call_end": {
                String arg = nameArg(c, msg);
                if (arg != null) {
                    callEnd(s, arg);
                }
                break;
            }
            default:
                c.send(Conn.error("bad_frame", "unknown type"));
        }
    }

    private static String nameArg(Conn c, Map<String, Object> msg) {
        String n = Json.str(msg, "name");
        if (n == null || n.isEmpty() || n.length() > MAX_NAME || hasControl(n)) {
            c.send(Conn.error("bad_frame", "missing or bad name"));
            return null;
        }
        return n;
    }

    private static boolean hasControl(String s) {
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch < 0x20 || ch == 0x7f) {
                return true;
            }
        }
        return false;
    }

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }

    // ------------------------------------------------------------ hello

    private void hello(Conn c, Map<String, Object> msg) {
        String name = Json.str(msg, "name");
        String device = Json.str(msg, "device");
        Long proto = Json.num(msg, "proto");
        if (name == null || name.isEmpty() || name.length() > MAX_NAME || hasControl(name)) {
            c.sendAndClose(Conn.error("bad_frame", "bad name"));
            return;
        }
        if (proto == null || proto != 1L) {
            c.sendAndClose(Conn.error("bad_frame", "unsupported proto"));
            return;
        }
        if (device == null) {
            device = "";
        }
        if (device.length() > 64 || hasControl(device)) {
            c.sendAndClose(Conn.error("bad_frame", "bad device"));
            return;
        }
        String canonical = directory.canonicalName(name);
        if (canonical == null) {
            c.sendAndClose(Conn.error("not_whitelisted", "this name is not on the server whitelist"));
            return;
        }
        String k = key(canonical);
        synchronized (lock) {
            Session existing = byName.get(k);
            if (existing != null) {
                boolean same = existing.device.equals(device);
                if (same || cfg.allowSecondDevice()) {
                    removeSession(existing);
                    existing.conn.close();
                } else {
                    c.sendAndClose(Conn.error("name_in_use", "this player is already connected from another device"));
                    return;
                }
            }
            byte[] aead = new byte[32];
            RANDOM.nextBytes(aead);
            int id;
            do {
                id = RANDOM.nextInt();
            } while (id == 0 || byId.containsKey(id));
            Session s = new Session(id, canonical, k, device, aead, c);
            c.session = s;
            byId.put(id, s);
            byName.put(k, s);
            display.put(k, canonical);
            c.loggedIn();
            c.send(obj("t", "welcome",
                    "server", cfg.serverName(),
                    "session", id & 0xFFFFFFFFL,
                    "key", Base64.getEncoder().encodeToString(aead),
                    "udp_port", (long) udpPort()));
            c.send(friendState(k));
            notifyFriends(k);
        }
    }

    /** Remove a session and clean up. Idempotent. Caller holds the lock. */
    private void removeSession(Session s) {
        if (!byId.remove(s.id, s)) {
            return;
        }
        byName.remove(s.key, s);
        Session.Call call = s.call;
        if (call != null) {
            endCall(call, "ended");
        }
        notifyFriends(s.key);
    }

    private void notifyFriends(String k) {
        for (String f : friends.getOrDefault(k, Set.of())) {
            pushFriendState(f);
        }
    }

    private void pushFriendState(String k) {
        Session s = byName.get(k);
        if (s != null) {
            s.conn.send(friendState(k));
        }
    }

    // ------------------------------------------------------------ players

    private void sendPlayers(Session s) {
        Map<String, String> names = new LinkedHashMap<>(); // key -> name
        for (String n : directory.whitelistedNames()) {
            if (n != null && !n.isEmpty()) {
                names.putIfAbsent(key(n), n);
            }
        }
        for (Session o : byId.values()) {
            names.putIfAbsent(o.key, o.name);
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, String> e : names.entrySet()) {
            rows.add(obj("name", e.getValue(),
                    "online", byName.containsKey(e.getKey()),
                    "in_game", directory.isInGame(e.getValue())));
        }
        rows.sort(Comparator
                .comparing((Map<String, Object> r) -> !((Boolean) r.get("online")))
                .thenComparing(r -> ((String) r.get("name")).toLowerCase(Locale.ROOT)));
        if (rows.size() > MAX_PLAYERS_LIST) {
            rows = new ArrayList<>(rows.subList(0, MAX_PLAYERS_LIST));
        }
        s.conn.send(obj("t", "players", "list", new ArrayList<Object>(rows)));
    }

    // ------------------------------------------------------------ friends

    private Set<String> set(Map<String, Set<String>> m, String k) {
        return m.computeIfAbsent(k, x -> new TreeSet<>());
    }

    private String disp(String k) {
        return display.getOrDefault(k, k);
    }

    private Map<String, Object> friendState(String k) {
        List<Object> fl = new ArrayList<>();
        for (String f : friends.getOrDefault(k, Set.of())) {
            fl.add(obj("name", disp(f), "online", byName.containsKey(f)));
        }
        List<Object> in = new ArrayList<>();
        for (String f : incoming.getOrDefault(k, Set.of())) {
            in.add(disp(f));
        }
        List<Object> outl = new ArrayList<>();
        for (String f : outgoing.getOrDefault(k, Set.of())) {
            outl.add(disp(f));
        }
        return obj("t", "friend_state", "friends", fl, "incoming", in, "outgoing", outl);
    }

    private void friendResult(Session s, String name, boolean ok, String msg) {
        s.conn.send(obj("t", "friend_result", "name", name, "ok", ok, "msg", msg));
    }

    private void friendAdd(Session s, String arg) {
        String target = directory.canonicalName(arg); // real-time existence check
        if (target == null) {
            friendResult(s, arg, false, "Player not found on this server");
            return;
        }
        String tk = key(target);
        synchronized (lock) {
            display.put(tk, target);
            if (tk.equals(s.key)) {
                friendResult(s, target, false, "You cannot add yourself");
            } else if (set(friends, s.key).contains(tk)) {
                friendResult(s, target, true, "Already friends");
            } else if (set(incoming, s.key).contains(tk)) {
                makeFriends(s.key, tk);
                friendResult(s, target, true, "Friends");
                afterFriendChange(s.key, tk);
            } else {
                set(outgoing, s.key).add(tk);
                set(incoming, tk).add(s.key);
                friendResult(s, target, true, "Existing successful");
                afterFriendChange(s.key, tk);
            }
        }
    }

    private void friendAccept(Session s, String arg) {
        String tk = key(arg);
        synchronized (lock) {
            if (!set(incoming, s.key).contains(tk)) {
                friendResult(s, arg, false, "No friend request from that player");
                return;
            }
            makeFriends(s.key, tk);
            friendResult(s, disp(tk), true, "Friends");
            afterFriendChange(s.key, tk);
        }
    }

    private void friendRemove(Session s, String arg) {
        String tk = key(arg);
        synchronized (lock) {
            boolean changed = set(friends, s.key).remove(tk);
            set(friends, tk).remove(s.key);
            changed |= set(incoming, s.key).remove(tk);
            changed |= set(outgoing, tk).remove(s.key);
            changed |= set(outgoing, s.key).remove(tk);
            changed |= set(incoming, tk).remove(s.key);
            Session other = byName.get(tk);
            if (other != null && s.call != null && s.call.a != null && (s.call.a == other || s.call.b == other)) {
                endCall(s.call, "ended");
            }
            if (changed) {
                friendResult(s, disp(tk), true, "Removed");
                afterFriendChange(s.key, tk);
            } else {
                friendResult(s, disp(tk), false, "Not a friend");
            }
        }
    }

    private void makeFriends(String a, String b) {
        set(friends, a).add(b);
        set(friends, b).add(a);
        set(incoming, a).remove(b);
        set(outgoing, a).remove(b);
        set(incoming, b).remove(a);
        set(outgoing, b).remove(a);
    }

    private void afterFriendChange(String a, String b) {
        pushFriendState(a);
        pushFriendState(b);
        saveFriends();
    }

    // ------------------------------------------------------------ calls

    private void callStart(Session a, String arg) {
        String bk = key(arg);
        synchronized (lock) {
            if (a.call != null) {
                a.conn.send(Conn.error("busy", "you are already in a call"));
                return;
            }
            if (!set(friends, a.key).contains(bk)) {
                a.conn.send(Conn.error("not_friends", "you can only call friends"));
                return;
            }
            Session b = byName.get(bk);
            if (b == null) {
                a.conn.send(Conn.error("offline", "that friend is not connected"));
                return;
            }
            if (b.call != null) {
                a.conn.send(Conn.error("busy", "that friend is busy"));
                return;
            }
            Session.Call call = new Session.Call(a, b);
            a.call = call;
            b.call = call;
            call.timer = scheduler.schedule(() -> ringTimeout(call), cfg.ringTimeoutMs(), TimeUnit.MILLISECONDS);
            a.conn.send(obj("t", "call_state", "name", b.name, "state", "ringing"));
            b.conn.send(obj("t", "call_incoming", "name", a.name));
        }
    }

    private void ringTimeout(Session.Call call) {
        try {
            synchronized (lock) {
                if (!call.done && !call.active) {
                    endCall(call, "ended");
                }
            }
        } catch (Throwable t) {
            log.log(Level.WARNING, "ring timeout failed", t);
        }
    }

    private void callAccept(Session b, String arg, boolean decline) {
        String ak = key(arg);
        synchronized (lock) {
            Session.Call call = b.call;
            if (call == null || call.done || call.active || call.b != b || !call.a.key.equals(ak)) {
                b.conn.send(Conn.error("no_call", "no incoming call from that player"));
                return;
            }
            if (decline) {
                endCall(call, "declined");
                return;
            }
            call.active = true;
            if (call.timer != null) {
                call.timer.cancel(false);
            }
            call.a.conn.send(obj("t", "call_state", "name", call.b.name, "state", "active"));
            call.b.conn.send(obj("t", "call_state", "name", call.a.name, "state", "active"));
        }
    }

    private void callEnd(Session s, String arg) {
        String ok = key(arg);
        synchronized (lock) {
            Session.Call call = s.call;
            if (call == null || call.done) {
                s.conn.send(Conn.error("no_call", "no call with that player"));
                return;
            }
            Session other = call.a == s ? call.b : call.a;
            if (!other.key.equals(ok)) {
                s.conn.send(Conn.error("no_call", "no call with that player"));
                return;
            }
            endCall(call, "ended");
        }
    }

    /** Caller holds the lock. */
    private void endCall(Session.Call call, String state) {
        if (call.done) {
            return;
        }
        call.done = true;
        call.active = false;
        if (call.timer != null) {
            call.timer.cancel(false);
        }
        if (call.a.call == call) {
            call.a.call = null;
        }
        if (call.b.call == call) {
            call.b.call = null;
        }
        call.a.conn.send(obj("t", "call_state", "name", call.b.name, "state", state));
        call.b.conn.send(obj("t", "call_state", "name", call.a.name, "state", state));
    }

    // ------------------------------------------------------------ UDP

    private void udpLoop() {
        byte[] buf = new byte[2048];
        DatagramPacket p = new DatagramPacket(buf, buf.length);
        while (!stopping) {
            try {
                p.setLength(buf.length);
                udp.receive(p);
                handleUdp(p);
            } catch (IOException e) {
                if (stopping || udp.isClosed()) {
                    return;
                }
            } catch (Throwable t) {
                if (stopping) {
                    return;
                }
                log.log(Level.WARNING, "udp handler failed", t);
            }
        }
    }

    private void handleUdp(DatagramPacket p) {
        int len = p.getLength();
        if (len > MAX_UDP_PACKET || len < PacketCrypto.HEADER_LEN + 1 + PacketCrypto.TAG_LEN) {
            return;
        }
        byte[] d = p.getData();
        int off = p.getOffset();
        if ((d[off] & 0xff) != PacketCrypto.VERSION) {
            return;
        }
        ByteBuffer bb = ByteBuffer.wrap(d, off + 1, 12);
        int sid = bb.getInt();
        long counter = bb.getLong();
        Session s = byId.get(sid);
        if (s == null) {
            return;
        }
        if (!s.replayCheck(counter)) {
            return;
        }
        byte[] pt = PacketCrypto.open(s.aeadKey, d, off, len, PacketCrypto.DIR_CLIENT_TO_SERVER);
        if (pt == null || pt.length < 1) {
            return;
        }
        if (!s.replayCommit(counter)) {
            return;
        }
        s.udpAddr = (InetSocketAddress) p.getSocketAddress();
        if (!s.allow()) {
            return;
        }
        int kind = pt[0] & 0xff;
        if (kind != 0) {
            return; // kind 1 (keep-alive) only updates the address; unknown kinds are ignored
        }
        if (pt.length < 1 + 4 + 1) {
            return; // timestamp + at least one Opus byte
        }
        Session peer = s.partner();
        if (peer == null) {
            return;
        }
        InetSocketAddress to = peer.udpAddr;
        if (to == null) {
            return;
        }
        byte[] out = PacketCrypto.seal(peer.aeadKey, peer.id, peer.sendCounter.incrementAndGet(),
                PacketCrypto.DIR_SERVER_TO_CLIENT, pt);
        try {
            udp.send(new DatagramPacket(out, out.length, to));
        } catch (IOException e) {
            // phone unreachable; drop
        }
    }

    // ------------------------------------------------------------ friends file

    private void loadFriends() {
        Path f = cfg.friendsFile();
        if (f == null || !Files.exists(f)) {
            return;
        }
        synchronized (lock) {
            try {
                for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                    String[] parts = line.split("\t");
                    if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
                        continue;
                    }
                    String a = key(parts[0]);
                    String b = key(parts[1]);
                    display.put(a, parts[0]);
                    display.put(b, parts[1]);
                    set(friends, a).add(b);
                    set(friends, b).add(a);
                }
            } catch (IOException | RuntimeException e) {
                log.log(Level.WARNING, "could not read friends file", e);
            }
        }
    }

    /** Caller holds the lock. */
    private void saveFriends() {
        Path f = cfg.friendsFile();
        if (f == null) {
            return;
        }
        try {
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, Set<String>> e : friends.entrySet()) {
                for (String other : e.getValue()) {
                    if (e.getKey().compareTo(other) < 0) {
                        sb.append(disp(e.getKey())).append('\t').append(disp(other)).append('\n');
                    }
                }
            }
            Path parent = f.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            log.log(Level.WARNING, "could not save friends file", e);
        }
    }

    // ------------------------------------------------------------ helpers

    private static Map<String, Object> obj(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }
}
