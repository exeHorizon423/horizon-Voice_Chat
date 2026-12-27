package dev.horizonvoice.app

import kotlinx.coroutines.flow.MutableStateFlow

data class PlayerRow(val name: String, val online: Boolean, val inGame: Boolean)
data class Friend(val name: String, val online: Boolean)
data class CallInfo(val peer: String, val state: String) // state: ringing_out, ringing_in, active
data class FriendResult(val name: String, val ok: Boolean, val code: String, val nonce: Long)

data class GroupMember(val name: String, val online: Boolean)
data class Group(val id: String, val name: String, val owner: String, val members: List<GroupMember>, val live: List<String>)
/** The group voice room this phone is in right now. [members] includes this phone's own player. */
data class RoomInfo(val id: String, val name: String, val members: List<String>)
data class GroupRing(val id: String, val name: String, val from: String)
data class GroupResult(val ok: Boolean, val msg: String, val nonce: Long)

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
    val groups: List<Group> = emptyList(),
    val room: RoomInfo? = null,
    /** A group call somebody started that this phone has not joined yet. */
    val ring: GroupRing? = null,
    val groupResult: GroupResult? = null,
    /** How the last call ended: "ended" or "declined"; cleared when a new call starts. */
    val lastCallEnd: String? = null,
)

/** What the background service is really doing, shown on the Home tab as proof. */
data class Diag(
    val serviceRunning: Boolean = false,
    val wakeLock: Boolean = false,
    val wifiLock: Boolean = false,
    val overlayShown: Boolean = false,
    val error: String? = null,
)

/** [udpOk]: the server answered over UDP in the last 12 s, so voice packets can travel both ways. */
data class VoiceStats(val loss: Double = 0.0, val speaking: Boolean = false, val peerSpeaking: Boolean = false, val udpOk: Boolean = false)

/** Process-wide state shared by the service (writer) and the UI (reader). */
object VoiceHub {
    val state = MutableStateFlow(ClientState())
    val muted = MutableStateFlow(false)
    val speaker = MutableStateFlow(false)
    val stats = MutableStateFlow(VoiceStats())
    val callSeconds = MutableStateFlow(0)
    val diag = MutableStateFlow(Diag())

    /** Set by the floating icon to make the app open on a tab (0 Home, 1 Players, 2 Friends, 3 Groups). */
    val openTab = MutableStateFlow<Int?>(null)

    @Volatile
    var client: ControlClient? = null

    @Volatile
    var core: Long = 0L

    fun dismissRing() {
        state.value = state.value.copy(ring = null)
    }

    fun setMuted(m: Boolean) {
        muted.value = m
        val h = core
        if (h != 0L) NativeCore.nativeSetMuted(h, m)
    }
}
