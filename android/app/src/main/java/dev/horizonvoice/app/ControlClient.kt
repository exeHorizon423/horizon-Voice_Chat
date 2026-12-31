package dev.horizonvoice.app

import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.Executors

class ServerConfig(val host: String, val udpPort: Int, val userName: String)

/**
 * The control connection: login, friends, calls and groups. It runs on the same UDP port as the
 * voice, on its own socket, over a small reliable stream ([ReliableStream]) with every packet
 * encrypted like the voice. It reconnects with back-off and writes everything it learns into
 * [state]. It lives in the foreground service, so it keeps working while the UI is closed.
 */
class ControlClient(
    private val cfg: ServerConfig,
    private val device: String,
    private val state: MutableStateFlow<ClientState>,
    /** Called on the control thread after every successful login. */
    private val onWelcome: (session: Int, keyB64: String, udpPort: Int) -> Unit,
) {
    @Volatile private var running = false
    /** Set by stop(): the writer thread then sends the logout and closes the socket itself. */
    @Volatile private var stopping = false
    @Volatile private var socket: DatagramSocket? = null
    private var thread: Thread? = null
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "hv-control-write") }
    private val lock = Any()
    private var link: Link0? = null

    /** Everything that belongs to one logged-in connection. */
    private class Link0(val sock: DatagramSocket, val sid: Int, val key: ByteArray) {
        var counter = 0L
        lateinit var stream: ReliableStream
        val reader = Protocol.FrameReader()
        @Volatile var closedByServer = false
        @Volatile var lastRx = 0L
    }

    fun start() {
        if (running) return
        running = true
        state.value = state.value.copy(link = Link.CONNECTING, error = null)
        thread = Thread({ loop() }, "hv-control").also { it.start() }
    }

    fun stop() {
        stopping = true
        running = false
        val l = synchronized(lock) { link }
        val s = socket
        try {
            writer.execute {
                // tell the server we are leaving, so our name is free at once
                if (l != null) try { synchronized(lock) { sendPlain(l, byteArrayOf(ReliableStream.KIND_CLOSE.toByte())) } } catch (_: Exception) {}
                try { s?.close() } catch (_: Exception) {}
            }
        } catch (_: Exception) {
            try { s?.close() } catch (_: Exception) {}
        }
        writer.shutdown()
        thread?.interrupt()
        state.value = ClientState()
    }

    // ---- requests from the UI ----

    fun requestPlayers() = send(Protocol.msg("players"))
    fun friendAdd(name: String) = send(Protocol.msg("friend_add", "name" to name))
    fun friendAccept(name: String) = send(Protocol.msg("friend_accept", "name" to name))
    fun friendRemove(name: String) = send(Protocol.msg("friend_remove", "name" to name))
    fun callStart(name: String) = send(Protocol.msg("call_start", "name" to name))
    fun callAccept(name: String) = send(Protocol.msg("call_accept", "name" to name))
    fun callDecline(name: String) = send(Protocol.msg("call_decline", "name" to name))
    fun callEnd(name: String) = send(Protocol.msg("call_end", "name" to name))

    fun groupCreate(name: String, members: List<String>, password: String = "") =
        send(Protocol.msg("group_create", "name" to name, "members" to org.json.JSONArray(members), "password" to password))
    fun groupList() = send(Protocol.msg("group_list"))
    fun groupEnter(id: String, password: String) = send(Protocol.msg("group_enter", "id" to id, "password" to password))
    fun groupSetPassword(id: String, password: String) = send(Protocol.msg("group_set_password", "id" to id, "password" to password))
    fun groupAdd(id: String, name: String) = send(Protocol.msg("group_add", "id" to id, "name" to name))
    fun groupRemove(id: String, name: String) = send(Protocol.msg("group_remove", "id" to id, "name" to name))
    fun groupLeave(id: String) = send(Protocol.msg("group_leave", "id" to id))
    fun groupDelete(id: String) = send(Protocol.msg("group_delete", "id" to id))
    fun groupJoin(id: String) = send(Protocol.msg("group_join", "id" to id))
    fun groupCallLeave() = send(Protocol.msg("group_call_leave"))

    private fun send(o: JSONObject) {
        val frame = try { Protocol.encode(o) } catch (_: Exception) { return }
        try {
            writer.execute {
                val l = synchronized(lock) { link } ?: return@execute
                try {
                    synchronized(lock) { l.stream.write(frame, now()) }
                } catch (_: Exception) {
                    try { l.sock.close() } catch (_: Exception) {}
                }
            }
        } catch (_: Exception) {
            // rejected execution after stop(): nothing useful to do
        }
    }

    private fun now() = System.nanoTime() / 1_000_000L

    /** Seal one control plaintext (segment, ack, close) and send it. Caller holds [lock]. */
    private fun sendPlain(l: Link0, plaintext: ByteArray) {
        l.counter++
        val d = Wire.seal(l.key, l.sid, l.counter or Long.MIN_VALUE, Wire.DIR_CLIENT_TO_SERVER, plaintext)
        try { l.sock.send(DatagramPacket(d, d.size)) } catch (_: IOException) { /* the loop notices the silence */ }
    }

    // ---- connection loop ----

    private fun loop() {
        var backoff = 1000L
        while (running) {
            var fatal = false
            try {
                fatal = connectOnce()
                backoff = 1000L
            } catch (e: InterruptedException) {
                return
            } catch (_: Exception) {
                // IOException, ProtocolException, anything unexpected: fall through to retry
            }
            if (stopping) return // stop() sends the logout and closes the socket
            synchronized(lock) { link = null }
            try { socket?.close() } catch (_: Exception) {}
            socket = null
            if (!running) return
            if (fatal) { running = false; return }
            val s = state.value
            state.value = s.copy(link = Link.CONNECTING, error = s.error ?: "unreachable", call = null, room = null, ring = null)
            try { Thread.sleep(backoff) } catch (_: InterruptedException) { return }
            backoff = minOf(backoff * 2, 15000L)
        }
    }

    /** Returns true when the server refused us for good (wrong name): do not retry. */
    private fun connectOnce(): Boolean {
        val s = DatagramSocket()
        socket = s
        s.connect(InetSocketAddress(cfg.host, cfg.udpPort))
        val nonce = Wire.nonce()
        val reply = Wire.hello(s, Protocol.hello(cfg.userName, device, nonce), nonce, 6000) { running }
            ?: throw IOException("no answer to hello")
        if (reply.optString("t") == "error") {
            val code = reply.optString("code")
            val fatalCodes = setOf("not_whitelisted", "name_in_use", "bad_frame", "bad_proto", "busy")
            if (code in fatalCodes) {
                state.value = state.value.copy(link = Link.FAILED, error = code)
                return true
            }
            throw IOException("login refused: $code")
        }
        val session = reply.getLong("session").toInt()
        val keyB64 = reply.getString("key")
        val l = Link0(s, session, Base64.getDecoder().decode(keyB64))
        l.lastRx = now()
        l.stream = ReliableStream { pt -> sendPlain(l, pt) }
        synchronized(lock) { link = l }
        state.value = state.value.copy(
            link = Link.CONNECTED, error = null, serverName = reply.optString("server"),
        )
        // The voice engine uses the port the player typed (it may differ from the port the server
        // sees when the host maps ports).
        onWelcome(session, keyB64, cfg.udpPort)
        requestPlayers()

        s.soTimeout = 50
        val buf = ByteArray(2048)
        val pkt = DatagramPacket(buf, buf.size)
        var lastPing = now()
        while (running) {
            try {
                pkt.length = buf.size
                s.receive(pkt)
                onDatagram(l, buf, pkt.length)
            } catch (_: SocketTimeoutException) {
                // fall through to the timers
            } catch (_: PortUnreachableException) {
                throw IOException("server port closed")
            }
            val t = now()
            val alive = synchronized(lock) { l.stream.tick(t) }
            if (!alive) throw IOException("server stopped answering")
            if (l.closedByServer) throw IOException("session closed by the server")
            if (t - l.lastRx > SILENCE_MS) throw IOException("server silent")
            if (t - lastPing >= PING_MS) {
                lastPing = t
                send(Protocol.msg("ping", "n" to System.currentTimeMillis()))
            }
        }
        return false
    }

    private fun onDatagram(l: Link0, d: ByteArray, len: Int) {
        val opened = Wire.open(l.key, l.sid, d, len, Wire.DIR_SERVER_TO_CLIENT) ?: return
        val (counter, pt) = opened
        if (counter >= 0 || pt.isEmpty()) return // control packets carry the channel bit
        l.lastRx = now()
        when (pt[0].toInt()) {
            ReliableStream.KIND_SEGMENT -> {
                if (pt.size <= 9) return
                val bytes = synchronized(lock) { l.stream.onSegment(ByteBuffer.wrap(pt, 1, 8).long, pt, 9, pt.size - 9) }
                if (bytes.isEmpty()) return
                val frames = try { l.reader.feed(bytes) } catch (e: Protocol.ProtocolException) { throw IOException(e) }
                for (m in frames) if (handle(m)) { running = false }
            }
            ReliableStream.KIND_ACK -> if (pt.size == 9) {
                synchronized(lock) { l.stream.onAck(ByteBuffer.wrap(pt, 1, 8).long, now()) }
            }
            ReliableStream.KIND_CLOSE -> l.closedByServer = true
        }
    }

    /** Returns true for a fatal login error. */
    private fun handle(m: JSONObject): Boolean {
        when (m.optString("t")) {
            "welcome" -> {
                state.value = state.value.copy(link = Link.CONNECTED, error = null, serverName = m.optString("server"))
                onWelcome(m.getLong("session").toInt(), m.getString("key"), m.getInt("udp_port"))
                requestPlayers()
            }
            "error" -> {
                val code = m.optString("code")
                if (code == "not_whitelisted" || code == "name_in_use" || code == "bad_frame" || code == "bad_proto") {
                    state.value = state.value.copy(link = Link.FAILED, error = code)
                    return true
                }
                state.value = state.value.copy(
                    friendResult = FriendResult("", false, code, System.nanoTime()),
                    groupResult = GroupResult(false, code, System.nanoTime()),
                )
            }
            "players" -> {
                val list = m.optJSONArray("list")
                val rows = ArrayList<PlayerRow>()
                if (list != null) for (i in 0 until list.length()) {
                    val o = list.optJSONObject(i) ?: continue
                    rows.add(PlayerRow(o.optString("name"), o.optBoolean("online"), o.optBoolean("in_game")))
                }
                state.value = state.value.copy(players = rows)
            }
            "friend_state" -> {
                val fr = ArrayList<Friend>()
                m.optJSONArray("friends")?.let { a ->
                    for (i in 0 until a.length()) a.optJSONObject(i)?.let { fr.add(Friend(it.optString("name"), it.optBoolean("online"))) }
                }
                state.value = state.value.copy(
                    friends = fr,
                    incoming = strings(m.optJSONArray("incoming")),
                    outgoing = strings(m.optJSONArray("outgoing")),
                )
            }
            "friend_result" -> state.value = state.value.copy(
                friendResult = FriendResult(m.optString("name"), m.optBoolean("ok"), m.optString("msg"), System.nanoTime()),
            )
            "call_incoming" -> state.value = state.value.copy(call = CallInfo(m.optString("name"), "ringing_in"), lastCallEnd = null)
            "call_state" -> {
                val peer = m.optString("name")
                when (val st = m.optString("state")) {
                    "ringing" -> state.value = state.value.copy(call = CallInfo(peer, "ringing_out"), lastCallEnd = null)
                    "active" -> state.value = state.value.copy(call = CallInfo(peer, "active"))
                    else -> state.value = state.value.copy(call = null, lastCallEnd = st)
                }
            }
            "group_state" -> {
                val gs = ArrayList<Group>()
                m.optJSONArray("groups")?.let { a ->
                    for (i in 0 until a.length()) {
                        val o = a.optJSONObject(i) ?: continue
                        val ms = ArrayList<GroupMember>()
                        o.optJSONArray("members")?.let { ma ->
                            for (j in 0 until ma.length()) ma.optJSONObject(j)?.let { ms.add(GroupMember(it.optString("name"), it.optBoolean("online"))) }
                        }
                        gs.add(Group(o.optString("id"), o.optString("name"), o.optString("owner"), ms, strings(o.optJSONArray("live")), o.optBoolean("locked")))
                    }
                }
                state.value = state.value.copy(groups = gs)
            }
            "group_result" -> state.value = state.value.copy(
                groupResult = GroupResult(m.optBoolean("ok"), m.optString("msg"), System.nanoTime()),
            )
            "group_ring" -> {
                val s = state.value
                if (s.room == null && s.call == null) {
                    state.value = s.copy(ring = GroupRing(m.optString("id"), m.optString("name"), m.optString("from")))
                }
            }
            "group_directory" -> {
                val list = ArrayList<DirEntry>()
                m.optJSONArray("groups")?.let { a ->
                    for (i in 0 until a.length()) {
                        val o = a.optJSONObject(i) ?: continue
                        list.add(DirEntry(o.optString("id"), o.optString("name"), o.optString("owner"), o.optInt("count"), o.optBoolean("locked"), o.optInt("live")))
                    }
                }
                state.value = state.value.copy(directory = list)
            }
            "room_state" -> {
                val slots = HashMap<String, Int>()
                m.optJSONArray("slots")?.let { a ->
                    for (i in 0 until a.length()) a.optJSONObject(i)?.let { slots[it.optString("name")] = it.optInt("slot") }
                }
                state.value = state.value.copy(
                    room = RoomInfo(m.optString("id"), m.optString("name"), strings(m.optJSONArray("members")), slots),
                    ring = null,
                )
            }
            "room_left" -> state.value = state.value.copy(room = null)
            // "pong" and unknown types are ignored on purpose
        }
        return false
    }

    private fun strings(a: org.json.JSONArray?): List<String> {
        val out = ArrayList<String>()
        if (a != null) for (i in 0 until a.length()) out.add(a.optString(i))
        return out
    }

    companion object {
        const val PING_MS = 8000L
        const val SILENCE_MS = 25000L

        /**
         * One-shot login test used by the server screen. Returns null on success, else an error code:
         * "refused" (the host answered that nothing listens on that UDP port), "timeout" (no answer at
         * all), "bad_host", "not_voice" (something answered but it is not the voice plugin) or the
         * server's own code. A successful test logs out again so the name is free at once.
         */
        fun check(host: String, port: Int, name: String, timeoutMs: Int = 4000): String? {
            return try {
                val addr = InetSocketAddress(host, port)
                if (addr.isUnresolved) return "bad_host"
                DatagramSocket().use { s ->
                    s.connect(addr)
                    val nonce = Wire.nonce()
                    val m = try {
                        Wire.hello(s, Protocol.hello(name, "check", nonce), nonce, timeoutMs.toLong()) { true }
                    } catch (e: Wire.NotVoice) {
                        return "not_voice"
                    } ?: return "timeout"
                    when (m.optString("t")) {
                        "welcome" -> {
                            // leave again, otherwise the real login (another "device") gets name_in_use
                            val key = Base64.getDecoder().decode(m.getString("key"))
                            val d = Wire.seal(key, m.getLong("session").toInt(), 1L or Long.MIN_VALUE,
                                Wire.DIR_CLIENT_TO_SERVER, byteArrayOf(ReliableStream.KIND_CLOSE.toByte()))
                            try { s.send(DatagramPacket(d, d.size)) } catch (_: IOException) {}
                            null
                        }
                        "error" -> m.optString("code", "bad_frame")
                        else -> "not_voice"
                    }
                }
            } catch (e: PortUnreachableException) {
                "refused"
            } catch (e: java.net.UnknownHostException) {
                "bad_host"
            } catch (e: Exception) {
                "timeout"
            }
        }
    }
}

/** Packet format helpers shared by the control client and its tests. */
object Wire {
    const val DIR_CLIENT_TO_SERVER = 0
    const val DIR_SERVER_TO_CLIENT = 1
    const val HELLO = 2

    class NotVoice : Exception()

    fun nonce(): String {
        val b = ByteArray(8)
        SecureRandom().nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }

    private fun nonceBytes(dir: Int, counter: Long): ByteArray =
        ByteBuffer.allocate(12).putInt(dir).putLong(counter).array()

    /** header(13) + ChaCha20-Poly1305 ciphertext, exactly as the server and the Rust engine build it. */
    fun seal(key: ByteArray, session: Int, counter: Long, dir: Int, plaintext: ByteArray): ByteArray {
        val header = ByteBuffer.allocate(13).put(1).putInt(session).putLong(counter).array()
        val ct = ChaChaPoly.seal(key, nonceBytes(dir, counter), header, plaintext)
        return header + ct
    }

    /** Returns (counter, plaintext), or null when this is not a valid packet for the session. */
    fun open(key: ByteArray, session: Int, d: ByteArray, len: Int, dir: Int): Pair<Long, ByteArray>? {
        if (len < 13 + ChaChaPoly.TAG_LEN || d[0].toInt() != 1) return null
        val bb = ByteBuffer.wrap(d, 1, 12)
        if (bb.int != session) return null
        val counter = bb.long
        val pt = ChaChaPoly.open(key, nonceBytes(dir, counter), d, 0, 13, d, 13, len - 13) ?: return null
        return counter to pt
    }

    /**
     * Send the plaintext hello (2 + JSON) on a connected socket, repeat it every second, and return
     * the server's answer with the same nonce. Null when nothing answered within [totalMs] or
     * [alive] turned false. Throws [NotVoice] when something answers in our format but not with JSON.
     */
    fun hello(s: DatagramSocket, hello: JSONObject, nonce: String, totalMs: Long, alive: () -> Boolean): JSONObject? {
        val json = hello.toString().toByteArray(Charsets.UTF_8)
        val out = ByteArray(1 + json.size)
        out[0] = HELLO.toByte()
        System.arraycopy(json, 0, out, 1, json.size)
        val end = System.currentTimeMillis() + totalMs
        val buf = ByteArray(2048)
        val pkt = DatagramPacket(buf, buf.size)
        var nextSend = 0L
        while (alive() && System.currentTimeMillis() < end) {
            val t = System.currentTimeMillis()
            if (t >= nextSend) {
                s.send(DatagramPacket(out, out.size))
                nextSend = t + 1000
            }
            s.soTimeout = 100
            try {
                pkt.length = buf.size
                s.receive(pkt)
            } catch (_: SocketTimeoutException) {
                continue
            }
            if (pkt.length < 2 || buf[0].toInt() != HELLO) continue
            val m = try {
                JSONObject(String(buf, 1, pkt.length - 1, Charsets.UTF_8))
            } catch (_: Exception) {
                throw NotVoice()
            }
            if (m.optString("nonce") == nonce) return m
        }
        return null
    }
}
