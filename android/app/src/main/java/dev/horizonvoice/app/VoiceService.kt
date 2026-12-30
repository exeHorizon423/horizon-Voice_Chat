package dev.horizonvoice.app

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Foreground service (type microphone). Owns the control connection, the Rust core, the audio
 * threads, the wake lock and the Wi-Fi lock. Opening the game or closing the UI does not stop it.
 * It must be started from the Connect button while the app is visible (Android 14 rule).
 */
class VoiceService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var overlay: MicOverlay? = null
    private lateinit var audioManager: AudioManager

    private val audioRunning = AtomicBoolean(false)
    private val deviceGeneration = AtomicInteger(0)
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null
    private var previousMode = AudioManager.MODE_NORMAL
    private var inCall = false
    private var host = ""
    private var starting = false
    private var lanHost: LanHost? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) { deviceGeneration.incrementAndGet() }
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) { deviceGeneration.incrementAndGet() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /** Swiping the app away from recent apps must not stop the voice. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        // Intentionally empty: the service keeps running and keeps its notification.
        super.onTaskRemoved(rootIntent)
    }

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startVoice(
                ServerConfig(
                    host = intent.getStringExtra(EXTRA_HOST).orEmpty(),
                    tcpPort = intent.getIntExtra(EXTRA_TCP, 24454),
                    udpPort = intent.getIntExtra(EXTRA_UDP, 24455),
                    userName = intent.getStringExtra(EXTRA_NAME).orEmpty(),
                    world = intent.getStringExtra(EXTRA_WORLD).orEmpty(),
                    friend = intent.getStringExtra(EXTRA_FRIEND).orEmpty(),
                ),
            )
            ACTION_STOP -> { stopSelf() }
            ACTION_MUTE -> { VoiceHub.setMuted(!VoiceHub.muted.value); refreshNotification() }
            ACTION_HANGUP -> {
                val st = VoiceHub.state.value
                if (st.room != null) VoiceHub.client?.groupCallLeave() else st.call?.let { VoiceHub.client?.callEnd(it.peer) }
            }
            else -> {
                // The system restarted us after killing the process: reconnect with the saved server.
                val p = Prefs(this)
                if (VoiceHub.client == null) {
                    if (p.hasServer) startVoice(p.config()) else stopSelf()
                }
            }
        }
        return START_STICKY
    }

    private fun startVoice(cfg: ServerConfig) {
        // startForeground first: Android gives only a few seconds after startForegroundService.
        try {
            startInForeground(buildNotification())
        } catch (e: Throwable) {
            // Say why instead of dying silently (missing microphone permission, Android refusing...).
            VoiceHub.diag.value = Diag(error = e.javaClass.simpleName + ": " + (e.message ?: ""))
            VoiceHub.state.value = ClientState(link = Link.FAILED, error = "service_failed")
            stopSelf()
            return
        }
        VoiceHub.diag.value = VoiceHub.diag.value.copy(serviceRunning = true, error = null)
        if (VoiceHub.client != null || starting) return // already running
        starting = true

        acquireLocks()
        VoiceHub.diag.value = VoiceHub.diag.value.copy(
            wakeLock = wakeLock?.isHeld == true,
            wifiLock = wifiLock?.isHeld == true,
        )
        if (cfg.world.isEmpty()) {
            beginClient(cfg)
            return
        }
        // A world on this Wi-Fi: either this phone runs the room, or it looks for the friend's phone.
        VoiceHub.state.value = ClientState(link = Link.CONNECTING)
        scope.launch {
            val resolved = withContext(Dispatchers.IO) { resolveWorld(cfg) }
            if (resolved == null) {
                starting = false
                stopSelf()
            } else {
                Handler(Looper.getMainLooper()).post { if (scope.isActive) beginClient(resolved) }
            }
        }
    }

    /** Starts the room (host) or finds it (join). On failure the reason is put on [VoiceHub.state]. */
    private fun resolveWorld(cfg: ServerConfig): ServerConfig? {
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        try {
            multicastLock = wm.createMulticastLock("horizonvoice:lan").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Throwable) {
            // discovery may still work without it
        }
        if (cfg.world == "host") {
            val h = LanHost(java.io.File(filesDir, "world"), cfg.userName.trim())
            if (!h.start()) {
                h.close()
                VoiceHub.state.value = ClientState(link = Link.FAILED, error = "world_host_failed")
                return null
            }
            lanHost = h
            return ServerConfig("127.0.0.1", h.tcpPort, h.udpPort, cfg.userName)
        }
        val found = LanDiscovery.find(cfg.friend)
        if (found == null) {
            VoiceHub.state.value = ClientState(link = Link.FAILED, error = "world_not_found")
            return null
        }
        return ServerConfig(found.address.hostAddress.orEmpty(), found.tcpPort, found.udpPort, cfg.userName)
    }

    private fun beginClient(cfg: ServerConfig) {
        host = cfg.host
        VoiceHub.masterGain = Prefs(this).voiceGain
        if (!NativeCore.loaded) {
            VoiceHub.state.value = ClientState(link = Link.FAILED, error = "native_missing")
            stopSelf()
            return
        }
        val core = NativeCore.nativeCreate()
        if (core == 0L) {
            VoiceHub.state.value = ClientState(link = Link.FAILED, error = "native_missing")
            stopSelf()
            return
        }
        VoiceHub.core = core
        VoiceHub.setMuted(VoiceHub.muted.value)
        val client = ControlClient(cfg, Build.MODEL ?: "android", VoiceHub.state) { session, key, udp ->
            // After every (re)login the server hands out a fresh session and key.
            NativeCore.nativeStart(core, host, udp, session, key)
        }
        VoiceHub.client = client
        client.start()
        overlay = MicOverlay(this).also { it.show() }

        scope.launch { watchCalls() }
        scope.launch { pollStats() }
        audioManager.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
    }

    private suspend fun watchCalls() {
        VoiceHub.loadPlayerPrefs(Prefs(this))
        VoiceHub.state.collect { st ->
            VoiceHub.applySpeakers()
            val active = st.call?.state == "active" || st.room != null
            if (active != inCall) {
                inCall = active
                NativeCore.nativeSetInCall(VoiceHub.core, active)
                if (active) startAudio() else stopAudio()
                VoiceHub.callSeconds.value = 0
                refreshNotification()
            }
        }
    }

    private suspend fun pollStats() {
        var tick = 0
        while (true) {
            delay(500)
            val h = VoiceHub.core
            if (h == 0L) continue
            try {
                val j = JSONObject(NativeCore.nativeStats(h))
                VoiceHub.stats.value = VoiceStats(
                    j.optDouble("loss", 0.0), j.optBoolean("speaking"), j.optBoolean("peer_speaking"), j.optBoolean("udp_ok"),
                    j.optJSONArray("talking")?.let { a -> (0 until a.length()).map { a.optInt(it) }.toSet() } ?: emptySet(),
                )
            } catch (_: Exception) {
            }
            if (inCall && ++tick % 2 == 0) VoiceHub.callSeconds.value = VoiceHub.callSeconds.value + 1
        }
    }

    // ---- audio ----

    private fun hasMic() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun startAudio() {
        if (!hasMic() || audioRunning.getAndSet(true)) return
        // Do NOT switch the phone into "phone call" mode: on many phones that silences or
        // re-routes the game's own sounds (footsteps, blocks) for as long as we are in a call.
        // The microphone source below still gets echo cancellation and noise reduction.
        captureThread = Thread({ captureLoop() }, "hv-capture").also { it.start() }
        playbackThread = Thread({ playbackLoop() }, "hv-playback").also { it.start() }
    }

    private fun stopAudio() {
        if (!audioRunning.getAndSet(false)) return
        captureThread?.join(1500)
        playbackThread?.join(1500)
        captureThread = null
        playbackThread = null
    }

    @Suppress("DEPRECATION")
    fun applySpeaker() {
        audioManager.isSpeakerphoneOn = VoiceHub.speaker.value
    }

    private fun format() = AudioFormat.Builder()
        .setSampleRate(NativeCore.SAMPLE_RATE)
        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)

    private fun captureLoop() {
        val buf = ShortArray(NativeCore.FRAME)
        while (audioRunning.get()) {
            val gen = deviceGeneration.get()
            var rec: AudioRecord? = null
            try {
                val min = AudioRecord.getMinBufferSize(NativeCore.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                rec = AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
                    .setAudioFormat(format().setChannelMask(AudioFormat.CHANNEL_IN_MONO).build())
                    .setBufferSizeInBytes(maxOf(min, NativeCore.FRAME * 2 * 4))
                    .build()
                if (rec.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("record init")
                if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(rec.audioSessionId)?.enabled = true
                if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(rec.audioSessionId)?.enabled = true
                rec.startRecording()
                while (audioRunning.get() && gen == deviceGeneration.get()) {
                    val n = rec.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                    if (n < 0) break
                    if (n == buf.size) NativeCore.nativePushCapture(VoiceHub.core, buf, n)
                }
            } catch (_: Throwable) {
                // device busy, permission revoked, headset pulled: wait and try again
            } finally {
                try { rec?.stop() } catch (_: Throwable) {}
                try { rec?.release() } catch (_: Throwable) {}
            }
            if (audioRunning.get()) try { Thread.sleep(300) } catch (_: InterruptedException) { return }
        }
    }

    private fun playbackLoop() {
        val buf = ShortArray(NativeCore.FRAME)
        while (audioRunning.get()) {
            val gen = deviceGeneration.get()
            var track: AudioTrack? = null
            // Loudspeaker: play as media, which uses the loud speaker and the normal volume keys. The phone-call
            // route (earpiece, call volume) is only for holding the phone to the ear.
            val loud = VoiceHub.speaker.value
            try {
                val min = AudioTrack.getMinBufferSize(NativeCore.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(if (loud) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build(),
                    )
                    .setAudioFormat(format().setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                    .setBufferSizeInBytes(maxOf(min, NativeCore.FRAME * 2 * 4))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                track.play()
                while (audioRunning.get() && gen == deviceGeneration.get() && loud == VoiceHub.speaker.value) {
                    NativeCore.nativePullPlayback(VoiceHub.core, buf, buf.size)
                    val gain = VoiceHub.masterGain
                    if (gain > 1.001f) {
                        for (i in buf.indices) buf[i] = (buf[i] * gain).toInt().coerceIn(-32768, 32767).toShort()
                    }
                    // A blocking write paces this loop at real time (20 ms per frame).
                    if (track.write(buf, 0, buf.size) < 0) break
                }
            } catch (_: Throwable) {
            } finally {
                try { track?.stop() } catch (_: Throwable) {}
                try { track?.release() } catch (_: Throwable) {}
            }
            if (audioRunning.get()) try { Thread.sleep(300) } catch (_: InterruptedException) { return }
        }
    }

    // ---- locks and notification ----

    @Suppress("DEPRECATION")
    private fun acquireLocks() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "horizonvoice:voice").apply {
            setReferenceCounted(false)
            acquire()
        }
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = wm.createWifiLock(mode, "horizonvoice:wifi").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun startInForeground(n: Notification) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    private fun pi(action: String, code: Int): PendingIntent {
        val i = Intent(this, VoiceService::class.java).setAction(action)
        return PendingIntent.getService(this, code, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun buildNotification(): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(CHANNEL) == null) {
            val ch = NotificationChannel(CHANNEL, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_DEFAULT)
            ch.setSound(null, null)
            ch.enableVibration(false)
            nm.createNotificationChannel(ch)
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val call = VoiceHub.state.value.call
        val room = VoiceHub.state.value.room
        val b = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_voice)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(
                when {
                    room != null -> getString(R.string.notif_in_group, room.name)
                    call != null && call.state == "active" -> getString(R.string.notif_in_call, call.peer)
                    else -> getString(R.string.notif_running)
                },
            )
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .addAction(0, getString(if (VoiceHub.muted.value) R.string.call_unmute else R.string.call_mute), pi(ACTION_MUTE, 1))
        if (call != null || room != null) b.addAction(0, getString(R.string.call_hangup), pi(ACTION_HANGUP, 2))
        return b.build()
    }

    private fun refreshNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification())
    }

    override fun onDestroy() {
        try { audioManager.unregisterAudioDeviceCallback(deviceCallback) } catch (_: Throwable) {}
        stopAudio()
        scope.cancel()
        overlay?.hide()
        VoiceHub.client?.stop()
        VoiceHub.client = null
        val h = VoiceHub.core
        VoiceHub.core = 0L
        if (h != 0L) {
            NativeCore.nativeStop(h)
            NativeCore.nativeDestroy(h)
        }
        try { wakeLock?.release() } catch (_: Throwable) {}
        try { wifiLock?.release() } catch (_: Throwable) {}
        try { multicastLock?.release() } catch (_: Throwable) {}
        try { lanHost?.close() } catch (_: Throwable) {}
        lanHost = null
        // Keep a failure visible: if we stopped because something broke, the user must see why.
        if (VoiceHub.state.value.link != Link.FAILED) VoiceHub.state.value = ClientState()
        VoiceHub.stats.value = VoiceStats()
        VoiceHub.diag.value = Diag(error = VoiceHub.diag.value.error)
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "dev.horizonvoice.app.START"
        const val ACTION_STOP = "dev.horizonvoice.app.STOP"
        const val ACTION_MUTE = "dev.horizonvoice.app.MUTE"
        const val ACTION_HANGUP = "dev.horizonvoice.app.HANGUP"
        const val EXTRA_HOST = "host"
        const val EXTRA_TCP = "tcp"
        const val EXTRA_UDP = "udp"
        const val EXTRA_NAME = "name"
        const val EXTRA_WORLD = "world"
        const val EXTRA_FRIEND = "friend"
        private const val CHANNEL = "voice_status"
        private const val NOTIF_ID = 7

        /** Call from the Connect button while the app is visible. */
        fun start(context: Context, cfg: ServerConfig) {
            val i = Intent(context, VoiceService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_HOST, cfg.host)
                .putExtra(EXTRA_TCP, cfg.tcpPort)
                .putExtra(EXTRA_UDP, cfg.udpPort)
                .putExtra(EXTRA_NAME, cfg.userName)
                .putExtra(EXTRA_WORLD, cfg.world)
                .putExtra(EXTRA_FRIEND, cfg.friend)
            ContextCompat.startForegroundService(context, i)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, VoiceService::class.java))
        }
    }
}
