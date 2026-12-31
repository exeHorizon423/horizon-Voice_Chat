package dev.horizonvoice.app

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket

/**
 * The server screen's "Check connection" and the control client against real sockets.
 *
 * The first group needs nothing. The second group runs only when HV_E2E_PORT is set: CI starts a
 * real Paper server with the real plugin and passes its voice port in, so this is the same code
 * path the phone runs, against the real thing.
 */
class ConnectionCheckTest {
    @Test
    fun closed_port_is_reported_as_refused() {
        val free = DatagramSocket(0).use { it.localPort } // port that was just released: nobody listens
        assertEquals("refused", ControlClient.check("127.0.0.1", free, "Alice", 1500))
    }

    @Test
    fun silent_server_is_a_timeout() {
        DatagramSocket(0).use { silent ->
            assertEquals("timeout", ControlClient.check("127.0.0.1", silent.localPort, "Alice", 800))
        }
    }

    @Test
    fun a_server_that_answers_in_our_format_but_not_with_json_is_not_the_voice_plugin() {
        DatagramSocket(0).use { other ->
            val t = Thread {
                try {
                    val buf = ByteArray(1024)
                    val p = DatagramPacket(buf, buf.size)
                    other.receive(p)
                    val junk = byteArrayOf(2) + "not json".toByteArray()
                    other.send(DatagramPacket(junk, junk.size, p.socketAddress))
                } catch (_: Exception) {}
            }
            t.isDaemon = true
            t.start()
            assertEquals("not_voice", ControlClient.check("127.0.0.1", other.localPort, "Alice", 1500))
        }
    }

    @Test
    fun nonsense_host_is_reported() {
        assertEquals("bad_host", ControlClient.check("no such host.invalid", 1234, "Alice", 1500))
    }

    private fun realPort(): Int? = System.getenv("HV_E2E_PORT")?.toIntOrNull()

    @Test
    fun real_plugin_accepts_a_whitelisted_name() {
        val port = realPort(); assumeTrue(port != null)
        assertNull(ControlClient.check("127.0.0.1", port!!, "Alice", 8000))
        // the check logs out again: a real login right after is not blocked
        assertNull(ControlClient.check("127.0.0.1", port, "Alice", 8000))
    }

    @Test
    fun real_plugin_refuses_a_name_that_is_not_whitelisted() {
        val port = realPort(); assumeTrue(port != null)
        assertEquals("not_whitelisted", ControlClient.check("127.0.0.1", port!!, "Mallory", 8000))
    }

    private var dump: () -> String = { "" }

    private fun waitFor(what: String, ms: Long = 10_000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) {
            if (cond()) return
            Thread.sleep(50)
        }
        throw AssertionError("timed out waiting for $what; " + dump())
    }

    /** The app's own control client: login, player list, friends, a call, over the real plugin. */
    @Test
    fun real_plugin_control_client_runs_friends_and_a_call() {
        val port = realPort(); assumeTrue(port != null)
        val sa = MutableStateFlow(ClientState())
        val sb = MutableStateFlow(ClientState())
        val welcomed = java.util.concurrent.atomic.AtomicInteger()
        val a = ControlClient(ServerConfig("127.0.0.1", port!!, "Alice"), "e2e-a", sa) { _, _, p -> welcomed.incrementAndGet(); assertEquals(port, p) }
        val b = ControlClient(ServerConfig("127.0.0.1", port, "Bob"), "e2e-b", sb) { _, _, _ -> welcomed.incrementAndGet() }
        dump = {
            "A: link=${sa.value.link} err=${sa.value.error} players=${sa.value.players.size} friends=${sa.value.friends} " +
                "incoming=${sa.value.incoming} call=${sa.value.call}; " +
                "B: link=${sb.value.link} err=${sb.value.error} incoming=${sb.value.incoming} friends=${sb.value.friends} call=${sb.value.call}"
        }
        try {
            a.start(); b.start()
            waitFor("both logged in") { sa.value.link == Link.CONNECTED && sb.value.link == Link.CONNECTED }
            assertEquals("CI Paper", sa.value.serverName)
            waitFor("the player list") { sa.value.players.any { it.name == "Bob" } }
            // the same server may already know them as friends (an earlier test in this run): start clean
            Thread.sleep(800)
            a.friendRemove("Bob")
            Thread.sleep(800)
            waitFor("clean start") { sa.value.friends.none { it.name == "Bob" } && sb.value.friends.none { it.name == "Alice" } }
            a.friendAdd("Bob")
            waitFor("Bob sees the request") { sb.value.incoming.contains("Alice") }
            b.friendAccept("Alice")
            waitFor("friends on both sides") {
                sa.value.friends.any { it.name == "Bob" } && sb.value.friends.any { it.name == "Alice" }
            }
            a.callStart("Bob")
            waitFor("Bob is called") { sb.value.call?.state == "ringing_in" }
            b.callAccept("Alice")
            waitFor("call active") { sa.value.call?.state == "active" && sb.value.call?.state == "active" }
            a.callEnd("Bob")
            waitFor("call ended") { sa.value.call == null && sb.value.call == null }
            a.friendRemove("Bob")
            waitFor("friend removed") { sa.value.friends.none { it.name == "Bob" } }
            assertEquals("number of logins (reconnects would raise it)", 2, welcomed.get())
        } finally {
            a.stop(); b.stop()
            Thread.sleep(500) // the logouts reach the server
        }
    }
}
