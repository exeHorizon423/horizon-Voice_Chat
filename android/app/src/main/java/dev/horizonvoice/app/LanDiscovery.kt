package dev.horizonvoice.app

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException

/**
 * How a friend finds the phone that hosts a world on the same Wi-Fi.
 *
 * The joining phone sends a tiny UDP broadcast ("HVQ1"). Every hosting phone answers the sender
 * with "HVR1|<host name>|<tcp port>|<udp port>". The joiner keeps the answer whose host name is the
 * name the user typed, so nobody has to type an IP address.
 */
object LanDiscovery {
    const val PORT = 24456
    private const val QUERY = "HVQ1"
    private const val REPLY = "HVR1"

    data class Found(val hostName: String, val address: InetAddress, val tcpPort: Int, val udpPort: Int)

    /** Every broadcast address of every network this phone is on, plus the generic one. */
    fun broadcastTargets(): List<InetAddress> {
        val out = LinkedHashSet<InetAddress>()
        try {
            val ifs = NetworkInterface.getNetworkInterfaces()
            while (ifs != null && ifs.hasMoreElements()) {
                val nif = ifs.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                for (ia in nif.interfaceAddresses) ia.broadcast?.let { out.add(it) }
            }
        } catch (_: Exception) {
            // fall through to the generic address
        }
        try { out.add(InetAddress.getByName("255.255.255.255")) } catch (_: Exception) {}
        return out.toList()
    }

    /** Answers discovery queries until [close] is called. */
    class Responder(private val hostName: String, private val tcpPort: Int, private val udpPort: Int, private val port: Int = PORT) : AutoCloseable {
        private var socket: DatagramSocket? = null

        /** True when the discovery port could be opened. */
        fun start(): Boolean {
            return try {
                val s = DatagramSocket(null)
                s.reuseAddress = true
                s.broadcast = true
                s.bind(InetSocketAddress(port))
                socket = s
                val t = Thread({ loop(s) }, "hv-lan-discovery")
                t.isDaemon = true
                t.start()
                true
            } catch (_: Exception) {
                false
            }
        }

        /** The port in use (useful when 0 was asked for, in tests). */
        fun boundPort(): Int = socket?.localPort ?: -1

        private fun loop(s: DatagramSocket) {
            val buf = ByteArray(64)
            val reply = "$REPLY|$hostName|$tcpPort|$udpPort".toByteArray(Charsets.UTF_8)
            while (!s.isClosed) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    s.receive(p)
                    val text = String(p.data, p.offset, p.length, Charsets.UTF_8)
                    if (text == QUERY) s.send(DatagramPacket(reply, reply.size, p.address, p.port))
                } catch (_: Exception) {
                    if (s.isClosed) return
                }
            }
        }

        override fun close() {
            try { socket?.close() } catch (_: Exception) {}
        }
    }

    /**
     * Ask the network for the host called [friend] (case does not matter). Returns null when no such
     * host answered within [timeoutMs]. [targets] and [port] are parameters so tests can aim at
     * the loopback address.
     */
    fun find(
        friend: String,
        timeoutMs: Int = 4000,
        targets: List<InetAddress> = broadcastTargets(),
        port: Int = PORT,
    ): Found? {
        val want = friend.trim()
        if (want.isEmpty()) return null
        val deadline = System.currentTimeMillis() + timeoutMs
        DatagramSocket(null).use { s ->
            s.broadcast = true
            s.bind(InetSocketAddress(0))
            val query = QUERY.toByteArray(Charsets.UTF_8)
            var nextSend = 0L
            val buf = ByteArray(128)
            while (true) {
                val now = System.currentTimeMillis()
                if (now >= deadline) return null
                if (now >= nextSend) {
                    for (t in targets) {
                        try { s.send(DatagramPacket(query, query.size, t, port)) } catch (_: Exception) {}
                    }
                    nextSend = now + 500
                }
                s.soTimeout = (minOf(nextSend, deadline) - System.currentTimeMillis()).toInt().coerceAtLeast(20)
                try {
                    val p = DatagramPacket(buf, buf.size)
                    s.receive(p)
                    parse(String(p.data, p.offset, p.length, Charsets.UTF_8), p.address)?.let {
                        if (it.hostName.equals(want, ignoreCase = true)) return it
                    }
                } catch (_: SocketTimeoutException) {
                    // send the query again
                }
            }
        }
    }

    internal fun parse(text: String, from: InetAddress): Found? {
        val parts = text.split('|')
        if (parts.size != 4 || parts[0] != REPLY) return null
        val tcp = parts[2].toIntOrNull() ?: return null
        val udp = parts[3].toIntOrNull() ?: return null
        if (tcp !in 1..65535 || udp !in 1..65535 || parts[1].isEmpty()) return null
        return Found(parts[1], from, tcp, udp)
    }
}
