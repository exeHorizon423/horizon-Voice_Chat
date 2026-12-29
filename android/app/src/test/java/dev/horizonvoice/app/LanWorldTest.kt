package dev.horizonvoice.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.nio.file.Files

/**
 * A world on the local network: the phone that hosts runs the plugin's own relay, and a friend
 * finds it by name. Real sockets on the loopback address, no Android needed.
 */
class LanWorldTest {
    private val loopback = listOf(InetAddress.getByName("127.0.0.1"))

    private fun tempDir(): File = Files.createTempDirectory("hv-world").toFile()

    @Test
    fun host_is_found_by_name_and_accepts_friends() {
        val dir = tempDir()
        LanHost(dir, "Alice", tcp = 0, udp = 0, discoveryPort = 0).use { host ->
            assertTrue("the relay starts", host.start())
            assertTrue(host.tcpPort > 0 && host.udpPort > 0 && host.discoveryBoundPort > 0)

            // The friend types the host's name; case does not matter.
            val found = LanDiscovery.find("aLiCe", 3000, loopback, host.discoveryBoundPort)
            assertNotNull("host answered the query", found)
            assertEquals("Alice", found!!.hostName)
            assertEquals(host.tcpPort, found.tcpPort)
            assertEquals(host.udpPort, found.udpPort)

            // Same call the app's Connect makes: the relay says welcome, to the host itself and to a friend.
            assertNull(ControlClient.check("127.0.0.1", found.tcpPort, "Alice", 3000))
            assertNull(ControlClient.check("127.0.0.1", found.tcpPort, "Bob_01", 3000))
            // A name that is not a valid Minecraft-style name is refused.
            assertNotNull(ControlClient.check("127.0.0.1", found.tcpPort, "bad name!", 3000))
        }
    }

    @Test
    fun wrong_friend_name_is_not_found() {
        LanHost(tempDir(), "Alice", tcp = 0, udp = 0, discoveryPort = 0).use { host ->
            assertTrue(host.start())
            assertNull(LanDiscovery.find("Carol", 1200, loopback, host.discoveryBoundPort))
        }
    }

    @Test
    fun nobody_answering_is_not_found_and_does_not_hang() {
        val t0 = System.currentTimeMillis()
        assertNull(LanDiscovery.find("Alice", 900, loopback, 9)) // nothing listens on port 9
        assertTrue(System.currentTimeMillis() - t0 < 4000)
    }

    @Test
    fun names_that_joined_are_remembered_and_listed() {
        val dir = tempDir()
        LanHost(dir, "Alice", tcp = 0, udp = 0, discoveryPort = 0).use { host ->
            assertTrue(host.start())
            assertNull(ControlClient.check("127.0.0.1", host.tcpPort, "Bob", 3000))
        }
        // A new run of the same world (the phone restarted the app) still knows Bob.
        val dirFile = File(dir, "world_alice_names.txt")
        assertTrue(dirFile.exists())
        val d = LanHost.OpenDirectory(dirFile)
        assertTrue(d.whitelistedNames().contains("Bob"))
        assertEquals("Bob", d.canonicalName("bob")) // matched without regard to case, shown as first written
    }

    @Test
    fun replies_that_are_not_ours_are_ignored() {
        val a = InetAddress.getByName("127.0.0.1")
        assertNull(LanDiscovery.parse("hello", a))
        assertNull(LanDiscovery.parse("HVR1|Alice|x|2", a))
        assertNull(LanDiscovery.parse("HVR1||1|2", a))
        assertNull(LanDiscovery.parse("HVR1|Alice|0|2", a))
        assertEquals("Alice", LanDiscovery.parse("HVR1|Alice|24454|24455", a)!!.hostName)
    }
}
