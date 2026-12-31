package dev.horizonvoice.core;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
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
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * The whole server side of docs/PROTOCOL.md: control and voice on one UDP port.
 *
 * <p>Never touches the Minecraft main thread. All social and call state changes happen under one
 * lock (each change is tiny); network writes only enqueue, so the lock is never held while waiting
 * for a socket. The UDP relay path takes no lock.
 */
public final class VoiceServer {
    static final int MAX_CONNECTIONS = 1024;
    static final int MAX_UDP_PACKET = 1200;
    static final int MAX_NAME = 32;
    static final long HELLO_WINDOW_MS = 10_000;
    static final int MAX_HELLOS_PER_WINDOW = 40;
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
    private final Map<String, Group> groups = new LinkedHashMap<>(); // id -> group, under lock
    /** Recent hello counts per source address: {count, window start ms}. */
    private final Map<InetAddress, long[]> helloRate = new ConcurrentHashMap<>();
    private final Conn.Listener handler = new Handler();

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
        loadGroups();
        InetAddress bind = cfg.bindAddress() == null || cfg.bindAddress().isBlank()
                ? null : InetAddress.getByName(cfg.bindAddress());
        DatagramSocket u = new DatagramSocket(null);
        try {
            u.setReuseAddress(true);
            u.setReceiveBufferSize(1 << 20);
            u.bind(new InetSocketAddress(bind, cfg.udpPort()));
        } catch (IOException | RuntimeException e) {
            u.close();
            throw e;
        }
        udp = u;
        stopping = false;
        exec = Executors.newVirtualThreadPerTaskExecutor();
        scheduler = new ScheduledThreadPoolExecutor(1, r -> {
            Thread th = new Thread(r, "hv-timer");
            th.setDaemon(true);
            return th;
        });
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.scheduleWithFixedDelay(this::tick, 100, 100, TimeUnit.MILLISECONDS);
        Thread.ofPlatform().daemon().name("hv-udp").start(this::udpLoop);
        started = true;
        log.info("Voice server listening on udp " + udpPort());
    }

    public synchronized void stop() {
        if (!started) {
            return;
        }
        started = false;
        stopping = true;
        for (Session s : byId.values()) {
            sendCloseDatagrams(s);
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

    // ------------------------------------------------------------ control connections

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
            Session s = c.session;
            if (s != null) {
                synchronized (lock) {
                    removeSession(s);
                }
                sendCloseDatagrams(s);
            }
        }
    }

    /** Every 100 ms: retransmissions, idle phones, connections that were told to close. */
    private void tick() {
        try {
            long now = Conn.now();
            for (Session s : byId.values()) {
                Conn c = s.conn;
                if (c.closed) {
                    continue;
                }
                if (!c.stream.tick(now)
                        || now - c.lastSeenMs > cfg.idleTimeoutMs()
                        || (c.closeAtMs != 0 && now >= c.closeAtMs)) {
                    c.close();
                }
            }
            if (!helloRate.isEmpty()) {
                helloRate.values().removeIf(r -> now - r[1] > HELLO_WINDOW_MS);
            }
        } catch (Throwable t) {
            log.log(Level.WARNING, "tick failed", t);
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
            c.close();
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
            case "group_create":
                groupCreate(s, msg);
                break;
            case "group_list":
                s.conn.send(groupDirectory());
                break;
            case "group_enter":
                groupEnter(s, Json.str(msg, "id"), Json.str(msg, "password"));
                break;
            case "group_set_password":
                groupSetPassword(s, Json.str(msg, "id"), Json.str(msg, "password"));
                break;
            case "group_add":
                groupAdd(s, Json.str(msg, "id"), Json.str(msg, "name"));
                break;
            case "group_remove":
                groupRemove(s, Json.str(msg, "id"), Json.str(msg, "name"));
                break;
            case "group_leave":
                groupLeave(s, Json.str(msg, "id"));
                break;
            case "group_delete":
                groupDelete(s, Json.str(msg, "id"));
                break;
            case "group_join":
                groupJoin(s, Json.str(msg, "id"));
                break;
            case "group_call_leave":
                synchronized (lock) {
                    leaveRoom(s);
                }
                break;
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

    /** Plaintext reply to a hello: 2 followed by JSON. */
    private void replyHello(InetSocketAddress to, Map<String, Object> msg) {
        byte[] json = Json.write(msg).getBytes(StandardCharsets.UTF_8);
        byte[] out = new byte[1 + json.length];
        out[0] = PacketCrypto.HELLO;
        System.arraycopy(json, 0, out, 1, json.length);
        sendRaw(out, to);
    }

    private void helloError(InetSocketAddress to, String nonce, String code, String msg) {
        Map<String, Object> e = Conn.error(code, msg);
        e.put("nonce", nonce);
        replyHello(to, e);
    }

    /** A phone that is not logged in yet sends 2 + JSON. Answers with a welcome or an error. */
    private void handleHello(DatagramPacket p) {
        InetSocketAddress from = (InetSocketAddress) p.getSocketAddress();
        long nowMs = Conn.now();
        long[] r = helloRate.computeIfAbsent(from.getAddress(), k -> new long[] {0, nowMs});
        synchronized (r) {
            if (nowMs - r[1] > HELLO_WINDOW_MS) {
                r[0] = 0;
                r[1] = nowMs;
            }
            if (++r[0] > MAX_HELLOS_PER_WINDOW) {
                return; // flood: say nothing at all
            }
        }
        Map<String, Object> msg;
        try {
            msg = Json.parseObject(new String(p.getData(), p.getOffset() + 1, p.getLength() - 1, StandardCharsets.UTF_8));
        } catch (Json.JsonException e) {
            return; // not ours; stay silent so nobody can use us to bounce traffic around
        }
        String nonce = Json.str(msg, "nonce");
        if (nonce == null || nonce.length() > 32 || hasControl(nonce)) {
            nonce = "";
        }
        if (!"hello".equals(Json.str(msg, "t"))) {
            return;
        }
        String name = Json.str(msg, "name");
        String device = Json.str(msg, "device");
        Long proto = Json.num(msg, "proto");
        if (name == null || name.isEmpty() || name.length() > MAX_NAME || hasControl(name)) {
            helloError(from, nonce, "bad_frame", "bad name");
            return;
        }
        if (proto == null || proto != 2L) {
            helloError(from, nonce, "bad_proto", "unsupported protocol: update the app or the plugin");
            return;
        }
        if (device == null) {
            device = "";
        }
        if (device.length() > 64 || hasControl(device)) {
            helloError(from, nonce, "bad_frame", "bad device");
            return;
        }
        String canonical = directory.canonicalName(name);
        if (canonical == null) {
            helloError(from, nonce, "not_whitelisted", "this name is not on the server whitelist");
            return;
        }
        String k = key(canonical);
        Session replaced = null;
        synchronized (lock) {
            Session existing = byName.get(k);
            if (existing != null) {
                if (!nonce.isEmpty() && nonce.equals(existing.helloNonce) && existing.welcomeDatagram != null) {
                    // the same hello again (our welcome got lost): repeat the same answer
                    sendRaw(existing.welcomeDatagram, from);
                    return;
                }
                boolean same = existing.device.equals(device);
                if (same || cfg.allowSecondDevice()) {
                    replaced = existing;
                } else {
                    helloError(from, nonce, "name_in_use", "this player is already connected from another device");
                    return;
                }
            }
            if (replaced == null && byId.size() >= MAX_CONNECTIONS) {
                helloError(from, nonce, "busy", "the server is full");
                return;
            }
            if (replaced != null) {
                removeSession(replaced);
            }
            byte[] aead = new byte[32];
            RANDOM.nextBytes(aead);
            int id;
            do {
                id = RANDOM.nextInt();
            } while (id == 0 || byId.containsKey(id));
            final int sid = id;
            final Session[] holder = new Session[1];
            Conn c = new Conn(handler, exec, plain -> sendControl(holder[0], plain), from, nowMs);
            Session s = new Session(id, canonical, k, device, aead, c);
            holder[0] = s;
            s.helloNonce = nonce;
            s.udpAddr = from;
            c.session = s;
            byId.put(id, s);
            byName.put(k, s);
            display.put(k, canonical);
            Map<String, Object> w = obj("t", "welcome",
                    "server", cfg.serverName(),
                    "session", sid & 0xFFFFFFFFL,
                    "key", Base64.getEncoder().encodeToString(aead),
                    "udp_port", (long) udpPort());
            w.put("nonce", nonce);
            byte[] json = Json.write(w).getBytes(StandardCharsets.UTF_8);
            byte[] dg = new byte[1 + json.length];
            dg[0] = PacketCrypto.HELLO;
            System.arraycopy(json, 0, dg, 1, json.length);
            s.welcomeDatagram = dg;
            sendRaw(dg, from);
            c.send(friendState(k));
            c.send(groupState(k));
            notifyFriends(k);
            notifyGroupMates(k);
        }
        if (replaced != null) {
            sendCloseDatagrams(replaced);
            replaced.conn.close();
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
        leaveRoom(s);
        notifyFriends(s.key);
        notifyGroupMates(s.key);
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
            if (a.call != null || a.room != null) {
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
            if (b.call != null || b.room != null) {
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

    // ------------------------------------------------------------ groups

    static final int MAX_GROUPS_PER_PLAYER = 20;
    static final int MAX_GROUP_MEMBERS = 20;
    static final int MAX_GROUP_NAME = 24;

    /** A saved group of players. Fields change only under the server lock. */
    private static final class Group {
        final String id;
        String name;
        String owner; // key
        final Set<String> members = new java.util.LinkedHashSet<>(); // keys
        Session.Room room; // live voice room, null when nobody is in it
        String pass; // "saltHex:sha256Hex" or null when anyone may enter

        Group(String id, String name, String owner) {
            this.id = id;
            this.name = name;
            this.owner = owner;
        }
    }

    private static String cleanGroupName(String n) {
        if (n == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n.length() && sb.length() < MAX_GROUP_NAME; i++) {
            char ch = n.charAt(i);
            if (ch < 0x20 || ch == 0x7f || ch == '\t' || ch == ',') {
                continue;
            }
            sb.append(ch);
        }
        String t = sb.toString().trim();
        return t.isEmpty() ? null : t;
    }

    private void groupResult(Session s, String id, boolean ok, String msg) {
        s.conn.send(obj("t", "group_result", "id", id == null ? "" : id, "ok", ok, "msg", msg));
    }

    private int groupsOf(String key) {
        int n = 0;
        for (Group g : groups.values()) {
            if (g.members.contains(key)) {
                n++;
            }
        }
        return n;
    }

    private Map<String, Object> groupState(String k) {
        List<Object> list = new ArrayList<>();
        for (Group g : groups.values()) {
            if (!g.members.contains(k)) {
                continue;
            }
            List<Object> ms = new ArrayList<>();
            for (String m : g.members) {
                ms.add(obj("name", disp(m), "online", byName.containsKey(m)));
            }
            List<Object> live = new ArrayList<>();
            if (g.room != null) {
                for (Session r : g.room.members) {
                    live.add(r.name);
                }
            }
            list.add(obj("id", g.id, "name", g.name, "owner", disp(g.owner), "members", ms, "live", live, "locked", g.pass != null));
        }
        return obj("t", "group_state", "groups", list);
    }

    private void pushGroupState(Collection<String> keys) {
        for (String k : keys) {
            Session s = byName.get(k);
            if (s != null) {
                s.conn.send(groupState(k));
            }
        }
    }

    /** Someone came online or went offline: refresh every group they are in. */
    private void notifyGroupMates(String k) {
        Set<String> mates = new java.util.LinkedHashSet<>();
        for (Group g : groups.values()) {
            if (g.members.contains(k)) {
                mates.addAll(g.members);
            }
        }
        mates.remove(k);
        pushGroupState(mates);
    }

    private Group memberGroup(Session s, String id) {
        Group g = id == null ? null : groups.get(id);
        if (g == null || !g.members.contains(s.key)) {
            groupResult(s, id, false, "No such group");
            return null;
        }
        return g;
    }

    // ---- passwords and the public directory

    static final int MAX_PASSWORD = 32;
    static final int MAX_PASS_FAILS = 5;
    static final long PASS_WINDOW_MS = 60_000;

    /** Trimmed password, "" for none, or null when it is too long or has control characters. */
    private static String cleanPassword(String p) {
        if (p == null) {
            return "";
        }
        if (p.length() > MAX_PASSWORD) {
            return null;
        }
        for (int i = 0; i < p.length(); i++) {
            if (p.charAt(i) < 0x20 || p.charAt(i) == 0x7f) {
                return null;
            }
        }
        return p;
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            sb.append(String.format("%02x", x & 0xff));
        }
        return sb.toString();
    }

    private static byte[] unhex(String h) {
        byte[] out = new byte[h.length() / 2];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) Integer.parseInt(h.substring(2 * i, 2 * i + 2), 16);
        }
        return out;
    }

    private static byte[] saltedHash(byte[] salt, String pw) {
        try {
            java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
            md.update(salt);
            return md.digest(pw.getBytes(StandardCharsets.UTF_8));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hashPassword(String pw) {
        byte[] salt = new byte[16];
        RANDOM.nextBytes(salt);
        return hex(salt) + ":" + hex(saltedHash(salt, pw));
    }

    private static boolean passwordMatches(String stored, String pw) {
        String[] p = stored.split(":");
        if (p.length != 2 || pw == null) {
            return false;
        }
        return java.security.MessageDigest.isEqual(unhex(p[1]), saltedHash(unhex(p[0]), pw));
    }

    /** Every group on the server (name, owner, size, whether it has a password), so players can find and join. */
    private Map<String, Object> groupDirectory() {
        List<Group> all;
        synchronized (lock) {
            all = new ArrayList<>(groups.values());
        }
        all.sort(Comparator.comparing((Group g) -> g.name.toLowerCase(Locale.ROOT)));
        List<Object> list = new ArrayList<>();
        synchronized (lock) {
            for (Group g : all) {
                if (list.size() >= 100) {
                    break;
                }
                list.add(obj("id", g.id, "name", g.name, "owner", disp(g.owner), "count", (long) g.members.size(),
                        "locked", g.pass != null, "live", (long) (g.room == null ? 0 : g.room.members.size())));
            }
        }
        return obj("t", "group_directory", "groups", list);
    }

    private void groupEnter(Session s, String id, String password) {
        synchronized (lock) {
            Group g = id == null ? null : groups.get(id);
            if (g == null) {
                groupResult(s, id, false, "No such group");
                return;
            }
            if (g.members.contains(s.key)) {
                groupResult(s, id, true, "You are already in this group");
                s.conn.send(groupState(s.key));
                return;
            }
            if (g.pass != null) {
                long now = System.currentTimeMillis();
                if (now - s.passFailSince > PASS_WINDOW_MS) {
                    s.passFailSince = now;
                    s.passFails = 0;
                }
                if (s.passFails >= MAX_PASS_FAILS) {
                    groupResult(s, id, false, "Too many wrong passwords. Wait a minute and try again");
                    return;
                }
                if (!passwordMatches(g.pass, password == null ? "" : password)) {
                    s.passFails++;
                    groupResult(s, id, false, "Wrong password");
                    return;
                }
            }
            if (g.members.size() >= MAX_GROUP_MEMBERS) {
                groupResult(s, id, false, "Group is full");
                return;
            }
            if (groupsOf(s.key) >= MAX_GROUPS_PER_PLAYER) {
                groupResult(s, id, false, "You are in too many groups");
                return;
            }
            g.members.add(s.key);
            saveGroups();
            groupResult(s, id, true, "Joined " + g.name);
            pushGroupState(g.members);
        }
    }

    private void groupSetPassword(Session s, String id, String password) {
        String pw = cleanPassword(password);
        synchronized (lock) {
            Group g = memberGroup(s, id);
            if (g == null) {
                return;
            }
            if (!g.owner.equals(s.key)) {
                groupResult(s, id, false, "Only the group owner can change the password");
            } else if (pw == null) {
                groupResult(s, id, false, "That password is not allowed");
            } else {
                g.pass = pw.isEmpty() ? null : hashPassword(pw);
                saveGroups();
                groupResult(s, id, true, pw.isEmpty() ? "Password removed" : "Password set");
                pushGroupState(g.members);
            }
        }
    }

    private void groupCreate(Session s, Map<String, Object> msg) {
        String name = cleanGroupName(Json.str(msg, "name"));
        if (name == null) {
            groupResult(s, null, false, "Give the group a name");
            return;
        }
        Object raw = msg.get("members");
        List<String> wanted = new ArrayList<>();
        if (raw instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof String str && wanted.size() < MAX_GROUP_MEMBERS) {
                    wanted.add(str);
                }
            }
        }
        synchronized (lock) {
            if (groupsOf(s.key) >= MAX_GROUPS_PER_PLAYER) {
                groupResult(s, null, false, "Too many groups");
                return;
            }
            String id;
            do {
                id = Integer.toHexString(RANDOM.nextInt(0x10000000) | 0x10000000);
            } while (groups.containsKey(id));
            Group g = new Group(id, name, s.key);
            String pw = cleanPassword(Json.str(msg, "password"));
            if (pw == null) {
                groupResult(s, null, false, "That password is not allowed");
                return;
            }
            g.pass = pw.isEmpty() ? null : hashPassword(pw);
            g.members.add(s.key);
            int skipped = 0;
            for (String w : wanted) {
                String canon = w.length() > MAX_NAME ? null : directory.canonicalName(w);
                if (canon == null || g.members.size() >= MAX_GROUP_MEMBERS) {
                    skipped++;
                    continue;
                }
                display.put(key(canon), canon);
                g.members.add(key(canon));
            }
            groups.put(id, g);
            saveGroups();
            groupResult(s, id, true, skipped == 0 ? "Group created" : "Group created, " + skipped + " name(s) not found");
            pushGroupState(g.members);
        }
    }

    private void groupAdd(Session s, String id, String who) {
        if (who == null || who.isEmpty() || who.length() > MAX_NAME || hasControl(who)) {
            groupResult(s, id, false, "Bad name");
            return;
        }
        synchronized (lock) {
            Group g = memberGroup(s, id);
            if (g == null) {
                return;
            }
            String canon = directory.canonicalName(who);
            if (canon == null) {
                groupResult(s, id, false, "Player not found on this server");
            } else if (g.members.contains(key(canon))) {
                groupResult(s, id, true, "Already in the group");
            } else if (g.members.size() >= MAX_GROUP_MEMBERS) {
                groupResult(s, id, false, "Group is full");
            } else if (groupsOf(key(canon)) >= MAX_GROUPS_PER_PLAYER) {
                groupResult(s, id, false, "That player is in too many groups");
            } else {
                display.put(key(canon), canon);
                g.members.add(key(canon));
                saveGroups();
                groupResult(s, id, true, "Added " + canon);
                pushGroupState(g.members);
            }
        }
    }

    private void groupRemove(Session s, String id, String who) {
        if (who == null || who.isEmpty() || who.length() > MAX_NAME || hasControl(who)) {
            groupResult(s, id, false, "Bad name");
            return;
        }
        synchronized (lock) {
            Group g = memberGroup(s, id);
            if (g == null) {
                return;
            }
            String wk = key(who);
            if (!g.owner.equals(s.key)) {
                groupResult(s, id, false, "Only the group owner can remove people");
            } else if (!g.members.contains(wk)) {
                groupResult(s, id, false, "Not in the group");
            } else if (wk.equals(s.key)) {
                groupResult(s, id, false, "Use leave to leave your own group");
            } else {
                Set<String> audience = dropMember(g, wk);
                groupResult(s, id, true, "Removed " + disp(wk));
                pushGroupState(audience);
            }
        }
    }

    private void groupLeave(Session s, String id) {
        synchronized (lock) {
            Group g = memberGroup(s, id);
            if (g == null) {
                return;
            }
            Set<String> audience = dropMember(g, s.key);
            groupResult(s, id, true, "You left the group");
            pushGroupState(audience);
        }
    }

    /** Remove a member (they stay informed), hand over ownership, delete an empty group. Caller holds the lock. */
    private Set<String> dropMember(Group g, String k) {
        Set<String> before = new java.util.LinkedHashSet<>(g.members);
        g.members.remove(k);
        Session gone = byName.get(k);
        if (gone != null && gone.room != null && g.room == gone.room) {
            leaveRoom(gone);
        }
        if (g.members.isEmpty()) {
            groups.remove(g.id);
        } else if (g.owner.equals(k)) {
            g.owner = g.members.iterator().next();
        }
        saveGroups();
        return before;
    }

    private void groupDelete(Session s, String id) {
        synchronized (lock) {
            Group g = memberGroup(s, id);
            if (g == null) {
                return;
            }
            if (!g.owner.equals(s.key)) {
                groupResult(s, id, false, "Only the group owner can delete it");
                return;
            }
            Set<String> before = new java.util.LinkedHashSet<>(g.members);
            if (g.room != null) {
                for (Session m : new ArrayList<>(g.room.members)) {
                    leaveRoom(m);
                }
            }
            groups.remove(id);
            saveGroups();
            groupResult(s, id, true, "Group deleted");
            pushGroupState(before); // everyone, the caller included, loses the group

        }
    }

    private void groupJoin(Session s, String id) {
        synchronized (lock) {
            Group g = memberGroup(s, id);
            if (g == null) {
                return;
            }
            if (s.room != null && s.room == g.room) {
                sendRoomState(g);
                return;
            }
            if (s.call != null || s.room != null) {
                s.conn.send(Conn.error("busy", "you are already in a call"));
                return;
            }
            boolean first = g.room == null || g.room.members.isEmpty();
            if (g.room == null) {
                g.room = new Session.Room(g.id);
            }
            int slot = g.room.freeSlot();
            if (slot < 0) {
                s.conn.send(Conn.error("busy", "the call is full"));
                return;
            }
            s.slot = slot;
            s.room = g.room;
            g.room.members.add(s);
            sendRoomState(g);
            if (first) {
                for (String m : g.members) {
                    Session o = byName.get(m);
                    if (o != null && o != s && o.room == null && o.call == null) {
                        o.conn.send(obj("t", "group_ring", "id", g.id, "name", g.name, "from", s.name));
                    }
                }
            }
            pushGroupState(g.members);
        }
    }

    private void sendRoomState(Group g) {
        List<Object> names = new ArrayList<>();
        for (Session m : g.room.members) {
            names.add(m.name);
        }
        List<Object> slots = new ArrayList<>();
        for (Session m : g.room.members) {
            slots.add(obj("name", m.name, "slot", (long) m.slot));
        }
        for (Session m : g.room.members) {
            m.conn.send(obj("t", "room_state", "id", g.id, "name", g.name, "members", names, "slots", slots));
        }
    }

    /** Take a phone out of its room, if any. Idempotent. Caller holds the lock. */
    private void leaveRoom(Session s) {
        Session.Room room = s.room;
        if (room == null) {
            return;
        }
        s.room = null;
        room.members.remove(s);
        s.conn.send(obj("t", "room_left", "id", room.groupId));
        Group g = groups.get(room.groupId);
        if (g == null) {
            return;
        }
        if (room.members.isEmpty()) {
            g.room = null;
        } else {
            sendRoomState(g);
        }
        pushGroupState(g.members);
    }

    private void loadGroups() {
        Path f = groupsFile();
        if (f == null || !Files.exists(f)) {
            return;
        }
        synchronized (lock) {
            try {
                for (String line : Files.readAllLines(f, StandardCharsets.UTF_8)) {
                    String[] parts = line.split("\t", -1);
                    if (parts.length < 4 || parts.length > 5 || parts[0].isEmpty() || parts[1].isEmpty() || parts[2].isEmpty()) {
                        continue;
                    }
                    Group g = new Group(parts[0], parts[1], key(parts[2]));
                    if (parts.length == 5 && parts[4].matches("[0-9a-f]{32}:[0-9a-f]{64}")) {
                        g.pass = parts[4];
                    }
                    display.put(key(parts[2]), parts[2]);
                    for (String m : parts[3].split(",")) {
                        if (!m.isEmpty()) {
                            display.put(key(m), m);
                            g.members.add(key(m));
                        }
                    }
                    g.members.add(g.owner);
                    groups.put(g.id, g);
                }
            } catch (IOException | RuntimeException e) {
                log.log(Level.WARNING, "could not read groups file", e);
            }
        }
    }

    private Path groupsFile() {
        Path f = cfg.friendsFile();
        return f == null ? null : f.resolveSibling("groups.txt");
    }

    /** Caller holds the lock. */
    private void saveGroups() {
        Path f = groupsFile();
        if (f == null) {
            return;
        }
        try {
            StringBuilder sb = new StringBuilder();
            for (Group g : groups.values()) {
                StringBuilder ms = new StringBuilder();
                for (String m : g.members) {
                    if (ms.length() > 0) {
                        ms.append(',');
                    }
                    ms.append(disp(m));
                }
                sb.append(g.id).append('\t').append(g.name).append('\t').append(disp(g.owner)).append('\t').append(ms)
                        .append('\t').append(g.pass == null ? "" : g.pass).append('\n');
            }
            Path parent = f.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
            Files.writeString(tmp, sb.toString(), StandardCharsets.UTF_8);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException e) {
            log.log(Level.WARNING, "could not save groups file", e);
        }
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
        if (len > MAX_UDP_PACKET || len < 2) {
            return;
        }
        byte[] d = p.getData();
        int off = p.getOffset();
        if ((d[off] & 0xff) == PacketCrypto.HELLO) {
            if (len <= 600) {
                handleHello(p);
            }
            return;
        }
        if (len < PacketCrypto.HEADER_LEN + 1 + PacketCrypto.TAG_LEN) {
            return;
        }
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
        InetSocketAddress from = (InetSocketAddress) p.getSocketAddress();
        s.conn.lastSeenMs = Conn.now();
        int kind = pt[0] & 0xff;
        boolean ctrlBit = counter < 0;
        if (ctrlBit != (kind >= ReliableStream.KIND_SEGMENT)) {
            return; // the counter's channel bit and the kind must agree
        }
        if (kind >= ReliableStream.KIND_SEGMENT) {
            // control traffic: its own source address (the app uses a separate socket for it)
            s.conn.ctrlAddr = from;
            if (!s.allowControl()) {
                return;
            }
            handleControl(s, kind, pt);
            return;
        }
        s.udpAddr = from;
        if (!s.allow()) {
            return;
        }
        if (kind == 1) {
            // Answer the keep-alive so the phone can prove the UDP path works in both directions.
            sendTo(s, new byte[] {1});
            return;
        }
        if (kind != 0) {
            return; // unknown kinds are ignored
        }
        if (pt.length < 1 + 4 + 1) {
            return; // timestamp + at least one Opus byte
        }
        Session.Room room = s.room;
        if (room != null) {
            // Group room: tell the listeners which speaker this is (kind 2 = slot byte + timestamp + Opus).
            byte[] out2 = new byte[pt.length + 1];
            out2[0] = 2;
            out2[1] = (byte) s.slot;
            System.arraycopy(pt, 1, out2, 2, pt.length - 1);
            for (Session m : room.members) {
                if (m != s) {
                    sendTo(m, out2);
                }
            }
            return;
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

    private void handleControl(Session s, int kind, byte[] pt) {
        Conn c = s.conn;
        long now = Conn.now();
        if (kind == ReliableStream.KIND_SEGMENT && pt.length > 9) {
            byte[] bytes = c.stream.onSegment(ReliableStream.getLong(pt, 1), pt, 9, pt.length - 9);
            c.receive(bytes);
        } else if (kind == ReliableStream.KIND_ACK && pt.length == 9) {
            c.stream.onAck(ReliableStream.getLong(pt, 1), now);
        } else if (kind == PacketCrypto.KIND_CLOSE) {
            c.close();
        }
    }

    /** Send control plaintext (segment, ack) to the phone's control address. */
    private void sendControl(Session s, byte[] plaintext) {
        if (s == null || stopping) {
            return;
        }
        InetSocketAddress to = s.conn.ctrlAddr;
        if (to == null) {
            return;
        }
        byte[] out = PacketCrypto.seal(s.aeadKey, s.id, s.ctrlCounter.incrementAndGet() | Long.MIN_VALUE,
                PacketCrypto.DIR_SERVER_TO_CLIENT, plaintext);
        sendRaw(out, to);
    }

    private void sendRaw(byte[] datagram, InetSocketAddress to) {
        try {
            udp.send(new DatagramPacket(datagram, datagram.length, to));
        } catch (IOException | RuntimeException e) {
            // phone unreachable or socket closed; drop
        }
    }

    /** Tell a phone its session is over (best effort, a couple of copies). */
    private void sendCloseDatagrams(Session s) {
        InetSocketAddress to = s.conn.ctrlAddr;
        if (to == null) {
            return;
        }
        for (int i = 0; i < 2; i++) {
            sendControl(s, new byte[] {(byte) PacketCrypto.KIND_CLOSE});
        }
    }

    /** Encrypt and send one plaintext datagram to a phone whose UDP address is known. */
    private void sendTo(Session peer, byte[] plaintext) {
        InetSocketAddress to = peer.udpAddr;
        if (to == null) {
            return;
        }
        byte[] out = PacketCrypto.seal(peer.aeadKey, peer.id, peer.sendCounter.incrementAndGet(),
                PacketCrypto.DIR_SERVER_TO_CLIENT, plaintext);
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
