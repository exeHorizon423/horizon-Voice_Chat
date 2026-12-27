package dev.horizonvoice.app

import kotlinx.coroutines.flow.MutableStateFlow

data class PlayerRow(val name: String, val online: Boolean, val inGame: Boolean)
data class Friend(val name: String, val online: Boolean)
data class CallInfo(val peer: String, val state: String) // state: ringing_out, ringing_in, active
data class FriendResult(val name: String, val ok: Boolean, val code: String, val nonce: Long)

enum class Link { IDLE, CONNECTING, CONNECTED, FAILED }

data class ClientState(
    val link: Link = Link.IDLE,
    /** Last error code from the server or "unreachable". */
    val error: String? = null,
    val serverName: String = "",
    val players: List<PlayerRow> = emptyList(),
    val friends: List<Friend> = emptyList(),
    val incoming: List<String> = emptyList(),
    val outgoing: List<String> = emptyList(),
    val friendResult: FriendResult? = null,
    val call: CallInfo? = null,
    /** How the last call ended: "ended" or "declined"; cleared when a new call starts. */
    val lastCallEnd: String? = null,
)

data class VoiceStats(val loss: Double = 0.0, val speaking: Boolean = false, val peerSpeaking: Boolean = false)

/** Process-wide state shared by the service (writer) and the UI (reader). */
object VoiceHub {
    val state = MutableStateFlow(ClientState())
    val muted = MutableStateFlow(false)
    val speaker = MutableStateFlow(false)
    val stats = MutableStateFlow(VoiceStats())
    val callSeconds = MutableStateFlow(0)

    @Volatile
    var client: ControlClient? = null

    @Volatile
    var core: Long = 0L

    fun setMuted(m: Boolean) {
        muted.value = m
        val h = core
        if (h != 0L) NativeCore.nativeSetMuted(h, m)
    }
}
