package dev.horizonvoice.app

import android.content.Context

class Prefs(context: Context) {
    private val p = context.applicationContext.getSharedPreferences("horizon_voice", Context.MODE_PRIVATE)

    var languageChosen: Boolean
        get() = p.getBoolean("lang_chosen", false)
        set(v) = p.edit().putBoolean("lang_chosen", v).apply()

    var permissionsDone: Boolean
        get() = p.getBoolean("perms_done", false)
        set(v) = p.edit().putBoolean("perms_done", v).apply()

    var introSeen: Boolean
        get() = p.getBoolean("intro_seen", false)
        set(v) = p.edit().putBoolean("intro_seen", v).apply()

    var host: String
        get() = p.getString("host", "") ?: ""
        set(v) = p.edit().putString("host", v).apply()

    var tcpPort: Int
        get() = p.getInt("tcp", 24454)
        set(v) = p.edit().putInt("tcp", v).apply()

    var udpPort: Int
        get() = p.getInt("udp", 24455)
        set(v) = p.edit().putInt("udp", v).apply()

    var userName: String
        get() = p.getString("user", "") ?: ""
        set(v) = p.edit().putString("user", v).apply()

    /** What this listener chose per player: mute and volume (1.0 = normal), keyed by lower-case name. */
    var playerPrefsJson: String
        get() = p.getString("player_prefs", "{}") ?: "{}"
        set(v) = p.edit().putString("player_prefs", v).apply()

    /** BCP-47 tag of the language picked on the first screen, for text shown outside the activity. */
    var languageTag: String
        get() = p.getString("language_tag", "") ?: ""
        set(v) = p.edit().putString("language_tag", v).apply()

    /** Where the floating microphone icon was left (screen pixels); -1 = not moved yet. */
    /** Voice volume boost, 1.0 to 3.0. */
    var voiceGain: Float
        get() = p.getFloat("voice_gain", 1f).coerceIn(1f, 3f)
        set(v) = p.edit().putFloat("voice_gain", v).apply()

    var overlayX: Int
        get() = p.getInt("overlay_x", -1)
        set(v) = p.edit().putInt("overlay_x", v).apply()

    var overlayY: Int
        get() = p.getInt("overlay_y", -1)
        set(v) = p.edit().putInt("overlay_y", v).apply()

    /** Custom floating icon (a small PNG in app storage); empty = the default microphone. */
    var iconPath: String
        get() = p.getString("icon_path", "") ?: ""
        set(v) = p.edit().putString("icon_path", v).apply()

    /** "server" (a Minecraft server with the plugin), "world" (a world on this Wi-Fi) or "" (not chosen yet). */
    var mode: String
        get() = p.getString("mode", "") ?: ""
        set(v) = p.edit().putString("mode", v).apply()

    /** In world mode: "host" (this phone runs the room) or "join" (a friend's phone does). */
    var worldRole: String
        get() = p.getString("world_role", "") ?: ""
        set(v) = p.edit().putString("world_role", v).apply()

    /** In world mode when joining: the host friend's name. */
    var worldFriend: String
        get() = p.getString("world_friend", "") ?: ""
        set(v) = p.edit().putString("world_friend", v).apply()

    /** Phones that were set up before worlds existed have a server address and no mode: that is "server". */
    val effectiveMode: String get() = if (mode.isNotEmpty()) mode else if (host.isNotBlank()) "server" else ""

    val hasServer: Boolean
        get() = userName.isNotBlank() && when (effectiveMode) {
            "server" -> host.isNotBlank()
            "world" -> worldRole == "host" || (worldRole == "join" && worldFriend.isNotBlank())
            else -> false
        }

    fun config(): ServerConfig = when (effectiveMode) {
        "world" -> ServerConfig("", tcpPort, udpPort, userName.trim(), world = worldRole, friend = worldFriend.trim())
        else -> ServerConfig(host.trim(), tcpPort, udpPort, userName.trim())
    }

    /** Forget the chosen server or world so the mode screen shows again. */
    fun resetTarget() {
        mode = ""
        host = ""
        worldRole = ""
    }
}
