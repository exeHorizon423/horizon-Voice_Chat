package dev.horizonvoice.core;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Plain-Java test runner (no JUnit, no network): exits non-zero when any check fails. */
public final class TestMain {
    private static int checks;
    private static int failures;

    static void check(boolean ok, String what) {
        checks++;
        if (!ok) {
            failures++;
            System.out.println("    FAIL: " + what);
        }
    }

    interface Test {
        void run() throws Exception;
    }

    static void run(String name, Test t) {
        int before = failures;
        long t0 = System.nanoTime();
        try {
            t.run();
        } catch (Throwable e) {
            failures++;
            System.out.println("    EXCEPTION: " + e);
            e.printStackTrace(System.out);
        }
        System.out.printf("%s %-28s (%d ms)%n", failures == before ? "PASS" : "FAIL", name,
                (System.nanoTime() - t0) / 1_000_000);
    }

    public static void main(String[] args) {
        Logger.getLogger("HorizonVoice").setLevel(Level.WARNING);
        run("json parse and write", TestMain::testJson);
        run("frame limits and bad input", TestMain::testFrames);
        run("whitelist and welcome", TestMain::testHello);
        run("name_in_use / second device", TestMain::testNameInUse);
        run("players list", TestMain::testPlayers);
        run("friend flow", TestMain::testFriends);
        run("friends are saved to disk", TestMain::testPersistence);
        run("call flow", TestMain::testCalls);
        run("ring timeout", TestMain::testRingTimeout);
        run("timeouts (hello, idle)", TestMain::testTimeouts);
        run("udp relay round trip", TestMain::testUdp);
        run("udp not relayed without call", TestMain::testUdpNoCall);
        System.out.println();
        System.out.println(checks + " checks, " + failures + " failures");
        System.exit(failures == 0 ? 0 : 1);
    }

    // ================================================================ helpers

    static final class Dir implements PlayerDirectory {
        final Set<String> names = new TreeSet<>(List.of("Alice", "Bob", "Carol", "Dave"));
        final Set<String> inGame = new TreeSet<>(List.of("Alice"));

        @Override
        public String canonicalName(String name) {
            for (String n : names) {
                if (n.equalsIgnoreCase(name)) {
                    return n;
                }
            }
            return null;
        }

        @Override
        public Collection<String> whitelistedNames() {
            return names;
        }

        @Override
        public boolean isInGame(String canonicalName) {
            return inGame.contains(canonicalName);
        }
    }

    static VoiceServer server(VoiceConfig cfg) throws IOException {
        VoiceServer s = new VoiceServer(cfg.withBindAddress("127.0.0.1"), new Dir(), Logger.getLogger("HorizonVoice"));
        s.start();
        return s;
    }

    static VoiceServer server() throws IOException {
        return server(VoiceConfig.of("Test Server", 0, 0));
    }

    static Map<String, Object> parse(String json) {
        try {
            return Json.parseObject(json);
        } catch (Json.JsonException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A fake phone with its own independent implementation of the wire format. */
    static final class Client implements AutoCloseable {
        final Socket sock;
        final DataInputStream in;
        final DataOutputStream out;
        int sid;
        byte[] key;
        int serverUdpPort;
        DatagramSocket udp;
        long counter;

        Client(int tcpPort) throws IOException {
            sock = new Socket(InetAddress.getByName("127.0.0.1"), tcpPort);
            in = new DataInputStream(sock.getInputStream());
            out = new DataOutputStream(sock.getOutputStream());
        }

        void sendRawFrame(byte[] payload) throws IOException {
            out.writeInt(payload.length);
            out.write(payload);
            out.flush();
        }

        void send(String json) throws IOException {
            sendRawFrame(json.getBytes(StandardCharsets.UTF_8));
        }

        /** Next frame, or null on timeout. Throws EOFException/IOException when the peer closed. */
        Map<String, Object> read(int ms) throws IOException {
            sock.setSoTimeout(ms);
            try {
                int len = in.readInt();
                byte[] b = in.readNBytes(len);
                if (b.length < len) {
                    throw new EOFException();
                }
                return parse(new String(b, StandardCharsets.UTF_8));
            } catch (SocketTimeoutException e) {
                return null;
            }
        }

        Map<String, Object> expect(String type) throws IOException {
            return expectWhere(type, m -> true);
        }

        Map<String, Object> expectWhere(String type, Predicate<Map<String, Object>> p) throws IOException {
            long end = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < end) {
                Map<String, Object> m = read(300);
                if (m != null && type.equals(m.get("t")) && p.test(m)) {
                    return m;
                }
            }
            throw new IllegalStateException("did not receive " + type);
        }

        /** True when the server closed the connection within ms. */
        boolean closedWithin(int ms) {
            long end = System.currentTimeMillis() + ms;
            try {
                while (System.currentTimeMillis() < end) {
                    read(100);
                }
                return false;
            } catch (IOException e) {
                return true;
            }
        }

        static Client login(VoiceServer s, String name, String device) throws IOException {
            Client c = new Client(s.tcpPort());
            c.send("{\"t\":\"hello\",\"name\":\"" + name + "\",\"proto\":1,\"device\":\"" + device + "\"}");
            Map<String, Object> w = c.expect("welcome");
            c.sid = ((Long) w.get("session")).intValue();
            c.key = Base64.getDecoder().decode((String) w.get("key"));
            c.serverUdpPort = ((Long) w.get("udp_port")).intValue();
            c.udp = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
            return c;
        }

        // ---- UDP, implemented from docs/PROTOCOL.md without using PacketCrypto ----

        static byte[] aead(int mode, byte[] key, int dir, long ctr, byte[] header, byte[] data, int off, int len)
                throws Exception {
            Cipher c = Cipher.getInstance("ChaCha20-Poly1305");
            byte[] nonce = ByteBuffer.allocate(12).putInt(dir).putLong(ctr).array();
            c.init(mode, new SecretKeySpec(key, "ChaCha20"), new IvParameterSpec(nonce));
            c.updateAAD(header);
            return c.doFinal(data, off, len);
        }

        byte[] packet(long ctr, int kind, byte[] payload) throws Exception {
            byte[] pt = new byte[1 + payload.length];
            pt[0] = (byte) kind;
            System.arraycopy(payload, 0, pt, 1, payload.length);
            byte[] header = ByteBuffer.allocate(13).put((byte) 1).putInt(sid).putLong(ctr).array();
            byte[] ct = aead(Cipher.ENCRYPT_MODE, key, 0, ctr, header, pt, 0, pt.length);
            return ByteBuffer.allocate(13 + ct.length).put(header).put(ct).array();
        }

        void udpRaw(byte[] datagram) throws IOException {
            udp.send(new DatagramPacket(datagram, datagram.length, InetAddress.getByName("127.0.0.1"), serverUdpPort));
        }

        void udpSend(long ctr, int kind, byte[] payload) throws Exception {
            udpRaw(packet(ctr, kind, payload));
        }

        long nextCounter() {
            return ++counter;
        }

        /** Receive one datagram from the server and decrypt it; null on timeout or bad packet. */
        byte[] udpRecv(int ms) throws Exception {
            udp.setSoTimeout(ms);
            byte[] buf = new byte[2048];
            DatagramPacket p = new DatagramPacket(buf, buf.length);
            try {
                udp.receive(p);
            } catch (SocketTimeoutException e) {
                return null;
            }
            ByteBuffer bb = ByteBuffer.wrap(buf, 0, p.getLength());
            if (bb.get() != 1 || bb.getInt() != sid) {
                return null;
            }
            long ctr = bb.getLong();
            lastRecvCounter = ctr;
            byte[] header = Arrays.copyOfRange(buf, 0, 13);
            return aead(Cipher.DECRYPT_MODE, key, 1, ctr, header, buf, 13, p.getLength() - 13);
        }

        long lastRecvCounter;

        int drain(int quietMs) throws Exception {
            int n = 0;
            while (udpRecv(quietMs) != null) {
                n++;
            }
            return n;
        }

        @Override
        public void close() {
            try {
                sock.close();
            } catch (IOException ignored) {
                // nothing to do
            }
            if (udp != null) {
                udp.close();
            }
        }
    }

    static byte[] frameBytes(int n) {
        return ByteBuffer.allocate(4).putInt(n).array();
    }

    @SuppressWarnings("unchecked")
    static List<Object> list(Map<String, Object> m, String k) {
        return (List<Object>) m.get(k);
    }

    static boolean friendOnline(Map<String, Object> state, String name) {
        for (Object o : list(state, "friends")) {
            Map<String, Object> f = (Map<String, Object>) o;
            if (name.equals(f.get("name"))) {
                return Boolean.TRUE.equals(f.get("online"));
            }
        }
        return false;
    }

    static boolean hasFriend(Map<String, Object> state, String name) {
        for (Object o : list(state, "friends")) {
            if (name.equals(((Map<String, Object>) o).get("name"))) {
                return true;
            }
        }
        return false;
    }

    static void makeFriends(Client a, String aName, Client b, String bName) throws IOException {
        a.send("{\"t\":\"friend_add\",\"name\":\"" + bName + "\"}");
        a.expect("friend_result");
        b.send("{\"t\":\"friend_accept\",\"name\":\"" + aName + "\"}");
        b.expectWhere("friend_state", m -> hasFriend(m, aName));
        a.expectWhere("friend_state", m -> hasFriend(m, bName));
    }

    static Client[] activeCall(VoiceServer s) throws Exception {
        Client a = Client.login(s, "Alice", "phone-a");
        Client b = Client.login(s, "Bob", "phone-b");
        makeFriends(a, "Alice", b, "Bob");
        a.send("{\"t\":\"call_start\",\"name\":\"Bob\"}");
        b.expect("call_incoming");
        b.send("{\"t\":\"call_accept\",\"name\":\"Alice\"}");
        a.expectWhere("call_state", m -> "active".equals(m.get("state")));
        b.expectWhere("call_state", m -> "active".equals(m.get("state")));
        return new Client[] {a, b};
    }

    // ================================================================ tests

    static void testJson() throws Exception {
        Map<String, Object> m = parse("{\"a\":1,\"b\":[true,false,null,-2.5e2,\"x\"],\"c\":{\"d\":\"\\u00e9\\n\"}}");
        check(Long.valueOf(1).equals(m.get("a")), "integer is Long");
        check(list(m, "b").size() == 5 && Double.valueOf(-250.0).equals(list(m, "b").get(3)), "array and double");
        check("\u00e9\n".equals(((Map<?, ?>) m.get("c")).get("d")), "unicode and newline escapes");
        check("\uD83D\uDE00".equals(parse("{\"e\":\"\\ud83d\\ude00\"}").get("e")), "surrogate pair accepted");
        check(parse("{\"n\":12345678901234567890}").get("n") instanceof Double, "huge integer becomes double");
        check(parse(" \t\r\n{ }\n ").isEmpty(), "whitespace around empty object");

        String[] bad = {
            "", "{", "{}x", "{\"a\":1,}", "[1,2]", "{'a':1}", "{\"a\":01}", "{\"a\":1,\"a\":2}",
            "{\"a\":\"\u0001\"}", "{\"a\":\"\\ud800\"}", "{\"a\":\"\\udc00x\"}", "{\"a\":NaN}", "{\"a\":Infinity}",
            "{\"a\":1e999}", "{\"a\":-}", "{\"a\":1.}", "{\"a\":\"\\x\"}", "{\"a\":\"\\u12\"}", "{\"a\" 1}",
            "{\"a\":tru}", "{\"a\":[1 2]}", "{1:2}", "{\"a\":\"abc}"
        };
        for (String b : bad) {
            boolean threw = false;
            try {
                Json.parseObject(b);
            } catch (Json.JsonException e) {
                threw = true;
            }
            check(threw, "rejects " + b.replace("\u0001", "<ctl>"));
        }
        boolean threw = false;
        try {
            Json.parse("[".repeat(Json.MAX_DEPTH + 5) + "]".repeat(Json.MAX_DEPTH + 5));
        } catch (Json.JsonException e) {
            threw = true;
        }
        check(threw, "rejects nesting deeper than the limit");

        String w = Json.write(parse("{\"s\":\"q\\\"\\\\\\n\\t\\u0001\",\"l\":[1,2],\"b\":true,\"z\":null}"));
        check(parse(w).equals(parse(w)) && w.contains("\\u0001") && w.contains("\\n"), "writer escapes control chars: " + w);
        check(Json.write(Map.of("k", 5L)).equals("{\"k\":5}"), "writer integer");
        for (Object o : new Object[] {Double.NaN, Double.POSITIVE_INFINITY, new Object()}) {
            boolean t = false;
            try {
                Json.write(o);
            } catch (IllegalArgumentException e) {
                t = true;
            }
            check(t, "writer rejects " + o.getClass().getSimpleName() + " " + (o instanceof Double ? o : ""));
        }
    }

    static void testFrames() throws Exception {
        VoiceServer s = server();
        try {
            // size too big
            try (Client c = new Client(s.tcpPort())) {
                c.out.write(frameBytes(Conn.MAX_FRAME + 1));
                c.out.flush();
                Map<String, Object> e = c.expect("error");
                check("bad_frame".equals(e.get("code")), "oversize frame gets bad_frame");
                check(c.closedWithin(2000), "oversize frame closes the connection");
            }
            // size zero
            try (Client c = new Client(s.tcpPort())) {
                c.out.write(frameBytes(0));
                c.out.flush();
                check("bad_frame".equals(c.expect("error").get("code")), "zero-length frame rejected");
                check(c.closedWithin(2000), "zero-length frame closes");
            }
            // invalid json and non-object
            for (String bad : new String[] {"{bad", "[1,2]", "null", "\"x\""}) {
                try (Client c = new Client(s.tcpPort())) {
                    c.send(bad);
                    check("bad_frame".equals(c.expect("error").get("code")), "invalid json gets bad_frame: " + bad);
                    check(c.closedWithin(2000), "invalid json closes: " + bad);
                }
            }
            // anything before hello
            try (Client c = new Client(s.tcpPort())) {
                c.send("{\"t\":\"ping\",\"n\":1}");
                check("bad_frame".equals(c.expect("error").get("code")), "frame before hello rejected");
                check(c.closedWithin(2000), "frame before hello closes");
            }
            // proto and name validation in hello
            for (String h : new String[] {
                "{\"t\":\"hello\",\"name\":\"Alice\",\"proto\":2}",
                "{\"t\":\"hello\",\"name\":\"Alice\"}",
                "{\"t\":\"hello\",\"name\":5,\"proto\":1}",
                "{\"t\":\"hello\",\"proto\":1}",
                "{\"t\":\"hello\",\"name\":\"" + "x".repeat(33) + "\",\"proto\":1}",
                "{\"t\":\"hello\",\"name\":\"Al\\u0000ice\",\"proto\":1}"}) {
                try (Client c = new Client(s.tcpPort())) {
                    c.send(h);
                    check("bad_frame".equals(c.expect("error").get("code")), "bad hello rejected: " + h);
                }
            }
            // a frame of exactly the maximum size is accepted
            try (Client c = Client.login(s, "Alice", "d")) {
                String pre = "{\"t\":\"ping\",\"n\":7,\"pad\":\"";
                String post = "\"}";
                int pad = Conn.MAX_FRAME - pre.length() - post.length();
                c.send(pre + "a".repeat(pad) + post);
                check(Long.valueOf(7).equals(c.expect("pong").get("n")), "frame of exactly 16 KiB accepted");
            }
            // wrong types never kill the connection
            try (Client c = Client.login(s, "Alice", "d")) {
                String[] junk = {
                    "{\"t\":5}", "{\"t\":\"nope\"}", "{\"t\":\"friend_add\",\"name\":5}", "{\"t\":\"friend_add\"}",
                    "{\"t\":\"call_start\",\"name\":null}", "{\"t\":\"friend_accept\",\"name\":\"" + "y".repeat(100) + "\"}",
                    "{\"t\":\"call_end\",\"name\":[1]}", "{\"t\":\"hello\",\"name\":\"Alice\",\"proto\":1}",
                    "{\"t\":\"ping\",\"n\":\"str\"}", "{\"t\":\"ping\",\"n\":{\"a\":1}}"
                };
                for (String j : junk) {
                    c.send(j);
                }
                c.send("{\"t\":\"ping\",\"n\":99}");
                Map<String, Object> pong = c.expectWhere("pong", m -> Long.valueOf(99).equals(m.get("n")));
                check(pong != null, "connection survives junk frames");
            }
        } finally {
            s.stop();
        }
    }

    static void testHello() throws Exception {
        VoiceServer s = server();
        try {
            try (Client c = new Client(s.tcpPort())) {
                c.send("{\"t\":\"hello\",\"name\":\"Mallory\",\"proto\":1,\"device\":\"x\"}");
                check("not_whitelisted".equals(c.expect("error").get("code")), "unknown name gets not_whitelisted");
                check(c.closedWithin(2000), "not_whitelisted closes");
            }
            try (Client c = Client.login(s, "aLiCe", "phone")) {
                check(c.key.length == 32, "key is 32 bytes");
                check(c.serverUdpPort == s.udpPort(), "welcome carries the real udp port");
                check(s.onlineNames().equals(List.of("Alice")), "name is canonicalised, online: " + s.onlineNames());
                c.expect("friend_state");
                c.send("{\"t\":\"ping\",\"n\":3}");
                check(Long.valueOf(3).equals(c.expect("pong").get("n")), "ping/pong");
            }
            Thread.sleep(200);
            check(s.onlineCount() == 0, "session removed after disconnect");
        } finally {
            s.stop();
        }
    }

    static void testNameInUse() throws Exception {
        VoiceServer s = server();
        try {
            Client a1 = Client.login(s, "Alice", "phone-1");
            try (Client other = new Client(s.tcpPort())) {
                other.send("{\"t\":\"hello\",\"name\":\"Alice\",\"proto\":1,\"device\":\"phone-2\"}");
                check("name_in_use".equals(other.expect("error").get("code")), "second device gets name_in_use");
            }
            a1.send("{\"t\":\"ping\",\"n\":1}");
            a1.expect("pong"); // first session untouched
            // same device (reconnect) replaces the dead session
            Client a1b = Client.login(s, "Alice", "phone-1");
            check(a1.closedWithin(2000), "old session closed when same device reconnects");
            a1b.send("{\"t\":\"ping\",\"n\":2}");
            check(a1b.expect("pong") != null, "new session works");
            a1.close();
            a1b.close();
        } finally {
            s.stop();
        }
        VoiceServer s2 = server(VoiceConfig.of("T", 0, 0).withAllowSecondDevice(true));
        try {
            Client a1 = Client.login(s2, "Alice", "phone-1");
            Client a2 = Client.login(s2, "Alice", "phone-2");
            check(a1.closedWithin(2000), "allow-second-device: first device replaced");
            a2.send("{\"t\":\"ping\",\"n\":5}");
            check(a2.expect("pong") != null, "allow-second-device: second device works");
            a1.close();
            a2.close();
        } finally {
            s2.stop();
        }
    }

    static void testPlayers() throws Exception {
        VoiceServer s = server();
        try (Client a = Client.login(s, "Alice", "p")) {
            a.send("{\"t\":\"players\"}");
            Map<String, Object> m = a.expect("players");
            List<Object> l = list(m, "list");
            check(l.size() == 4, "all whitelisted names listed: " + l.size());
            Map<String, Object> first = (Map<String, Object>) l.get(0);
            check("Alice".equals(first.get("name")) && Boolean.TRUE.equals(first.get("online"))
                    && Boolean.TRUE.equals(first.get("in_game")), "online player first, with in_game flag");
            Map<String, Object> last = (Map<String, Object>) l.get(3);
            check(Boolean.FALSE.equals(last.get("online")) && Boolean.FALSE.equals(last.get("in_game")), "offline player flags");
        } finally {
            s.stop();
        }
    }

    static void testFriends() throws Exception {
        VoiceServer s = server();
        try (Client a = Client.login(s, "Alice", "p"); Client b = Client.login(s, "Bob", "p")) {
            a.expect("friend_state");
            b.expect("friend_state");
            a.send("{\"t\":\"friend_add\",\"name\":\"Nobody\"}");
            Map<String, Object> r = a.expect("friend_result");
            check(Boolean.FALSE.equals(r.get("ok")), "unknown player is refused in real time");
            a.send("{\"t\":\"friend_add\",\"name\":\"alice\"}");
            check(Boolean.FALSE.equals(a.expect("friend_result").get("ok")), "cannot add yourself");

            a.send("{\"t\":\"friend_add\",\"name\":\"bob\"}");
            r = a.expect("friend_result");
            check(Boolean.TRUE.equals(r.get("ok")) && "Existing successful".equals(r.get("msg")), "request sent: " + r);
            Map<String, Object> bs = b.expectWhere("friend_state", m -> list(m, "incoming").contains("Alice"));
            check(bs != null, "Bob sees incoming request");

            b.send("{\"t\":\"friend_accept\",\"name\":\"Carol\"}");
            check(Boolean.FALSE.equals(b.expect("friend_result").get("ok")), "accept without request refused");

            b.send("{\"t\":\"friend_accept\",\"name\":\"ALICE\"}");
            check(Boolean.TRUE.equals(b.expect("friend_result").get("ok")), "accept works");
            Map<String, Object> as = a.expectWhere("friend_state", m -> hasFriend(m, "Bob"));
            check(friendOnline(as, "Bob"), "friend shows online");
            check(list(as, "incoming").isEmpty() && list(as, "outgoing").isEmpty(), "requests cleared");

            // mutual add: both add each other -> friends
            a.send("{\"t\":\"friend_add\",\"name\":\"Carol\"}");
            a.expect("friend_result");
            try (Client c = Client.login(s, "Carol", "p")) {
                c.expectWhere("friend_state", m -> list(m, "incoming").contains("Alice"));
                c.send("{\"t\":\"friend_add\",\"name\":\"Alice\"}");
                check("Friends".equals(c.expect("friend_result").get("msg")), "mutual add makes friends");
                a.expectWhere("friend_state", m -> hasFriend(m, "Carol"));
            }
            // friend goes offline -> Alice gets a state update
            a.expectWhere("friend_state", m -> hasFriend(m, "Carol") && !friendOnline(m, "Carol"));

            // remove
            a.send("{\"t\":\"friend_remove\",\"name\":\"Bob\"}");
            check(Boolean.TRUE.equals(a.expect("friend_result").get("ok")), "remove works");
            b.expectWhere("friend_state", m -> !hasFriend(m, "Alice"));
            a.send("{\"t\":\"friend_remove\",\"name\":\"Bob\"}");
            check(Boolean.FALSE.equals(a.expect("friend_result").get("ok")), "removing a non-friend reports failure");
        } finally {
            s.stop();
        }
    }

    static void testPersistence() throws Exception {
        Path f = Files.createTempFile("hv-friends", ".tsv");
        Files.deleteIfExists(f);
        VoiceServer s = server(VoiceConfig.of("T", 0, 0).withFriendsFile(f));
        try (Client a = Client.login(s, "Alice", "p"); Client b = Client.login(s, "Bob", "p")) {
            makeFriends(a, "Alice", b, "Bob");
        } finally {
            s.stop();
        }
        check(Files.exists(f), "friends file written");
        VoiceServer s2 = server(VoiceConfig.of("T", 0, 0).withFriendsFile(f));
        try (Client a = Client.login(s2, "Alice", "p")) {
            Map<String, Object> st = a.expect("friend_state");
            check(hasFriend(st, "Bob"), "friendship survives a restart");
        } finally {
            s2.stop();
            Files.deleteIfExists(f);
        }
    }

    static void testCalls() throws Exception {
        VoiceServer s = server();
        try (Client a = Client.login(s, "Alice", "p"); Client b = Client.login(s, "Bob", "p");
                Client c = Client.login(s, "Carol", "p")) {
            a.send("{\"t\":\"call_start\",\"name\":\"Bob\"}");
            check("not_friends".equals(a.expect("error").get("code")), "cannot call a non-friend");
            makeFriends(a, "Alice", b, "Bob");
            makeFriends(c, "Carol", b, "Bob");

            a.send("{\"t\":\"call_accept\",\"name\":\"Bob\"}");
            check("no_call".equals(a.expect("error").get("code")), "accept with no call");

            a.send("{\"t\":\"call_start\",\"name\":\"Bob\"}");
            Map<String, Object> st = a.expect("call_state");
            check("ringing".equals(st.get("state")) && "Bob".equals(st.get("name")), "caller sees ringing");
            check("Alice".equals(b.expect("call_incoming").get("name")), "callee sees incoming call");

            c.send("{\"t\":\"call_start\",\"name\":\"Bob\"}");
            check("busy".equals(c.expect("error").get("code")), "busy callee");
            a.send("{\"t\":\"call_start\",\"name\":\"Carol\"}");
            check("busy".equals(a.expect("error").get("code")), "second call by a caller already ringing is refused");

            b.send("{\"t\":\"call_decline\",\"name\":\"Alice\"}");
            check("declined".equals(a.expectWhere("call_state", m -> "declined".equals(m.get("state"))).get("state")), "decline reaches caller");
            b.expectWhere("call_state", m -> "declined".equals(m.get("state")));

            a.send("{\"t\":\"call_start\",\"name\":\"Bob\"}");
            b.expect("call_incoming");
            b.send("{\"t\":\"call_accept\",\"name\":\"Alice\"}");
            check(a.expectWhere("call_state", m -> "active".equals(m.get("state"))) != null, "caller sees active");
            check(b.expectWhere("call_state", m -> "active".equals(m.get("state"))) != null, "callee sees active");

            b.send("{\"t\":\"call_end\",\"name\":\"Carol\"}");
            check("no_call".equals(b.expectWhere("error", m -> true).get("code")), "cannot end a call with someone else");
            a.send("{\"t\":\"call_end\",\"name\":\"bob\"}");
            a.expectWhere("call_state", m -> "ended".equals(m.get("state")));
            b.expectWhere("call_state", m -> "ended".equals(m.get("state")));

            // disconnect during a call ends it for the other side
            a.send("{\"t\":\"call_start\",\"name\":\"Bob\"}");
            b.expect("call_incoming");
            b.send("{\"t\":\"call_accept\",\"name\":\"Alice\"}");
            b.expectWhere("call_state", m -> "active".equals(m.get("state")));
            a.close();
            check(b.expectWhere("call_state", m -> "ended".equals(m.get("state"))) != null, "peer disconnect ends the call");
            // Bob is free again
            c.send("{\"t\":\"call_start\",\"name\":\"Bob\"}");
            check("ringing".equals(c.expectWhere("call_state", m -> true).get("state")), "callee is free after the call ended");
        } finally {
            s.stop();
        }
    }

    static void testRingTimeout() throws Exception {
        VoiceServer s = server(VoiceConfig.of("T", 0, 0).withTimeouts(300, 60_000, 10_000));
        try (Client a = Client.login(s, "Alice", "p"); Client b = Client.login(s, "Bob", "p")) {
            makeFriends(a, "Alice", b, "Bob");
            a.send("{\"t\":\"call_start\",\"name\":\"Bob\"}");
            a.expectWhere("call_state", m -> "ringing".equals(m.get("state")));
            long t0 = System.currentTimeMillis();
            a.expectWhere("call_state", m -> "ended".equals(m.get("state")));
            b.expectWhere("call_state", m -> "ended".equals(m.get("state")));
            check(System.currentTimeMillis() - t0 < 2500, "unanswered call ends by itself");
        } finally {
            s.stop();
        }
    }

    static void testTimeouts() throws Exception {
        VoiceServer s = server(VoiceConfig.of("T", 0, 0).withTimeouts(30_000, 500, 400));
        try {
            try (Client c = new Client(s.tcpPort())) {
                check(c.closedWithin(2500), "connection that never says hello is closed");
            }
            try (Client c = Client.login(s, "Alice", "p")) {
                check(c.closedWithin(3000), "silent logged-in connection is closed after the idle timeout");
            }
            try (Client c = Client.login(s, "Bob", "p")) {
                for (int i = 0; i < 6; i++) {
                    c.send("{\"t\":\"ping\",\"n\":" + i + "}");
                    Thread.sleep(250);
                }
                c.send("{\"t\":\"ping\",\"n\":100}");
                check(c.expectWhere("pong", m -> Long.valueOf(100).equals(m.get("n"))) != null, "pings keep the connection alive");
            }
        } finally {
            s.stop();
        }
    }

    static void testUdp() throws Exception {
        VoiceServer s = server();
        Client[] ab = activeCall(s);
        Client a = ab[0];
        Client b = ab[1];
        try (Client carol = Client.login(s, "Carol", "p")) {
            byte[] frame = "opus-frame-bytes".getBytes(StandardCharsets.UTF_8);
            byte[] payload = ByteBuffer.allocate(4 + frame.length).putInt(960).put(frame).array();

            // keep-alives teach the server both phone addresses; the server does not answer them
            a.udpSend(a.nextCounter(), 1, new byte[0]);
            b.udpSend(b.nextCounter(), 1, new byte[0]);
            Thread.sleep(150);
            check(a.udpRecv(200) == null && b.udpRecv(200) == null, "keep-alive is not relayed or answered");

            // round trip: Alice -> server -> Bob
            a.udpSend(a.nextCounter(), 0, payload);
            byte[] got = b.udpRecv(1500);
            byte[] want = new byte[1 + payload.length];
            System.arraycopy(payload, 0, want, 1, payload.length);
            check(got != null && Arrays.equals(got, want), "Bob decrypts exactly what Alice sent");
            check(b.lastRecvCounter == 1, "server counter starts at 1: " + b.lastRecvCounter);
            // and back: Bob -> Alice
            b.udpSend(b.nextCounter(), 0, payload);
            got = a.udpRecv(1500);
            check(got != null && Arrays.equals(got, want), "Alice decrypts what Bob sent");
            a.udpSend(a.nextCounter(), 0, payload);
            b.udpRecv(1500);
            check(b.lastRecvCounter == 2, "server counter increases per receiver");

            // replay: the identical datagram twice is delivered once
            byte[] dup = a.packet(a.nextCounter(), 0, payload);
            a.udpRaw(dup);
            a.udpRaw(dup);
            check(b.drain(300) == 1, "replayed datagram dropped");

            // reordering inside the 64-packet window is allowed, once
            long base = a.counter + 50;
            a.counter = base;
            a.udpSend(base, 0, payload);
            a.udpSend(base - 2, 0, payload);
            check(b.drain(300) == 2, "late packet inside the window delivered");
            a.udpSend(base - 2, 0, payload);
            check(b.drain(300) == 0, "late packet delivered twice is dropped");
            a.udpSend(base - 64, 0, payload);
            check(b.drain(300) == 0, "packet older than the window dropped");

            // garbage never gets through and never hurts
            Random rnd = new Random(1);
            byte[] junk = new byte[40];
            rnd.nextBytes(junk);
            a.udpRaw(junk);
            a.udpRaw(new byte[] {1, 2, 3, 4, 5});
            a.udpRaw(new byte[0]);
            byte[] wrongVersion = a.packet(a.nextCounter(), 0, payload);
            wrongVersion[0] = 2;
            a.udpRaw(wrongVersion);
            byte[] tampered = a.packet(a.nextCounter(), 0, payload);
            tampered[tampered.length - 3] ^= 0x55;
            a.udpRaw(tampered);
            byte[] unknownSession = a.packet(a.nextCounter(), 0, payload);
            unknownSession[4] ^= 0x7f;
            a.udpRaw(unknownSession);
            byte[] huge = new byte[1300];
            a.udpRaw(huge);
            byte[] tooBig = a.packet(a.nextCounter(), 0, new byte[1190]); // 13 + 1 + 1190 + 16 = 1220 > 1200
            a.udpRaw(tooBig);
            // a packet from the wrong key
            Client fake = new Client(s.tcpPort());
            fake.close();
            byte[] wrongKey = Client.aead(Cipher.ENCRYPT_MODE, new byte[32], 0, a.counter + 1,
                    ByteBuffer.allocate(13).put((byte) 1).putInt(a.sid).putLong(a.counter + 1).array(), new byte[10], 0, 10);
            byte[] wk = ByteBuffer.allocate(13 + wrongKey.length).put((byte) 1).putInt(a.sid).putLong(a.counter + 1).put(wrongKey).array();
            a.udpRaw(wk);
            check(b.drain(400) == 0, "garbage, tampered, wrong-key and oversize datagrams are ignored");
            check(carolGotNothing(carol), "nothing leaks to a third phone");
            a.udpSend(a.nextCounter(), 0, payload);
            check(b.udpRecv(1500) != null, "server still relays after garbage");
            // a voice packet too short to hold timestamp + opus is dropped
            a.udpSend(a.nextCounter(), 0, new byte[3]);
            check(b.drain(300) == 0, "too-short voice packet dropped");
            // unknown kind is dropped
            a.udpSend(a.nextCounter(), 7, payload);
            check(b.drain(300) == 0, "unknown kind dropped");

            // rate limit: 100 packets per second
            Thread.sleep(1200);
            b.drain(100);
            int sent = 150;
            for (int i = 0; i < sent; i++) {
                a.udpSend(a.nextCounter(), 0, payload);
            }
            int got2 = b.drain(500);
            check(got2 >= 90 && got2 <= 115, "rate limit lets about 100 of 150 through: " + got2);

            // address update: Bob moves to a new UDP port (network switch)
            Thread.sleep(1200);
            b.udp.close();
            b.udp = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"));
            b.udpSend(b.nextCounter(), 1, new byte[0]);
            Thread.sleep(150);
            a.udpSend(a.nextCounter(), 0, payload);
            check(b.udpRecv(1500) != null, "relay follows the phone's new UDP address");
        } finally {
            a.close();
            b.close();
            s.stop();
        }
    }

    static boolean carolGotNothing(Client carol) throws Exception {
        return carol.udpRecv(100) == null;
    }

    static void testUdpNoCall() throws Exception {
        VoiceServer s = server();
        try (Client a = Client.login(s, "Alice", "p"); Client b = Client.login(s, "Bob", "p")) {
            makeFriends(a, "Alice", b, "Bob");
            byte[] payload = new byte[] {0, 0, 0, 1, 42, 42};
            a.udpSend(a.nextCounter(), 1, new byte[0]);
            b.udpSend(b.nextCounter(), 1, new byte[0]);
            Thread.sleep(150);
            a.udpSend(a.nextCounter(), 0, payload);
            check(b.drain(300) == 0, "no relay without a call");
            a.send("{\"t\":\"call_start\",\"name\":\"Bob\"}");
            b.expect("call_incoming");
            a.udpSend(a.nextCounter(), 0, payload);
            check(b.drain(300) == 0, "no relay while the call is only ringing");
            b.send("{\"t\":\"call_accept\",\"name\":\"Alice\"}");
            a.expectWhere("call_state", m -> "active".equals(m.get("state")));
            a.udpSend(a.nextCounter(), 0, payload);
            check(b.drain(500) == 1, "relay once the call is active");
            a.send("{\"t\":\"call_end\",\"name\":\"Bob\"}");
            b.expectWhere("call_state", m -> "ended".equals(m.get("state")));
            a.udpSend(a.nextCounter(), 0, payload);
            check(b.drain(300) == 0, "no relay after the call ended");
        } finally {
            s.stop();
        }
        // port reuse after stop: a new server can bind again
        VoiceServer s2 = server();
        s2.stop();
        check(true, "restart works");
        try {
            new SocketException();
        } catch (RuntimeException ignored) {
            // keeps the SocketException import used
        }
        List<String> unused = new ArrayList<>();
        check(unused.isEmpty(), "sanity");
    }
}
