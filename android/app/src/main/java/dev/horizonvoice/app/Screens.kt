package dev.horizonvoice.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ---------------------------------------------------------------- intro

@Composable
fun IntroScreen(short: Boolean, onDone: () -> Unit) {
    val alpha = remember { Animatable(0f) }
    val scale = remember { Animatable(0.6f) }
    LaunchedEffect(Unit) {
        launch { alpha.animateTo(1f, tween(if (short) 300 else 700)) }
        launch { scale.animateTo(1f, tween(if (short) 300 else 700)) }
        delay(if (short) 900L else 1800L)
        onDone()
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Image(
                painter = painterResource(R.drawable.app_logo),
                contentDescription = null,
                modifier = Modifier.size(120.dp).clip(androidx.compose.foundation.shape.RoundedCornerShape(28.dp)).scale(scale.value).alpha(alpha.value),
            )
            Spacer(Modifier.height(24.dp))
            val transition = rememberInfiniteTransition(label = "wave")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically, modifier = Modifier.height(44.dp).alpha(alpha.value)) {
                for (i in 0 until 5) {
                    val h by transition.animateFloat(
                        initialValue = 0.25f,
                        targetValue = 1f,
                        animationSpec = infiniteRepeatable(tween(420 + i * 90, easing = LinearEasing), RepeatMode.Reverse),
                        label = "bar$i",
                    )
                    Box(Modifier.width(6.dp).height((40 * h).dp).background(Teal, RoundedCornerShape(3.dp)))
                }
            }
            Spacer(Modifier.height(16.dp))
            Text(stringResource(R.string.app_name), fontSize = 26.sp, color = MaterialTheme.colorScheme.onBackground, modifier = Modifier.alpha(alpha.value))
        }
    }
}

// ---------------------------------------------------------------- language

@Composable
fun LanguageScreen(onPick: (String) -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(R.string.lang_title), fontSize = 26.sp)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.lang_subtitle), color = Muted, textAlign = TextAlign.Center)
        Spacer(Modifier.height(32.dp))
        // Language names are always written in their own language.
        for ((label, tag) in listOf("English" to "en", "हिन्दी" to "hi", "বাংলা" to "bn")) {
            Button(onClick = { onPick(tag) }, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp).height(54.dp)) {
                Text(label, fontSize = 18.sp)
            }
        }
    }
}

// ---------------------------------------------------------------- permissions

private enum class Step { MIC, NOTIF, OVERLAY, BATTERY, AUTOSTART }

private fun granted(ctx: Context, step: Step, autostartDone: Boolean): Boolean = when (step) {
    Step.MIC -> ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    Step.NOTIF -> Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    Step.OVERLAY -> Settings.canDrawOverlays(ctx)
    Step.BATTERY -> (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)
    Step.AUTOSTART -> autostartDone
}

private fun openSafely(ctx: Context, vararg intents: Intent) {
    for (i in intents) {
        try {
            ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (_: Exception) {
        }
    }
}

@Composable
fun PermissionsScreen(onDone: () -> Unit) {
    val ctx = LocalContext.current
    val steps = remember { Step.values().filter { it != Step.NOTIF || Build.VERSION.SDK_INT >= 33 } }
    var autostartDone by rememberSaveable { mutableStateOf(false) }
    var tick by remember { mutableStateOf(0) } // bumped whenever a permission may have changed
    var resumes by remember { mutableStateOf(0) } // bumped only when the user comes back to this screen
    var inFlight by remember { mutableStateOf(false) } // a system dialog or settings page is open right now
    var auto by rememberSaveable { mutableStateOf(false) } // "Allow everything" is walking through the steps
    val tried = remember { mutableStateListOf<Step>() }

    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e ->
            if (e == Lifecycle.Event.ON_RESUME) {
                inFlight = false
                tick++
                resumes++
            }
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }

    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }

    fun request(step: Step) {
        inFlight = true
        when (step) {
            Step.MIC -> micLauncher.launch(Manifest.permission.RECORD_AUDIO)
            Step.NOTIF -> if (Build.VERSION.SDK_INT >= 33) notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            Step.OVERLAY -> openSafely(
                ctx,
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}")),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")),
            )
            Step.BATTERY -> openSafely(
                ctx,
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")),
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
            )
            Step.AUTOSTART -> {
                inFlight = false
                openSafely(ctx, *autostartIntents(ctx))
            }
        }
    }

    // "Allow everything": open the next missing step; when the user comes back, open the one after.
    // Each step is tried once, so a "no" never loops. Autostart is left to its own switch.
    LaunchedEffect(resumes, auto) {
        if (!auto || inFlight) return@LaunchedEffect
        val next = steps.firstOrNull { it != Step.AUTOSTART && it !in tried && !granted(ctx, it, autostartDone) }
        if (next == null) {
            auto = false
        } else {
            tried.add(next)
            request(next)
        }
    }

    val allOk = remember(tick, autostartDone) { steps.all { granted(ctx, it, autostartDone) } }
    val micOk = remember(tick) { granted(ctx, Step.MIC, autostartDone) }

    Column(Modifier.fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(16.dp))
        Text(stringResource(R.string.perm_all_title), fontSize = 24.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.perm_all_hint), color = Muted, textAlign = TextAlign.Center)
        Spacer(Modifier.height(16.dp))
        if (!allOk) {
            Button(
                modifier = Modifier.fillMaxWidth().height(52.dp),
                onClick = { tried.clear(); auto = true },
            ) { Text(stringResource(R.string.perm_all_button)) }
            Spacer(Modifier.height(16.dp))
        }
        for (step in steps) {
            val ok = remember(tick, autostartDone) { granted(ctx, step, autostartDone) }
            val (title, body) = when (step) {
                Step.MIC -> R.string.perm_mic_title to R.string.perm_mic_body
                Step.NOTIF -> R.string.perm_notif_title to R.string.perm_notif_body
                Step.OVERLAY -> R.string.perm_overlay_title to R.string.perm_overlay_body
                Step.BATTERY -> R.string.perm_battery_title to R.string.perm_battery_body
                Step.AUTOSTART -> R.string.perm_autostart_title to R.string.perm_autostart_body
            }
            Card(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(title), fontSize = 18.sp, modifier = Modifier.weight(1f))
                        if (ok) Text(stringResource(R.string.perm_granted), color = Good)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(body), color = Muted, fontSize = 14.sp)
                    if (step == Step.AUTOSTART) {
                        // Android itself has no such setting: only some phone makers add one. There is nothing the
                        // app can read, so the switch records that the user did it (or that the phone has none).
                        Spacer(Modifier.height(10.dp))
                        OutlinedButton(onClick = { request(step) }, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(R.string.perm_open_settings))
                        }
                        Spacer(Modifier.height(6.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.perm_autostart_switch), modifier = Modifier.weight(1f))
                            Switch(checked = autostartDone, onCheckedChange = { autostartDone = it })
                        }
                    } else if (!ok) {
                        Spacer(Modifier.height(10.dp))
                        OutlinedButton(onClick = { request(step) }, modifier = Modifier.fillMaxWidth()) {
                            Text(stringResource(if (step == Step.MIC || step == Step.NOTIF) R.string.perm_allow else R.string.perm_open_settings))
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Button(
            modifier = Modifier.fillMaxWidth().height(52.dp),
            enabled = micOk, // the microphone is the one thing voice cannot work without
            onClick = onDone,
        ) { Text(stringResource(R.string.finish)) }
        if (!micOk) {
            Spacer(Modifier.height(6.dp))
            Text(stringResource(R.string.perm_mic_needed), color = Muted, fontSize = 13.sp, textAlign = TextAlign.Center)
        }
        Spacer(Modifier.height(16.dp))
    }
}

/**
 * Where some phone makers keep their "Autostart" page. These are the well-known pages of those
 * makers' settings apps; the last entry is the app's own settings page, which every phone has.
 */
private fun autostartIntents(ctx: Context): Array<Intent> = arrayOf(
    Intent().setClassName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
    Intent().setClassName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
    Intent().setClassName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity"),
    Intent().setClassName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
    Intent().setClassName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")),
)

// ---------------------------------------------------------------- server

@Composable
fun errorText(code: String?): String = when (code) {
    null -> ""
    "not_whitelisted" -> stringResource(R.string.err_not_whitelisted)
    "name_in_use" -> stringResource(R.string.err_name_in_use)
    "unreachable" -> stringResource(R.string.err_unreachable)
    "refused" -> stringResource(R.string.err_refused)
    "timeout" -> stringResource(R.string.err_timeout)
    "bad_host" -> stringResource(R.string.err_bad_host)
    "not_voice" -> stringResource(R.string.err_not_voice)
    "not_friends" -> stringResource(R.string.err_not_friends)
    "unknown_player" -> stringResource(R.string.err_unknown_player)
    "busy" -> stringResource(R.string.err_busy)
    "offline" -> stringResource(R.string.err_offline)
    "native_missing" -> stringResource(R.string.err_native)
    "service_failed" -> stringResource(R.string.err_service)
    "world_not_found" -> stringResource(R.string.err_world_not_found)
    "world_host_failed" -> stringResource(R.string.err_world_host_failed)
    else -> stringResource(R.string.err_generic)
}

@Composable
fun ServerScreen(prefs: Prefs, onBack: () -> Unit, onDone: () -> Unit) {
    var host by rememberSaveable { mutableStateOf(prefs.host) }
    var tcp by rememberSaveable { mutableStateOf(prefs.tcpPort.toString()) }
    var udp by rememberSaveable { mutableStateOf(prefs.udpPort.toString()) }
    var udpEdited by rememberSaveable { mutableStateOf(false) }
    val user = prefs.userName
    var checking by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    Column(Modifier.fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center) {
        Text(stringResource(R.string.server_title), fontSize = 26.sp)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.server_example), color = Muted, fontSize = 14.sp)
        Spacer(Modifier.height(20.dp))
        OutlinedTextField(host, { host = it.trim() }, label = { Text(stringResource(R.string.server_ip)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                tcp,
                {
                    tcp = it.filter(Char::isDigit).take(5)
                    if (!udpEdited) udp = ((tcp.toIntOrNull() ?: 0) + 1).toString()
                },
                label = { Text(stringResource(R.string.server_tcp)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                udp,
                { udp = it.filter(Char::isDigit).take(5); udpEdited = true },
                label = { Text(stringResource(R.string.server_udp)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.height(20.dp))
        val tcpPort = tcp.toIntOrNull()
        val udpPort = udp.toIntOrNull()
        val valid = host.isNotBlank() && tcpPort in 1..65535 && udpPort in 1..65535
        Button(
            enabled = valid && !checking,
            modifier = Modifier.fillMaxWidth().height(52.dp),
            onClick = {
                checking = true
                error = null
                scope.launch {
                    val code = withContext(Dispatchers.IO) { ControlClient.check(host, tcpPort!!, user) }
                    checking = false
                    if (code == null) {
                        prefs.host = host
                        prefs.tcpPort = tcpPort!!
                        prefs.udpPort = udpPort!!
                        onDone()
                    } else {
                        error = code
                    }
                }
            },
        ) { Text(stringResource(if (checking) R.string.server_checking else R.string.server_check)) }
        if (error != null) {
            Spacer(Modifier.height(12.dp))
            Text(errorText(error), color = MaterialTheme.colorScheme.error)
        }
        Spacer(Modifier.height(12.dp))
        TextButton(onClick = onBack) { Text(stringResource(R.string.back)) }
    }
}


// ---------------------------------------------------------------- name, mode, world

@Composable
fun NameScreen(prefs: Prefs, onDone: () -> Unit) {
    var user by rememberSaveable { mutableStateOf(prefs.userName) }
    Column(Modifier.fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center) {
        Text(stringResource(R.string.name_title), fontSize = 26.sp)
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.name_hint), color = Muted)
        Spacer(Modifier.height(20.dp))
        OutlinedTextField(user, { user = it.trim() }, label = { Text(stringResource(R.string.server_user)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(20.dp))
        Button(
            enabled = user.isNotBlank(),
            modifier = Modifier.fillMaxWidth().height(52.dp),
            onClick = { prefs.userName = user; onDone() },
        ) { Text(stringResource(R.string.name_continue)) }
    }
}

@Composable
fun ModeScreen(onServer: () -> Unit, onWorld: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center) {
        Text(stringResource(R.string.mode_title), fontSize = 26.sp)
        Spacer(Modifier.height(20.dp))
        Button(onClick = onServer, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text(stringResource(R.string.mode_server)) }
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.mode_server_hint), color = Muted)
        Spacer(Modifier.height(24.dp))
        Button(onClick = onWorld, modifier = Modifier.fillMaxWidth().height(56.dp)) { Text(stringResource(R.string.mode_world)) }
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.mode_world_hint), color = Muted)
    }
}

@Composable
fun WorldScreen(prefs: Prefs, onBack: () -> Unit, onDone: () -> Unit) {
    var friend by rememberSaveable { mutableStateOf(prefs.worldFriend) }
    Column(Modifier.fillMaxSize().padding(24.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.Center) {
        Text(stringResource(R.string.world_title), fontSize = 26.sp)
        Spacer(Modifier.height(20.dp))
        // This phone runs the voice room: friends type this phone's name to find it.
        Button(
            onClick = { prefs.worldRole = "host"; onDone() },
            modifier = Modifier.fillMaxWidth().height(56.dp),
        ) { Text(stringResource(R.string.world_host_button)) }
        Spacer(Modifier.height(6.dp))
        Text(stringResource(R.string.world_host_hint, prefs.userName), color = Muted)
        Spacer(Modifier.height(28.dp))
        // A friend's phone runs it: type that friend's name.
        Text(stringResource(R.string.world_join_hint), color = Muted)
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(friend, { friend = it.trim() }, label = { Text(stringResource(R.string.world_friend_name)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(12.dp))
        Button(
            enabled = friend.isNotBlank(),
            onClick = { prefs.worldRole = "join"; prefs.worldFriend = friend; onDone() },
            modifier = Modifier.fillMaxWidth().height(52.dp),
        ) { Text(stringResource(R.string.world_join_button)) }
        Spacer(Modifier.height(12.dp))
        TextButton(onClick = onBack) { Text(stringResource(R.string.back)) }
    }
}
