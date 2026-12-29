package dev.horizonvoice.app

import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Executors

class ServerConfig(val host: String, val tcpPort: Int, val udpPort: Int, val userName: String)

/**
 * TCP control connection. Runs on its own threads, reconnects with back-off, and writes everything
 * it learns into [state]. It lives in the foreground service, so it keeps working while the UI is
 * closed.
 */
class ControlClient(
    private val cfg: ServerConfig,
    private val device: String,
    private val state: MutableStateFlow<ClientState>,
    /** Called on the control thread after every successful login. */
    private val onWelcome: (session: Int, keyB64: String, udpPort: Int) -> Unit,
    /** The Google sign-in token to send with the login, or null when not signed in. Called on the control thread. */
    private val idToken: () -> String? = { null },
) {
    @Volatile private var running = false
    @Volatile private var socket: Socket? = null
    private var thread: Thread? = null
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "hv-control-write") }

    fun start() {
        if (running) return
        running = true
        state.value = state.value.copy(link = Link.CONNECTING, error = null)
        thread = Thread({ loop() }, "hv-control").also { it.start() }
    }

    fun stop() {
        running = false
        try { socket?.close() } catch (_: IOException) {}
        thread?.interrupt()
        writer.shutdownNow()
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
        val s = socket ?: return
        try {
            val bytes = Protocol.encode(o)
            writer.execute {
                try {
                    synchronized(s) { s.getOutputStream().write(bytes); s.getOutputStream().flush() }
                } catch (_: IOException) {
                    try { s.close() } catch (_: IOException) {}
                }
            }
        } catch (_: Exception) {
            // rejected execution after stop(), or an oversized frame: nothing useful to do
        }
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
        val s = Socket()
        socket = s
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(cfg.host, cfg.tcpPort), 5000)
        s.soTimeout = 20000
        val input = DataInputStream(s.getInputStream())
        send(Protocol.hello(cfg.userName, device, idToken()))
        var silent = 0
        while (running) {
            val msg = try {
                readFrame(input)
            } catch (_: SocketTimeoutException) {
                silent++
                if (silent >= 3) throw IOException("server silent")
                send(Protocol.msg("ping", "n" to System.currentTimeMillis()))
                continue
            }
            silent = 0
            if (handle(msg)) return true
        }
        return false
    }

    private fun readFrame(input: DataInputStream): JSONObject {
        val n = input.readInt()
        if (n <= 0 || n > Protocol.MAX_FRAME) throw Protocol.ProtocolException("bad frame length")
        val body = ByteArray(n)
        input.readFully(body)
        return JSONObject(String(body, Charsets.UTF_8))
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
                if (code == "account_has_name") {
                    // the message carries the name this Google account already owns
                    state.value = state.value.copy(link = Link.FAILED, error = "account_has_name:" + m.optString("msg", m.optString("message")))
                    return true
                }
                if (code == "not_whitelisted" || code == "name_in_use" || code == "bad_frame" || code == "bad_proto" ||
                    code == "google_required" || code == "bad_token" || code == "name_taken"
                ) {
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
        /**
         * One-shot login test used by the server screen. Returns null on success, else an error code:
         * "refused" (nothing listens on that port), "timeout" (no answer at all), "bad_host",
         * "not_voice" (something answered but it is not the voice plugin) or the server's own code.
         */
        fun check(host: String, port: Int, name: String, timeoutMs: Int = 4000): String? {
            return try {
                Socket().use { s ->
                    s.connect(InetSocketAddress(host, port), timeoutMs)
                    s.soTimeout = timeoutMs
                    s.getOutputStream().write(Protocol.encode(Protocol.hello(name, "check")))
                    s.getOutputStream().flush()
                    val input = DataInputStream(s.getInputStream())
                    val n = input.readInt()
                    if (n <= 0 || n > Protocol.MAX_FRAME) return "not_voice"
                    val body = ByteArray(n)
                    input.readFully(body)
                    val m = JSONObject(String(body, Charsets.UTF_8))
                    when (m.optString("t")) {
                        "welcome" -> null
                        "error" -> m.optString("code", "bad_frame")
                        else -> "not_voice"
                    }
                }
            } catch (e: java.net.ConnectException) {
                "refused"
            } catch (e: java.net.SocketTimeoutException) {
                // A timeout while connecting means the packets are dropped (wrong IP, closed port);
                // a timeout after connecting means something accepted but never spoke our protocol.
                if (e.message?.contains("connect", ignoreCase = true) == true) "timeout" else "not_voice"
            } catch (e: java.net.UnknownHostException) {
                "bad_host"
            } catch (e: java.io.IOException) {
                if (e is java.net.NoRouteToHostException) "timeout" else "not_voice"
            } catch (e: Exception) {
                "not_voice"
            }
        }
    }
}
