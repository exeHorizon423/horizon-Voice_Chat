package dev.horizonvoice.app

import android.content.Context
import androidx.compose.runtime.rememberCoroutineScope
import android.content.ContextWrapper
import android.app.Activity
import android.media.AudioManager
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Call
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.launch
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay

@Composable
fun MainScreen(prefs: Prefs, onChangeServer: () -> Unit) {
    val st by VoiceHub.state.collectAsState()
    var tab by rememberSaveable { mutableStateOf(0) }
    // The floating icon can ask the app to open on a particular tab (Groups).
    val wanted by VoiceHub.openTab.collectAsState()
    LaunchedEffect(wanted) {
        wanted?.let { tab = it; VoiceHub.openTab.value = null }
    }
    Box(Modifier.fillMaxSize()) {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            bottomBar = {
                NavigationBar(containerColor = Panel) {
                    NavigationBarItem(tab == 0, { tab = 0 }, icon = { Icon(Icons.Filled.Home, null) }, label = { Text(stringResource(R.string.tab_home)) })
                    NavigationBarItem(tab == 1, { tab = 1 }, icon = { Icon(Icons.Filled.Person, null) }, label = { Text(stringResource(R.string.tab_players)) })
                    NavigationBarItem(tab == 2, { tab = 2 }, icon = { Icon(Icons.Filled.Star, null) }, label = { Text(stringResource(R.string.tab_friends)) })
                    NavigationBarItem(tab == 3, { tab = 3 }, icon = { Icon(Icons.Filled.Face, null) }, label = { Text(stringResource(R.string.tab_groups)) })
                }
            },
        ) { padding ->
            Column(Modifier.padding(padding).fillMaxSize()) {
                val ring = st.ring
                if (ring != null && st.room == null && st.call == null) GroupRingBanner(ring)
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    when (tab) {
                        0 -> HomeTab(prefs, st, onChangeServer)
                        1 -> PlayersTab(st)
                        2 -> FriendsTab(st)
                        else -> GroupsTab(st, prefs.userName)
                    }
                }
            }
        }
        val call = st.call
        val room = st.room
        if (room != null) RoomScreen(room, prefs) else if (call != null) CallScreen(call, prefs)
    }
}

@Composable
private fun HomeTab(prefs: Prefs, st: ClientState, onChangeServer: () -> Unit) {
    val ctx = LocalContext.current
    val connected = st.link == Link.CONNECTED
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(stringResource(R.string.home_server), color = Muted)
        Text(if (st.serverName.isNotBlank()) st.serverName else prefs.host, fontSize = 28.sp)
        Spacer(Modifier.height(8.dp))
        val (label, color) = when (st.link) {
            Link.CONNECTED -> stringResource(R.string.status_connected) to Good
            Link.CONNECTING -> stringResource(R.string.status_connecting) to Teal
            Link.FAILED -> stringResource(R.string.status_failed) to Danger
            Link.IDLE -> stringResource(R.string.status_disconnected) to Muted
        }
        Text(label, color = color, fontSize = 18.sp)
        if (st.error != null && st.link != Link.CONNECTED) {
            Spacer(Modifier.height(4.dp))
            Text(errorText(st.error), color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
        }
        if (GoogleAccount.available(ctx)) {
            Spacer(Modifier.height(16.dp))
            GoogleCard()
        }
        Spacer(Modifier.height(28.dp))
        if (st.link == Link.IDLE || st.link == Link.FAILED) {
            Button(onClick = {
                VoiceService.start(ctx, prefs.config())
                // The one setting that keeps Android from closing us when the game opens.
                if (!isBatteryExempt(ctx)) requestBatteryExemption(ctx)
            }, modifier = Modifier.fillMaxWidth().height(54.dp)) {
                Text(stringResource(R.string.home_connect))
            }
        } else {
            OutlinedButton(onClick = { VoiceService.stop(ctx) }, modifier = Modifier.fillMaxWidth().height(54.dp)) {
                Text(stringResource(R.string.home_disconnect))
            }
        }
        if (connected) {
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.home_hint_game), color = Muted, textAlign = TextAlign.Center)
        }
        Spacer(Modifier.height(20.dp))
        IconCard(prefs)
        Spacer(Modifier.height(12.dp))
        DiagnosticsCard()
        Spacer(Modifier.height(8.dp))
        TextButton(onClick = onChangeServer) { Text(stringResource(R.string.home_change_server)) }
    }
}

@Composable
private fun PlayersTab(st: ClientState) {
    val connected = st.link == Link.CONNECTED
    LaunchedEffect(connected) {
        while (connected) {
            VoiceHub.client?.requestPlayers()
            delay(8000)
        }
    }
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Text(stringResource(R.string.players_title), fontSize = 24.sp)
        Spacer(Modifier.height(12.dp))
        if (st.players.isEmpty()) {
            Text(stringResource(R.string.players_empty), color = Muted)
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                items(st.players, key = { it.name }) { p ->
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Dot(if (p.inGame || p.online) Good else Muted)
                            Spacer(Modifier.size(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(p.name, fontSize = 17.sp)
                                Text(
                                    stringResource(
                                        when {
                                            p.inGame -> R.string.players_in_game
                                            p.online -> R.string.players_in_app
                                            else -> R.string.players_offline
                                        },
                                    ),
                                    color = Muted,
                                    fontSize = 13.sp,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Dot(color: Color) {
    Box(Modifier.size(10.dp).clip(CircleShape).background(color))
}

@Composable
private fun FriendsTab(st: ClientState) {
    var name by rememberSaveable { mutableStateOf("") }
    val client = VoiceHub.client
    val connected = st.link == Link.CONNECTED && client != null
    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Text(stringResource(R.string.friends_title), fontSize = 24.sp)
        Spacer(Modifier.height(12.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(name, { name = it.trim() }, label = { Text(stringResource(R.string.friends_add_hint)) }, singleLine = true, modifier = Modifier.weight(1f))
            Spacer(Modifier.size(8.dp))
            Button(enabled = connected && name.isNotBlank(), onClick = { client?.friendAdd(name); name = "" }) {
                Text(stringResource(R.string.friends_add))
            }
        }
        val res = st.friendResult
        if (res != null) {
            Spacer(Modifier.height(8.dp))
            if (res.ok) {
                Text(stringResource(R.string.friend_ok), color = Good)
            } else {
                Text(errorText(res.code.ifBlank { "generic" }), color = MaterialTheme.colorScheme.error)
            }
        }
        if (st.lastCallEnd != null) {
            Spacer(Modifier.height(4.dp))
            Text(stringResource(if (st.lastCallEnd == "declined") R.string.call_declined else R.string.call_ended), color = Muted)
        }
        Spacer(Modifier.height(16.dp))
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (st.incoming.isNotEmpty()) {
                item { Text(stringResource(R.string.friends_requests), color = Muted) }
                items(st.incoming, key = { "in-$it" }) { who ->
                    Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(who, fontSize = 17.sp, modifier = Modifier.weight(1f))
                            Button(onClick = { client?.friendAccept(who) }) { Text(stringResource(R.string.friends_accept)) }
                        }
                    }
                }
            }
            if (st.friends.isEmpty()) {
                item { Text(stringResource(R.string.friends_none), color = Muted) }
            }
            items(st.friends, key = { "f-${it.name}" }) { f ->
                Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Dot(if (f.online) Good else Muted)
                        Spacer(Modifier.size(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(f.name, fontSize = 17.sp)
                            Text(stringResource(if (f.online) R.string.friend_online else R.string.friend_offline), color = Muted, fontSize = 13.sp)
                        }
                        TextButton(onClick = { client?.friendRemove(f.name) }) { Text(stringResource(R.string.friend_remove)) }
                        Button(enabled = connected && f.online && st.call == null && st.room == null, onClick = { client?.callStart(f.name) }) {
                            Icon(Icons.Filled.Call, contentDescription = stringResource(R.string.friend_call))
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun CallScreen(call: CallInfo, prefs: Prefs) {
    val ctx = LocalContext.current
    val muted by VoiceHub.muted.collectAsState()
    val speaker by VoiceHub.speaker.collectAsState()
    val stats by VoiceHub.stats.collectAsState()
    val seconds by VoiceHub.callSeconds.collectAsState()
    val client = VoiceHub.client
    val ringAlpha by animateFloatAsState(if (call.state == "active" && stats.peerSpeaking) 1f else 0.15f, label = "ring")

    Column(
        Modifier.fillMaxSize().background(Navy).padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        if (call.state == "active") {
            // A real call: you on top, the other person below.
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("%02d:%02d".format(seconds / 60, seconds % 60), color = Muted, fontSize = 18.sp, modifier = Modifier.align(Alignment.CenterHorizontally))
                if (muted) Text(stringResource(R.string.call_muted_label), color = Danger, modifier = Modifier.align(Alignment.CenterHorizontally))
                PersonRow(prefs.userName, null, true, prefs, stats.speaking && !muted)
                PersonRow(call.peer, 255, false, prefs, stats.peerSpeaking || 255 in stats.talking)
            }
            Spacer(Modifier.height(16.dp))
        } else {
        Spacer(Modifier.height(32.dp))
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                Modifier.size(120.dp).border(BorderStroke(4.dp, Teal.copy(alpha = ringAlpha)), CircleShape).padding(8.dp).clip(CircleShape).background(Panel),
                contentAlignment = Alignment.Center,
            ) {
                Text(call.peer.take(1).uppercase(), fontSize = 48.sp)
            }
            Spacer(Modifier.height(20.dp))
            Text(call.peer, fontSize = 30.sp)
            Spacer(Modifier.height(6.dp))
            Text(
                if (call.state == "ringing_in") stringResource(R.string.call_incoming) else stringResource(R.string.call_calling),
                color = Muted,
                fontSize = 18.sp,
            )
        }
        }
        when (call.state) {
            "ringing_in" -> Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = { client?.callDecline(call.peer) },
                    colors = ButtonDefaults.buttonColors(containerColor = Danger, contentColor = Color.White),
                    modifier = Modifier.weight(1f).height(56.dp),
                ) { Text(stringResource(R.string.call_decline)) }
                Button(
                    onClick = { client?.callAccept(call.peer) },
                    colors = ButtonDefaults.buttonColors(containerColor = Good, contentColor = Color.White),
                    modifier = Modifier.weight(1f).height(56.dp),
                ) { Text(stringResource(R.string.call_accept)) }
            }
            else -> Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (call.state == "active") {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                        OutlinedButton(onClick = { VoiceHub.setMuted(!muted) }, modifier = Modifier.weight(1f).height(52.dp)) {
                            Text(stringResource(if (muted) R.string.call_unmute else R.string.call_mute))
                        }
                        OutlinedButton(
                            onClick = {
                                val v = !speaker
                                VoiceHub.speaker.value = v
                                @Suppress("DEPRECATION")
                                (ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager).isSpeakerphoneOn = v
                            },
                            modifier = Modifier.weight(1f).height(52.dp),
                        ) { Text(stringResource(if (speaker) R.string.call_speaker_off else R.string.call_speaker_on)) }
                    }
                }
                Button(
                    onClick = { client?.callEnd(call.peer) },
                    colors = ButtonDefaults.buttonColors(containerColor = Danger, contentColor = Color.White),
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                ) { Text(stringResource(if (call.state == "active") R.string.call_hangup else R.string.call_cancel)) }
            }
        }
    }
}

/** Choose a picture for the floating icon, or go back to the microphone. */
@Composable
private fun IconCard(prefs: Prefs) {
    val ctx = LocalContext.current
    var path by remember { mutableStateOf(prefs.iconPath) }
    var failed by remember { mutableStateOf(false) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            failed = !saveCustomIcon(ctx, uri, prefs)
            path = prefs.iconPath
        }
    }
    val bmp = remember(path) { loadCircleIcon(path) }
    Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.icon_title), fontSize = 17.sp)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(56.dp).clip(CircleShape).background(Navy), contentAlignment = Alignment.Center) {
                    if (bmp != null) {
                        androidx.compose.foundation.Image(bmp.asImageBitmap(), null, Modifier.size(56.dp))
                    } else {
                        androidx.compose.foundation.Image(androidx.compose.ui.res.painterResource(R.drawable.app_logo), null, Modifier.size(56.dp))
                    }
                }
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.icon_hint), color = Muted, fontSize = 13.sp)
                    if (failed) Text(stringResource(R.string.icon_failed), color = Danger, fontSize = 13.sp)
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                Button(onClick = { picker.launch("image/*") }, modifier = Modifier.weight(1f)) { Text(stringResource(R.string.icon_choose)) }
                OutlinedButton(enabled = path.isNotEmpty(), onClick = { resetCustomIcon(prefs); path = "" }, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.icon_reset))
                }
            }
        }
    }
}

/** Continue with Google: shows the signed-in account, or the sign-in button. */
@Composable
private fun GoogleCard() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var account by remember { mutableStateOf(GoogleAccount.current(ctx)) }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.google_title), fontSize = 17.sp)
            if (account != null) {
                Text(stringResource(R.string.google_signed_in, account ?: ""), color = Good, fontSize = 14.sp)
                OutlinedButton(
                    enabled = !busy,
                    onClick = {
                        busy = true
                        scope.launch { GoogleAccount.signOut(ctx); account = GoogleAccount.current(ctx); busy = false }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.google_sign_out)) }
            } else {
                Text(stringResource(R.string.google_hint), color = Muted, fontSize = 13.sp)
                Button(
                    enabled = !busy,
                    onClick = {
                        val activity = ctx.findActivity() ?: return@Button
                        busy = true
                        problem = null
                        scope.launch {
                            val r = GoogleAccount.signIn(activity)
                            account = GoogleAccount.current(ctx)
                            problem = if (r == null || r == "cancelled") null else r
                            busy = false
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text(stringResource(R.string.google_continue)) }
                if (problem != null) Text(stringResource(R.string.google_failed), color = Danger, fontSize = 13.sp)
            }
        }
    }
}

private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}
