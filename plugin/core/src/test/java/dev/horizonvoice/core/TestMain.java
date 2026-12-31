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
import java.util.HashMap;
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
        run("login, frame limits, bad input", TestMain::testFrames);
        run("whitelist and welcome", TestMain::testHello);
        run("name_in_use / second device", TestMain::testNameInUse);
        run("players list", TestMain::testPlayers);
        run("friend flow", TestMain::testFriends);
        run("friends are saved to disk", TestMain::testPersistence);
        run("call flow", TestMain::testCalls);
        run("ring timeout", TestMain::testRingTimeout);
        run("timeouts (idle)", TestMain::testTimeouts);
        run("login repeat and flood", () -> { testHelloRepeat(); testHelloFlood(); });
        run("reliable stream under loss", TestMain::testStreamLoss);
        run("flows under 30% loss", TestMain::testLossyLogin);
        run("setup message helpers", TestMain::testSetupInfo);
        run("udp relay round trip", TestMain::testUdp);
        run("udp not relayed without call", TestMain::testUdpNoCall);
        run("groups: create, edit, persist", TestMain::testGroups);
        run("groups: voice room relay", TestMain::testGroupRoom);
        run("groups: passwords and the public list", TestMain::testGroupPasswords);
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
        return server(VoiceConfig.of("Test Server", 0));
    }

    static Map<String, Object> parse(String json) {
        try {
            return Json.parseObject(json);
        } catch (Json.JsonException e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * A fake phone. Control runs on one UDP socket, voice on another one (as in the app), so the
     * server has to keep two addresses per phone. {@link #loss} drops that share of the datagrams
     * this phone would send or receive on the control socket.
     */
    static final class Client implements AutoCloseable {
        static final InetAddress LOCAL;

        static {
            try {
                LOCAL = InetAddress.getByName("127.0.0.1");
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        }

        final int port;
        DatagramSocket ctrl;
        int sid;
        byte[] key;
        int serverUdpPort;
        DatagramSocket udp;
        long counter;
        long ctrlCounter;
        double loss;
        final Random lossRnd = new Random(7);
        ReliableStream stream;
        byte[] inbuf = new byte[0];
        final java.util.ArrayDeque<Map<String, Object>> frames = new java.util.ArrayDeque<>();
        volatile boolean closedByServer;
        /** Every frame received so far, for tests that drive several phones from one thread. */
        final List<Map<String, Object>> log = new ArrayList<>();

        boolean saw(String type, Predicate<Map<String, Object>> p) {
            for (Map<String, Object> m : log) {
                if (type.equals(m.get("t")) && p.test(m)) {
                    return true;
                }
            }
            return false;
        }

        String nonce = "n" + System.nanoTime();
        Map<String, Object> reply;

        Client(int port) throws IOException {
            this.port = port;
            ctrl = new DatagramSocket(0, LOCAL);
        }

        // ---- login (plaintext datagram, 2 + JSON) ----

        void rawHello(String json) throws IOException {
            byte[] j = json.getBytes(StandardCharsets.UTF_8);
            byte[] d = new byte[1 + j.length];
            d[0] = 2;
            System.arraycopy(j, 0, d, 1, j.length);
            ctrl.send(new DatagramPacket(d, d.length, LOCAL, port));
        }

        void hello(String name, String device) throws IOException {
            rawHello("{\"t\":\"hello\",\"name\":\"" + name + "\",\"proto\":2,\"device\":\"" + device
                    + "\",\"nonce\":\"" + nonce + "\"}");
        }

        /** The next plaintext login answer (welcome or error), or null on timeout. */
        Map<String, Object> helloReply(int ms) throws IOException {
            long end = System.currentTimeMillis() + ms;
            while (true) {
                long left = end - System.currentTimeMillis();
                if (left <= 0) {
                    return null;
                }
                ctrl.setSoTimeout((int) left);
                byte[] buf = new byte[2048];
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    ctrl.receive(p);
                } catch (SocketTimeoutException e) {
                    return null;
                }
                if (p.getLength() >= 2 && buf[0] == 2) {
                    return parse(new String(buf, 1, p.getLength() - 1, StandardCharsets.UTF_8));
                }
            }
        }

        void start(Map<String, Object> w) {
            sid = ((Long) w.get("session")).intValue();
            key = Base64.getDecoder().decode((String) w.get("key"));
            serverUdpPort = ((Long) w.get("udp_port")).intValue();
            try {
                udp = new DatagramSocket(0, LOCAL);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
            stream = new ReliableStream(pt -> sendCtrl(pt));
        }

        // ---- control stream ----

        void sendCtrl(byte[] plaintext) {
            try {
                if (loss > 0 && lossRnd.nextDouble() < loss) {
                    return;
                }
                byte[] d = packet(++ctrlCounter | Long.MIN_VALUE, plaintext);
                ctrl.send(new DatagramPacket(d, d.length, LOCAL, serverUdpPort));
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        void sendRawFrame(byte[] payload) {
            stream.write(ByteBuffer.allocate(4 + payload.length).putInt(payload.length).put(payload).array(),
                    Conn.now());
        }

        void send(String json) throws IOException {
            sendRawFrame(json.getBytes(StandardCharsets.UTF_8));
        }

        /** Next frame, or null on timeout. Keeps the stream running (acks, retransmits) while it waits. */
        Map<String, Object> read(int ms) throws IOException {
            long end = System.currentTimeMillis() + ms;
            while (true) {
                if (!frames.isEmpty()) {
                    return frames.poll();
                }
                long left = end - System.currentTimeMillis();
                if (left <= 0 || closedByServer) {
                    return null;
                }
                stream.tick(Conn.now());
                ctrl.setSoTimeout((int) Math.max(1, Math.min(left, 50)));
                byte[] buf = new byte[2048];
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                try {
                    ctrl.receive(p);
                } catch (SocketTimeoutException e) {
                    continue;
                }
                if (loss > 0 && lossRnd.nextDouble() < loss) {
                    continue;
                }
                try {
                    onCtrlDatagram(buf, p.getLength());
                } catch (Exception e) {
                    throw new IOException(e);
                }
            }
        }

        void onCtrlDatagram(byte[] buf, int len) throws Exception {
            ByteBuffer bb = ByteBuffer.wrap(buf, 0, len);
            if (bb.get() != 1 || bb.getInt() != sid) {
                return;
            }
            long ctr = bb.getLong();
            if (ctr >= 0) {
                return;
            }
            byte[] header = Arrays.copyOfRange(buf, 0, 13);
            byte[] pt;
            try {
                pt = aead(Cipher.DECRYPT_MODE, key, 1, ctr, header, buf, 13, len - 13);
            } catch (java.security.GeneralSecurityException e) {
                return;
            }
            if (pt[0] == 3) {
                byte[] got = stream.onSegment(ReliableStream.getLong(pt, 1), pt, 9, pt.length - 9);
                feed(got);
            } else if (pt[0] == 4) {
                stream.onAck(ReliableStream.getLong(pt, 1), Conn.now());
            } else if (pt[0] == 5) {
                closedByServer = true;
            }
        }

        void feed(byte[] bytes) {
            byte[] all = Arrays.copyOf(inbuf, inbuf.length + bytes.length);
            System.arraycopy(bytes, 0, all, inbuf.length, bytes.length);
            int pos = 0;
            while (all.length - pos >= 4) {
                int n = ByteBuffer.wrap(all, pos, 4).getInt();
                if (all.length - pos - 4 < n) {
                    break;
                }
                Map<String, Object> f = parse(new String(all, pos + 4, n, StandardCharsets.UTF_8));
                frames.add(f);
                log.add(f);
                pos += 4 + n;
            }
            inbuf = Arrays.copyOfRange(all, pos, all.length);
        }

        Map<String, Object> expect(String type) throws IOException {
            return expectWhere(type, m -> true);
        }

        Map<String, Object> expectWhere(String type, Predicate<Map<String, Object>> p) throws IOException {
            long end = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < end) {
                Map<String, Object> m = read(300);
                if (m != null && type.equals(m.get("t")) && p.test(m)) {
                    return m;
                }
            }
            throw new IllegalStateException("did not receive " + type);
        }

        /** True when the server told us the session is over within ms. */
        boolean closedWithin(int ms) throws IOException {
            long end = System.currentTimeMillis() + ms;
            while (System.currentTimeMillis() < end) {
                if (closedByServer) {
                    return true;
                }
                read(50);
            }
            return closedByServer;
        }

        static Client login(VoiceServer s, String name, String device) throws IOException {
            Client c = new Client(s.udpPort());
            c.hello(name, device);
            Map<String, Object> w = c.helloReply(3000);
            if (w == null || !"welcome".equals(w.get("t"))) {
                throw new IllegalStateException("no welcome: " + w);
            }
            c.start(w);
            return c;
        }

        // ---- voice, implemented from docs/PROTOCOL.md without using PacketCrypto ----

        static byte[] aead(int mode, byte[] key, int dir, long ctr, byte[] header, byte[] data, int off, int len)
                throws Exception {
            Cipher c = Cipher.getInstance("ChaCha20-Poly1305");
            byte[] nonce = ByteBuffer.allocate(12).putInt(dir).putLong(ctr).array();
            c.init(mode, new SecretKeySpec(key, "ChaCha20"), new IvParameterSpec(nonce));
            c.updateAAD(header);
            return c.doFinal(data, off, len);
        }

        byte[] packet(long ctr, byte[] pt) throws Exception {
            byte[] header = ByteBuffer.allocate(13).put((byte) 1).putInt(sid).putLong(ctr).array();
            byte[] ct = aead(Cipher.ENCRYPT_MODE, key, 0, ctr, header, pt, 0, pt.length);
            return ByteBuffer.allocate(13 + ct.length).put(header).put(ct).array();
        }

        byte[] packet(long ctr, int kind, byte[] payload) throws Exception {
            byte[] pt = new byte[1 + payload.length];
            pt[0] = (byte) kind;
            System.arraycopy(payload, 0, pt, 1, payload.length);
            return packet(ctr, pt);
        }

        void udpRaw(byte[] datagram) throws IOException {
            udp.send(new DatagramPacket(datagram, datagram.length, LOCAL, serverUdpPort));
        }

        void udpSend(long ctr, int kind, byte[] payload) throws Exception {
            udpRaw(packet(ctr, kind, payload));
        }

        long nextCounter() {
            return ++counter;
        }

        /** Receive one voice datagram from the server and decrypt it; null on timeout or bad packet. */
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

        /** Tell the server we are leaving (kind 5 on the control channel). */
        void logout() {
            sendCtrl(new byte[] {5});
        }

        @Override
        public void close() {
            if (stream != null && !ctrl.isClosed()) {
                logout();
            }
            ctrl.close();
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

    static void testSetupInfo() {
        check(SetupInfo.resolveHost("203.0.113.10", "play.example.com").equals("203.0.113.10"), "a configured address wins");
        check(SetupInfo.resolveHost("play.mchost.fun", "1.2.3.4").equals("play.mchost.fun"), "a configured name wins");
        check(SetupInfo.resolveHost("0.0.0.0", "play.example.com").equals("play.example.com"), "the placeholder falls back to the joined name");
        check(SetupInfo.resolveHost("", "mc.host.net").equals("mc.host.net"), "empty falls back to the joined name");
        check(SetupInfo.resolveHost("", "mc.host.net.").equals("mc.host.net"), "a trailing dot is removed");
        check(SetupInfo.resolveHost("", "203.0.113.10").isEmpty(), "a number address is not shown unless configured");
        check(SetupInfo.resolveHost("", "[::1]").isEmpty() && SetupInfo.resolveHost("", "::1").isEmpty(), "IPv6 is not shown unless configured");
        check(SetupInfo.resolveHost(null, null).isEmpty(), "nothing known gives an empty address");
        check(SetupInfo.isNumericAddress("203.0.113.10") && SetupInfo.isNumericAddress("fe80::1"), "numbers are recognised");
        check(!SetupInfo.isNumericAddress("play.example.com") && !SetupInfo.isNumericAddress("1.2.3") && !SetupInfo.isNumericAddress("a.b.c.d")
                && !SetupInfo.isNumericAddress("1.2.3.4.nip.io") && !SetupInfo.isNumericAddress(null), "names are not numbers");
        check(SetupInfo.firstConfigured("play.mchost.fun", "9.9.9.9").equals("play.mchost.fun"), "public-host wins over public-ip");
        check(SetupInfo.firstConfigured("", "9.9.9.9").equals("9.9.9.9"), "the old public-ip key still works");
        check(SetupInfo.firstConfigured("0.0.0.0", "0.0.0.0").equals("0.0.0.0") && SetupInfo.resolveHost(SetupInfo.firstConfigured("", ""), "a.b").equals("a.b"), "both unset falls back");
        check(SetupInfo.resolvePort("auto", 25565) == 25565 && SetupInfo.resolvePort("AUTO", 25565) == 25565, "auto is the server port");
        check(SetupInfo.resolvePort("24455", 25565) == 24455, "a number is used as it is");
        check(SetupInfo.resolvePort("0", 25565) == 25565 && SetupInfo.resolvePort("70000", 25565) == 25565 && SetupInfo.resolvePort("x", 25565) == 25565
                && SetupInfo.resolvePort(null, 25565) == 25565 && SetupInfo.resolvePort("", 25565) == 25565, "nonsense falls back to the server port");
        check(SetupInfo.isWebUrl("https://github.com/exeHorizon423/horizon-Voice_Chat"), "https url is clickable");
        check(SetupInfo.isWebUrl("http://example.com"), "http url is clickable");
        check(!SetupInfo.isWebUrl("javascript:alert(1)"), "javascript is not clickable");
        check(!SetupInfo.isWebUrl("file:///etc/passwd"), "file is not clickable");
        check(!SetupInfo.isWebUrl("https://"), "an empty https address is not clickable");
        check(!SetupInfo.isWebUrl("https://a b"), "an address with a space is not clickable");
        check(!SetupInfo.isWebUrl(null), "null is not clickable");
        check(SetupInfo.urlOrDefault("").equals(SetupInfo.DEFAULT_URL), "empty url gives the project page");
        check(SetupInfo.urlOrDefault(" https://x.y ").equals("https://x.y"), "a set url is trimmed and kept");
    }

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
            // anything that is not a valid hello gets no answer at all
            try (Client c = new Client(s.udpPort())) {
                for (String bad : new String[] {"{bad", "[1,2]", "null", "\"x\"", "{\"t\":\"ping\",\"n\":1}", "{}"}) {
                    c.rawHello(bad);
                    check(c.helloReply(200) == null, "no answer to a bad login datagram: " + bad);
                }
                c.ctrl.send(new DatagramPacket(new byte[40], 40, Client.LOCAL, s.udpPort()));
                check(c.helloReply(200) == null, "no answer to garbage");
            }
            // proto and name validation in hello
            for (String h : new String[] {
                "{\"t\":\"hello\",\"name\":\"Alice\",\"proto\":1}",
                "{\"t\":\"hello\",\"name\":\"Alice\",\"proto\":3}",
                "{\"t\":\"hello\",\"name\":\"Alice\"}",
                "{\"t\":\"hello\",\"name\":5,\"proto\":2}",
                "{\"t\":\"hello\",\"proto\":2}",
                "{\"t\":\"hello\",\"name\":\"" + "x".repeat(33) + "\",\"proto\":2}",
                "{\"t\":\"hello\",\"name\":\"Al\\u0000ice\",\"proto\":2}"}) {
                try (Client c = new Client(s.udpPort())) {
                    c.rawHello(h);
                    Map<String, Object> r = c.helloReply(1000);
                    check(r != null && "error".equals(r.get("t")), "bad hello rejected: " + h);
                    check(s.onlineCount() == 0, "bad hello creates no session");
                }
            }
            // a frame of exactly the maximum size is accepted (17 segments)
            try (Client c = Client.login(s, "Alice", "d")) {
                String pre = "{\"t\":\"ping\",\"n\":7,\"pad\":\"";
                String post = "\"}";
                int pad = Conn.MAX_FRAME - pre.length() - post.length();
                c.send(pre + "a".repeat(pad) + post);
                check(Long.valueOf(7).equals(c.expect("pong").get("n")), "frame of exactly 16 KiB accepted");
            }
            // a frame that claims to be too big, or empty, ends the session with bad_frame
            for (int bad : new int[] {Conn.MAX_FRAME + 1, 0, -5}) {
                try (Client c = Client.login(s, "Alice", "d")) {
                    c.stream.write(frameBytes(bad), Conn.now());
                    check("bad_frame".equals(c.expect("error").get("code")), "frame size " + bad + " gets bad_frame");
                    check(c.closedWithin(3000), "frame size " + bad + " closes the session");
                }
            }
            // invalid json inside the stream
            for (String bad : new String[] {"{bad", "[1,2]", "null", "\"x\""}) {
                try (Client c = Client.login(s, "Alice", "d")) {
                    c.send(bad);
                    check("bad_frame".equals(c.expect("error").get("code")), "invalid json gets bad_frame: " + bad);
                    check(c.closedWithin(3000), "invalid json closes: " + bad);
                }
            }
            // wrong types never kill the connection
            try (Client c = Client.login(s, "Alice", "d")) {
                String[] junk = {
                    "{\"t\":5}", "{\"t\":\"nope\"}", "{\"t\":\"friend_add\",\"name\":5}", "{\"t\":\"friend_add\"}",
                    "{\"t\":\"call_start\",\"name\":null}", "{\"t\":\"friend_accept\",\"name\":\"" + "y".repeat(100) + "\"}",
                    "{\"t\":\"call_end\",\"name\":[1]}", "{\"t\":\"hello\",\"name\":\"Alice\",\"proto\":2}",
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

    /** The reliable stream must deliver everything, in order, over a link that drops packets. */
    static void testStreamLoss() throws Exception {
        Random rnd = new Random(42);
        for (double lossRate : new double[] {0.0, 0.2, 0.5}) {
            List<byte[]> toB = new ArrayList<>();
            List<byte[]> toA = new ArrayList<>();
            ReliableStream[] st = new ReliableStream[2];
            st[0] = new ReliableStream(pt -> toB.add(pt));
            st[1] = new ReliableStream(pt -> toA.add(pt));
            byte[] data = new byte[40_000];
            rnd.nextBytes(data);
            byte[] got = new byte[0];
            long now = 1000;
            st[0].write(Arrays.copyOf(data, 25_000), now);
            st[0].write(Arrays.copyOfRange(data, 25_000, 40_000), now);
            boolean ok = false;
            for (int step = 0; step < 2000 && !ok; step++) {
                now += 50;
                // deliver what is on the wire, shuffled, with losses
                List<byte[]> a = new ArrayList<>(toB);
                toB.clear();
                java.util.Collections.shuffle(a, rnd);
                for (byte[] pt : a) {
                    if (rnd.nextDouble() < lossRate) {
                        continue;
                    }
                    if (pt[0] == 3) {
                        byte[] d = st[1].onSegment(ReliableStream.getLong(pt, 1), pt, 9, pt.length - 9);
                        byte[] n = Arrays.copyOf(got, got.length + d.length);
                        System.arraycopy(d, 0, n, got.length, d.length);
                        got = n;
                    }
                }
                List<byte[]> b = new ArrayList<>(toA);
                toA.clear();
                for (byte[] pt : b) {
                    if (rnd.nextDouble() < lossRate) {
                        continue;
                    }
                    if (pt[0] == 4) {
                        st[0].onAck(ReliableStream.getLong(pt, 1), now);
                    }
                }
                st[0].tick(now);
                st[1].tick(now);
                ok = got.length == data.length && st[0].unacked() == 0;
            }
            check(ok, "stream delivers 40 KB at " + (int) (lossRate * 100) + "% loss");
            check(Arrays.equals(got, data), "stream bytes arrive in order and unchanged at " + (int) (lossRate * 100) + "% loss");
        }
        // a peer that never answers is declared dead
        ReliableStream lonely = new ReliableStream(pt -> { });
        lonely.write(new byte[10], 0);
        boolean alive = true;
        for (long t = 0; t < 20_000; t += 100) {
            alive = lonely.tick(t);
        }
        check(!alive, "a silent peer is given up on");
    }

    /** Run several phones from one thread until the condition holds (they only retransmit while read). */
    static void pump(java.util.function.BooleanSupplier done, Client... cs) throws IOException {
        long end = System.currentTimeMillis() + 15_000;
        while (!done.getAsBoolean() && System.currentTimeMillis() < end) {
            for (Client c : cs) {
                c.read(10);
            }
        }
        if (!done.getAsBoolean()) {
            throw new IllegalStateException("condition not reached under packet loss");
        }
    }

    /** The whole server flow keeps working when a third of the control datagrams are lost. */
    static void testLossyLogin() throws Exception {
        VoiceServer s = server();
        try (Client a = Client.login(s, "Alice", "p"); Client b = Client.login(s, "Bob", "p")) {
            a.loss = 0.3;
            b.loss = 0.3;
            a.send("{\"t\":\"friend_add\",\"name\":\"Bob\"}");
            pump(() -> b.saw("friend_state", m -> list(m, "incoming").contains("Alice")), a, b);
            b.send("{\"t\":\"friend_accept\",\"name\":\"Alice\"}");
            pump(() -> a.saw("friend_state", m -> hasFriend(m, "Bob")) && b.saw("friend_state", m -> hasFriend(m, "Alice")), a, b);
            a.send("{\"t\":\"call_start\",\"name\":\"Bob\"}");
            pump(() -> b.saw("call_incoming", m -> true), a, b);
            b.send("{\"t\":\"call_accept\",\"name\":\"Alice\"}");
            pump(() -> a.saw("call_state", m -> "active".equals(m.get("state")))
                    && b.saw("call_state", m -> "active".equals(m.get("state"))), a, b);
            check(true, "friend and call flow survive 30% control loss");
        } finally {
            s.stop();
        }
    }

    /** A hello that is repeated (the welcome got lost) gets the same welcome, not a second session. */
    static void testHelloRepeat() throws Exception {
        VoiceServer s = server();
        try (Client c = new Client(s.udpPort())) {
            c.hello("Alice", "phone");
            Map<String, Object> w1 = c.helloReply(2000);
            c.hello("Alice", "phone");
            Map<String, Object> w2 = c.helloReply(2000);
            check(w1 != null && w2 != null && w1.get("key").equals(w2.get("key")) && w1.get("session").equals(w2.get("session")),
                    "the same hello gets the same welcome again");
            check(s.onlineCount() == 1, "still one session");
            check(c.nonce.equals(w1.get("nonce")), "welcome echoes the nonce");
        } finally {
            s.stop();
        }
    }

    /** Flooding hello datagrams from one address is cut off. */
    static void testHelloFlood() throws Exception {
        VoiceServer s = server();
        try (Client c = new Client(s.udpPort())) {
            int answered = 0;
            for (int i = 0; i < 100; i++) {
                c.rawHello("{\"t\":\"hello\",\"name\":\"Mallory\",\"proto\":2}");
            }
            while (c.helloReply(300) != null) {
                answered++;
            }
            check(answered <= VoiceServer.MAX_HELLOS_PER_WINDOW + 1 && answered > 0, "hello flood answered only up to the limit: " + answered);
        } finally {
            s.stop();
        }
    }

    static void testHello() throws Exception {
        VoiceServer s = server();
        try {
            try (Client c = new Client(s.udpPort())) {
                c.hello("Mallory", "x");
                Map<String, Object> r = c.helloReply(1000);
                check(r != null && "not_whitelisted".equals(r.get("code")), "unknown name gets not_whitelisted");
                check(s.onlineCount() == 0, "no session for an unknown name");
            }
            try (Client c = Client.login(s, "aLiCe", "phone")) {
                check(c.key.length == 32, "key is 32 bytes");
                check(c.serverUdpPort == s.udpPort(), "welcome carries the real udp port");
                check(s.onlineNames().equals(List.of("Alice")), "name is canonicalised, online: " + s.onlineNames());
                c.expect("friend_state");
                c.send("{\"t\":\"ping\",\"n\":3}");
                check(Long.valueOf(3).equals(c.expect("pong").get("n")), "ping/pong");
                c.logout();
                Thread.sleep(300);
                check(s.onlineCount() == 0, "session removed after logout");
            }
        } finally {
            s.stop();
        }
    }

    static void testNameInUse() throws Exception {
        VoiceServer s = server();
        try {
            Client a1 = Client.login(s, "Alice", "phone-1");
            try (Client other = new Client(s.udpPort())) {
                other.hello("Alice", "phone-2");
                Map<String, Object> r = other.helloReply(1000);
                check(r != null && "name_in_use".equals(r.get("code")), "second device gets name_in_use");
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
        VoiceServer s2 = server(VoiceConfig.of("T", 0).withAllowSecondDevice(true));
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
        VoiceServer s = server(VoiceConfig.of("T", 0).withFriendsFile(f));
        try (Client a = Client.login(s, "Alice", "p"); Client b = Client.login(s, "Bob", "p")) {
            makeFriends(a, "Alice", b, "Bob");
        } finally {
            s.stop();
        }
        check(Files.exists(f), "friends file written");
        VoiceServer s2 = server(VoiceConfig.of("T", 0).withFriendsFile(f));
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


    static Map<String, Object> groupOf(Map<String, Object> state, String name) {
        for (Object o : list(state, "groups")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> g = (Map<String, Object>) o;
            if (name.equals(g.get("name"))) {
                return g;
            }
        }
        return null;
    }

    static List<String> names(Map<String, Object> group, String field, boolean onlyOnline) {
        List<String> out = new ArrayList<>();
        for (Object o : list(group, field)) {
            if (o instanceof Map<?, ?> m) {
                if (!onlyOnline || Boolean.TRUE.equals(m.get("online"))) {
                    out.add((String) m.get("name"));
                }
            } else {
                out.add((String) o);
            }
        }
        return out;
    }

    static void testGroups() throws Exception {
        Path dir = Files.createTempDirectory("hvgroups");
        VoiceConfig cfg = VoiceConfig.of("T", 0).withFriendsFile(dir.resolve("friends.txt"));
        VoiceServer s = server(cfg);
        String id;
        try (Client a = Client.login(s, "Alice", "p"); Client b = Client.login(s, "Bob", "p")) {
            check(list(a.expect("group_state"), "groups").isEmpty(), "no groups at first");
            a.send("{\"t\":\"group_create\",\"name\":\"\",\"members\":[\"Bob\"]}");
            check(Boolean.FALSE.equals(a.expect("group_result").get("ok")), "group needs a name");
            a.send("{\"t\":\"group_create\",\"name\":\"Squad\",\"members\":[\"bob\",\"Nobody\",\"Carol\"]}");
            Map<String, Object> r = a.expect("group_result");
            check(Boolean.TRUE.equals(r.get("ok")) && String.valueOf(r.get("msg")).contains("1 name"), "created, unknown name skipped: " + r);
            id = (String) r.get("id");
            Map<String, Object> g = groupOf(a.expectWhere("group_state", m -> groupOf(m, "Squad") != null), "Squad");
            check(names(g, "members", false).equals(List.of("Alice", "Bob", "Carol")), "members: " + names(g, "members", false));
            check(names(g, "members", true).equals(List.of("Alice", "Bob")), "online flags");
            check("Alice".equals(g.get("owner")), "creator owns it");
            check(groupOf(b.expectWhere("group_state", m -> groupOf(m, "Squad") != null), "Squad") != null, "Bob sees the group without any friendship");

            // Carol was added offline; adding Dave later works for any member
            b.send("{\"t\":\"group_add\",\"id\":\"" + id + "\",\"name\":\"dave\"}");
            check(Boolean.TRUE.equals(b.expect("group_result").get("ok")), "any member can add");
            b.send("{\"t\":\"group_add\",\"id\":\"" + id + "\",\"name\":\"Zed\"}");
            check(Boolean.FALSE.equals(b.expect("group_result").get("ok")), "unknown player cannot be added");
            b.send("{\"t\":\"group_remove\",\"id\":\"" + id + "\",\"name\":\"Dave\"}");
            check(Boolean.FALSE.equals(b.expect("group_result").get("ok")), "only the owner removes people");
            a.send("{\"t\":\"group_remove\",\"id\":\"" + id + "\",\"name\":\"Dave\"}");
            check(Boolean.TRUE.equals(a.expect("group_result").get("ok")), "owner removes Dave");
            b.send("{\"t\":\"group_delete\",\"id\":\"" + id + "\"}");
            check(Boolean.FALSE.equals(b.expect("group_result").get("ok")), "only the owner deletes");
            b.send("{\"t\":\"group_leave\",\"id\":\"nope\"}");
            check(Boolean.FALSE.equals(b.expect("group_result").get("ok")), "unknown group id");
        }
        s.stop();

        // saved to disk and loaded again
        VoiceServer s2 = server(cfg);
        try (Client b = Client.login(s2, "Bob", "p"); Client a = Client.login(s2, "Alice", "p")) {
            Map<String, Object> g = groupOf(b.expectWhere("group_state", m -> groupOf(m, "Squad") != null), "Squad");
            check(g != null && id.equals(g.get("id")), "group survives a restart");
            check(names(g, "members", false).equals(List.of("Alice", "Bob", "Carol")), "members survive: " + names(g, "members", false));
            // Alice (owner) leaves: ownership moves on
            a.send("{\"t\":\"group_leave\",\"id\":\"" + id + "\"}");
            check(Boolean.TRUE.equals(a.expect("group_result").get("ok")), "owner can leave");
            g = groupOf(b.expectWhere("group_state", m -> groupOf(m, "Squad") != null && !names(groupOf(m, "Squad"), "members", false).contains("Alice")), "Squad");
            check("Bob".equals(g.get("owner")), "ownership handed to the next member: " + g.get("owner"));
            b.send("{\"t\":\"group_delete\",\"id\":\"" + id + "\"}");
            check(Boolean.TRUE.equals(b.expect("group_result").get("ok")), "new owner deletes the group");
            b.expectWhere("group_state", m -> list(m, "groups").isEmpty());
        } finally {
            s2.stop();
        }
        VoiceServer s3 = server(cfg);
        try (Client b = Client.login(s3, "Bob", "p")) {
            check(list(b.expect("group_state"), "groups").isEmpty(), "deleted group stays deleted");
        } finally {
            s3.stop();
        }
    }


    static Map<String, Object> dirEntry(Map<String, Object> dir, String name) {
        for (Object o : list(dir, "groups")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> g = (Map<String, Object>) o;
            if (name.equals(g.get("name"))) {
                return g;
            }
        }
        return null;
    }

    static void testGroupPasswords() throws Exception {
        Path dir = Files.createTempDirectory("hvpass");
        VoiceConfig cfg = VoiceConfig.of("T", 0).withFriendsFile(dir.resolve("friends.txt"));
        VoiceServer s = server(cfg);
        String lockedId;
        String openId;
        try (Client a = Client.login(s, "Alice", "p"); Client b = Client.login(s, "Bob", "p")) {
            a.send("{\"t\":\"group_create\",\"name\":\"Secret\",\"password\":\"s3cret pass\",\"members\":[]}");
            lockedId = (String) a.expect("group_result").get("id");
            a.send("{\"t\":\"group_create\",\"name\":\"Open\",\"members\":[]}");
            openId = (String) a.expect("group_result").get("id");

            // everyone can see every group, with the lock flag but never the password
            b.send("{\"t\":\"group_list\"}");
            Map<String, Object> d = b.expect("group_directory");
            check(dirEntry(d, "Secret") != null && Boolean.TRUE.equals(dirEntry(d, "Secret").get("locked")), "locked group is listed as locked");
            check(dirEntry(d, "Open") != null && Boolean.FALSE.equals(dirEntry(d, "Open").get("locked")), "open group is listed as open");
            check(!d.toString().contains("s3cret"), "directory never carries the password");
            check(((Number) dirEntry(d, "Secret").get("count")).intValue() == 1, "member count shown");

            // wrong passwords are refused, and the group stays closed
            b.send("{\"t\":\"group_enter\",\"id\":\"" + lockedId + "\",\"password\":\"nope\"}");
            Map<String, Object> r = b.expect("group_result");
            check(Boolean.FALSE.equals(r.get("ok")) && "Wrong password".equals(r.get("msg")), "wrong password refused: " + r);
            b.send("{\"t\":\"group_enter\",\"id\":\"" + lockedId + "\"}");
            check(Boolean.FALSE.equals(b.expect("group_result").get("ok")), "missing password refused");
            b.send("{\"t\":\"group_join\",\"id\":\"" + lockedId + "\"}");
            check(Boolean.FALSE.equals(b.expect("group_result").get("ok")), "cannot join the voice room without being a member");

            // brute force is slowed down: 5 wrong tries, then even the right password waits
            for (int i = 0; i < 3; i++) {
                b.send("{\"t\":\"group_enter\",\"id\":\"" + lockedId + "\",\"password\":\"x" + i + "\"}");
                b.expect("group_result");
            }
            b.send("{\"t\":\"group_enter\",\"id\":\"" + lockedId + "\",\"password\":\"s3cret pass\"}");
            r = b.expect("group_result");
            check(Boolean.FALSE.equals(r.get("ok")) && String.valueOf(r.get("msg")).startsWith("Too many"), "locked out after 5 wrong tries: " + r);
        }
        try (Client c = Client.login(s, "Carol", "p"); Client a = Client.login(s, "Alice", "p")) {
            // a fresh connection with the right password gets in
            c.send("{\"t\":\"group_enter\",\"id\":\"" + lockedId + "\",\"password\":\"s3cret pass\"}");
            Map<String, Object> r = c.expect("group_result");
            check(Boolean.TRUE.equals(r.get("ok")), "right password gets in: " + r);
            check(groupOf(c.expectWhere("group_state", m -> groupOf(m, "Secret") != null), "Secret") != null, "new member sees the group");
            a.expectWhere("group_state", m -> names(groupOf(m, "Secret"), "members", false).contains("Carol"));
            c.send("{\"t\":\"group_enter\",\"id\":\"" + lockedId + "\"}");
            check(Boolean.TRUE.equals(c.expect("group_result").get("ok")), "members can open it again without the password");

            // an open group needs no password
            c.send("{\"t\":\"group_enter\",\"id\":\"" + openId + "\"}");
            check(Boolean.TRUE.equals(c.expect("group_result").get("ok")), "open group: straight in");

            // only the owner changes the password
            c.send("{\"t\":\"group_set_password\",\"id\":\"" + lockedId + "\",\"password\":\"hack\"}");
            check(Boolean.FALSE.equals(c.expect("group_result").get("ok")), "a member cannot change the password");
            a.send("{\"t\":\"group_set_password\",\"id\":\"" + openId + "\",\"password\":\"later\"}");
            check(Boolean.TRUE.equals(a.expect("group_result").get("ok")), "owner adds a password to an open group");
            a.send("{\"t\":\"group_set_password\",\"id\":\"" + lockedId + "\",\"password\":\"\"}");
            check(Boolean.TRUE.equals(a.expect("group_result").get("ok")), "owner removes a password");
            a.send("{\"t\":\"group_set_password\",\"id\":\"" + lockedId + "\",\"password\":\"" + "x".repeat(40) + "\"}");
            check(Boolean.FALSE.equals(a.expect("group_result").get("ok")), "over-long password refused");
        }
        s.stop();

        // passwords are stored as salted hashes and survive a restart
        String file = Files.readString(dir.resolve("groups.txt"));
        check(!file.contains("later") && !file.contains("s3cret"), "no plain-text password on disk");
        check(file.lines().anyMatch(l -> l.contains("\tOpen\t") && l.matches(".*\t[0-9a-f]{32}:[0-9a-f]{64}$")), "salted hash on disk: " + file);
        VoiceServer s2 = server(cfg);
        try (Client b = Client.login(s2, "Bob", "p")) {
            b.send("{\"t\":\"group_enter\",\"id\":\"" + openId + "\",\"password\":\"wrong\"}");
            check(Boolean.FALSE.equals(b.expect("group_result").get("ok")), "password still required after restart");
            b.send("{\"t\":\"group_enter\",\"id\":\"" + openId + "\",\"password\":\"later\"}");
            check(Boolean.TRUE.equals(b.expect("group_result").get("ok")), "and still accepted after restart");
        } finally {
            s2.stop();
        }
    }

    static void testGroupRoom() throws Exception {
        VoiceServer s = server();
        try (Client a = Client.login(s, "Alice", "p"); Client b = Client.login(s, "Bob", "p");
                Client c = Client.login(s, "Carol", "p"); Client d = Client.login(s, "Dave", "p")) {
            a.send("{\"t\":\"group_create\",\"name\":\"Room\",\"members\":[\"Bob\",\"Carol\"]}");
            String id = (String) a.expect("group_result").get("id");
            while (d.read(150) != null) {
                // drop the login-time messages so the "outsiders are not told" check is meaningful
            }
            for (Client x : new Client[] {a, b, c, d}) {
                x.udpSend(x.nextCounter(), 1, new byte[0]);
            }
            Thread.sleep(200);
            for (Client x : new Client[] {a, b, c, d}) {
                x.drain(100);
            }
            byte[] frame = "opus".getBytes(StandardCharsets.UTF_8);
            byte[] payload = ByteBuffer.allocate(4 + frame.length).putInt(960).put(frame).array();

            // not joined yet: nothing is relayed
            a.udpSend(a.nextCounter(), 0, payload);
            check(b.drain(300) == 0, "no relay before anyone joined");

            a.send("{\"t\":\"group_join\",\"id\":\"" + id + "\"}");
            check(names(a.expect("room_state"), "members", false).equals(List.of("Alice")), "Alice is alone in the room");
            Map<String, Object> ring = b.expect("group_ring");
            // (room_state of Alice carried her slot; checked below once three are in)
            check(id.equals(ring.get("id")) && "Alice".equals(ring.get("from")), "members are told a call started");
            check(d.read(300) == null, "outsiders are not told");
            b.expectWhere("group_state", m -> names(groupOf(m, "Room"), "live", false).equals(List.of("Alice")));

            b.send("{\"t\":\"group_join\",\"id\":\"" + id + "\"}");
            check(names(b.expectWhere("room_state", m -> true), "members", false).size() == 2, "Bob joins");
            c.send("{\"t\":\"group_join\",\"id\":\"" + id + "\"}");
            Map<String, Object> rs3 = c.expectWhere("room_state", m -> list(m, "members").size() == 3);
            a.expectWhere("room_state", m -> list(m, "members").size() == 3);
            Map<String, Long> slotOf = new HashMap<>();
            for (Object o : list(rs3, "slots")) {
                Map<?, ?> m = (Map<?, ?>) o;
                slotOf.put((String) m.get("name"), ((Number) m.get("slot")).longValue());
            }
            check(slotOf.size() == 3 && slotOf.values().stream().distinct().count() == 3, "room_state names every speaker's slot: " + slotOf);

            // everyone hears everyone else, tagged with the speaker's slot (kind 2)
            a.udpSend(a.nextCounter(), 0, payload);
            byte[] gb = b.udpRecv(1500);
            byte[] gc = c.udpRecv(1500);
            check(gb != null && gb[0] == 2 && gb.length == 2 + payload.length, "Bob gets a kind-2 packet");
            check(gc != null && gc[0] == 2 && gb != null && gc[1] == gb[1], "Carol gets the same speaker slot as Bob heard");
            check(Arrays.equals(Arrays.copyOfRange(gb, 2, gb.length), payload), "payload unchanged");
            check(a.drain(200) == 0, "speaker does not hear themself");
            check(d.drain(200) == 0, "outsider hears nothing");
            b.udpSend(b.nextCounter(), 0, payload);
            byte[] ba = a.udpRecv(1500);
            byte[] bc = c.udpRecv(1500);
            check(ba != null && bc != null && ba[1] == bc[1] && ba[1] != gb[1], "Bob has a different slot than Alice");
            check(gb[1] == slotOf.get("Alice") && ba[1] == slotOf.get("Bob"), "packet slots match the names in room_state");

            // busy rules
            d.send("{\"t\":\"group_join\",\"id\":\"" + id + "\"}");
            check(Boolean.FALSE.equals(d.expect("group_result").get("ok")), "outsider cannot join");
            a.send("{\"t\":\"call_start\",\"name\":\"Bob\"}");
            check("busy".equals(a.expect("error").get("code")), "cannot start a 1:1 call from a room");

            // leaving updates everyone; the room ends when the last person leaves
            c.send("{\"t\":\"group_call_leave\"}");
            c.expect("room_left");
            a.expectWhere("room_state", m -> list(m, "members").size() == 2);
            b.udpSend(b.nextCounter(), 0, payload);
            check(c.drain(300) == 0 && a.udpRecv(1500) != null, "leaver stops hearing, others still do");
            b.close();
            a.expectWhere("room_state", m -> list(m, "members").size() == 1);
            a.send("{\"t\":\"group_call_leave\"}");
            a.expect("room_left");
            a.expectWhere("group_state", m -> names(groupOf(m, "Room"), "live", false).isEmpty());
            a.udpSend(a.nextCounter(), 0, payload);
            check(c.drain(300) == 0, "no relay once the room is empty");
        } finally {
            s.stop();
        }
    }

    static void testRingTimeout() throws Exception {
        VoiceServer s = server(VoiceConfig.of("T", 0).withTimeouts(300, 60_000, 10_000));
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
        VoiceServer s = server(VoiceConfig.of("T", 0).withTimeouts(30_000, 700, 400));
        try {
            try (Client c = Client.login(s, "Alice", "p")) {
                check(c.closedWithin(3000), "silent logged-in phone is closed after the idle timeout");
                check(s.onlineCount() == 0, "idle session removed");
            }
            try (Client c = Client.login(s, "Bob", "p")) {
                for (int i = 0; i < 8; i++) {
                    c.send("{\"t\":\"ping\",\"n\":" + i + "}");
                    c.read(250);
                }
                c.send("{\"t\":\"ping\",\"n\":100}");
                check(c.expectWhere("pong", m -> Long.valueOf(100).equals(m.get("n"))) != null, "pings keep the session alive");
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
            byte[] ka = a.udpRecv(500);
            byte[] kb = b.udpRecv(500);
            check(ka != null && ka.length == 1 && ka[0] == 1 && kb != null && kb.length == 1 && kb[0] == 1,
                    "keep-alive is answered with a keep-alive");
            check(a.drain(200) == 0 && b.drain(200) == 0, "keep-alive is answered once and never relayed");

            // round trip: Alice -> server -> Bob
            a.udpSend(a.nextCounter(), 0, payload);
            byte[] got = b.udpRecv(1500);
            byte[] want = new byte[1 + payload.length];
            System.arraycopy(payload, 0, want, 1, payload.length);
            check(got != null && Arrays.equals(got, want), "Bob decrypts exactly what Alice sent");
            check(b.lastRecvCounter == 2, "server counter continues after the keep-alive reply: " + b.lastRecvCounter);
            // and back: Bob -> Alice
            b.udpSend(b.nextCounter(), 0, payload);
            got = a.udpRecv(1500);
            check(got != null && Arrays.equals(got, want), "Alice decrypts what Bob sent");
            a.udpSend(a.nextCounter(), 0, payload);
            b.udpRecv(1500);
            check(b.lastRecvCounter == 3, "server counter increases per receiver: " + b.lastRecvCounter);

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
            wrongVersion[0] = 9;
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
            check(b.udpRecv(500) != null, "keep-alive reply goes to the new address");
            b.drain(100);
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
            a.drain(100);
            b.drain(100);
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
