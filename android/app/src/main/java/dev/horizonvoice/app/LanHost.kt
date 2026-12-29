package dev.horizonvoice.app

import dev.horizonvoice.core.PlayerDirectory
import dev.horizonvoice.core.VoiceConfig
import dev.horizonvoice.core.VoiceServer
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.logging.Logger

/**
 * A world on the local network has no Minecraft server and so no plugin. This phone plays that
 * part: it runs the very same voice relay the Paper plugin uses (the plugin's pure-Java core is
 * compiled into the app), and answers discovery queries so friends can find it by name.
 *
 * There is no whitelist here: any valid name may join, and the names that have joined are
 * remembered so the Players tab can list them. Groups, friends and passwords live in files next to
 * the app data of this phone, separate from any server's.
 */
class LanHost(private val dir: File, val hostName: String, tcp: Int = 24454, udp: Int = 24455, private val discoveryPort: Int = LanDiscovery.PORT) : AutoCloseable {

    /** Lets every valid name in, and remembers the ones it has seen. */
    class OpenDirectory(private val file: File?) : PlayerDirectory {
        private val known = ConcurrentHashMap<String, String>() // lower case -> as written

        init {
            try {
                file?.takeIf { it.exists() }?.readLines()?.forEach { n -> if (valid(n)) known[n.lowercase()] = n }
            } catch (_: IOException) {
            }
        }

        override fun canonicalName(name: String?): String? {
            val n = name?.trim() ?: return null
            if (!valid(n)) return null
            val had = known.putIfAbsent(n.lowercase(), n)
            if (had != null) return had
            save()
            return n
        }

        override fun whitelistedNames(): Collection<String> = known.values.sortedBy { it.lowercase() }

        override fun isInGame(canonicalName: String?): Boolean = true

        private fun save() {
            val f = file ?: return
            try {
                f.parentFile?.mkdirs()
                f.writeText(known.values.joinToString("\n"))
            } catch (_: IOException) {
            }
        }

        companion object {
            private val NAME = Regex("[A-Za-z0-9_.-]{1,24}")
            fun valid(n: String) = NAME.matches(n)
        }
    }

    private val key = hostName.lowercase().filter { it.isLetterOrDigit() || it == '_' }.ifEmpty { "world" }
    private val directory = OpenDirectory(File(dir, "world_${key}_names.txt"))
    private val wantedTcp = tcp
    private val wantedUdp = udp
    private var server: VoiceServer? = null
    private var responder: LanDiscovery.Responder? = null

    val tcpPort: Int get() = server?.tcpPort() ?: -1
    val udpPort: Int get() = server?.udpPort() ?: -1

    /** The port the discovery answers are sent from; -1 when discovery is not running. */
    val discoveryBoundPort: Int get() = responder?.boundPort() ?: -1

    /** Starts the relay and the discovery answers. Returns false when the relay could not start. */
    fun start(): Boolean {
        dir.mkdirs()
        val friends = File(dir, "world_${key}.txt").toPath()
        // Try the usual ports first, then let the system pick free ones.
        for ((t, u) in listOf(wantedTcp to wantedUdp, 0 to 0)) {
            val cfg = VoiceConfig.of("$hostName's world", t, u).withFriendsFile(friends)
            val s = VoiceServer(cfg, directory, Logger.getLogger("HorizonVoiceWorld"))
            try {
                s.start()
                server = s
                break
            } catch (_: Exception) {
                try { s.stop() } catch (_: Exception) {}
            }
        }
        val s = server ?: return false
        val r = LanDiscovery.Responder(hostName, s.tcpPort(), s.udpPort(), discoveryPort)
        // When the discovery port is taken the world still works for people who know the address.
        if (r.start()) responder = r
        return true
    }

    override fun close() {
        try { responder?.close() } catch (_: Exception) {}
        try { server?.stop() } catch (_: Exception) {}
        responder = null
        server = null
    }
}
