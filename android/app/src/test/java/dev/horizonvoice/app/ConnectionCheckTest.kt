package dev.horizonvoice.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket

/**
 * The server screen's "Check connection" against real sockets.
 *
 * The first group needs nothing. The second group runs only when HV_E2E_TCP is set: CI starts a real
 * Paper server with the real plugin and passes its voice TCP port in, so this is the same code path
 * the phone runs, against the real thing.
 */
class ConnectionCheckTest {
    @Test
    fun closed_port_is_reported_as_refused() {
        val free = ServerSocket(0).use { it.localPort } // port that was just released: nobody listens
        assertEquals("refused", ControlClient.check("127.0.0.1", free, "Alice", 1500))
    }

    @Test
    fun silent_server_is_not_the_voice_plugin() {
        ServerSocket(0).use { silent ->
            // accepts the connection, never answers (like a Minecraft port that ignores our bytes)
            val t = Thread { try { silent.accept().use { Thread.sleep(3000) } } catch (_: Exception) {} }
            t.isDaemon = true
            t.start()
            assertEquals("not_voice", ControlClient.check("127.0.0.1", silent.localPort, "Alice", 800))
        }
    }

    @Test
    fun a_server_that_speaks_something_else_is_not_the_voice_plugin() {
        ServerSocket(0).use { other ->
            val t = Thread {
                try {
                    other.accept().use { s ->
                        s.getOutputStream().write("HTTP/1.1 400 Bad Request\r\n\r\n".toByteArray())
                        s.getOutputStream().flush()
                        Thread.sleep(500)
                    }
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

    private fun realPort(): Int? = System.getenv("HV_E2E_TCP")?.toIntOrNull()

    @Test
    fun real_plugin_accepts_a_whitelisted_name() {
        val port = realPort(); assumeTrue(port != null)
        assertNull(ControlClient.check("127.0.0.1", port!!, "Alice", 8000))
    }

    @Test
    fun real_plugin_refuses_a_name_that_is_not_whitelisted() {
        val port = realPort(); assumeTrue(port != null)
        assertEquals("not_whitelisted", ControlClient.check("127.0.0.1", port!!, "Mallory", 8000))
    }

    @Test
    fun real_plugin_frames_decode_with_the_apps_own_reader() {
        val port = realPort(); assumeTrue(port != null)
        Socket("127.0.0.1", port!!).use { s ->
            s.soTimeout = 8000
            s.getOutputStream().write(Protocol.encode(Protocol.hello("Bob", "e2e")))
            s.getOutputStream().flush()
            val reader = Protocol.FrameReader()
            val seen = HashSet<String>()
            val buf = ByteArray(4096)
            val end = System.currentTimeMillis() + 8000
            while (System.currentTimeMillis() < end && !(seen.containsAll(listOf("welcome", "friend_state", "group_state")))) {
                val n = s.getInputStream().read(buf)
                if (n < 0) break
                for (m in reader.feed(buf, n)) seen.add(m.optString("t"))
            }
            assertTrue("got $seen", seen.containsAll(listOf("welcome", "friend_state", "group_state")))
        }
    }
}
