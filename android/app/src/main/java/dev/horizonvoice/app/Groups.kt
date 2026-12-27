package dev.horizonvoice.app

import android.content.Context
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun GroupsTab(st: ClientState, myName: String) {
    val client = VoiceHub.client
    val connected = st.link == Link.CONNECTED && client != null
    val busy = st.call != null || st.room != null
    var creating by rememberSaveable { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("") }
    val picked = remember { mutableStateListOf<String>() }
    var addTo by remember { mutableStateOf<Group?>(null) }

    Column(Modifier.fillMaxSize().padding(16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.groups_title), fontSize = 24.sp, modifier = Modifier.weight(1f))
            if (!creating) {
                Button(enabled = connected, onClick = { creating = true }) { Text(stringResource(R.string.groups_new)) }
            }
        }
        val res = st.groupResult
        if (res != null && !creating) {
            Spacer(Modifier.height(6.dp))
            if (res.ok) {
                Text(res.msg, color = Good)
            } else {
                Text(res.msg.let { if (it == "busy") stringResource(R.string.err_busy) else it }, color = MaterialTheme.colorScheme.error)
            }
        }
        Spacer(Modifier.height(10.dp))

        if (creating) {
            Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        name, { name = it.take(24) },
                        label = { Text(stringResource(R.string.groups_name_hint)) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    Text(stringResource(R.string.groups_pick), color = Muted)
                    val others = st.players.filter { !it.name.equals(myName, ignoreCase = true) }
                    Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                        for (p in others) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = p.name in picked,
                                    onCheckedChange = { if (it) picked.add(p.name) else picked.remove(p.name) },
                                )
                                Text(p.name, fontSize = 16.sp, modifier = Modifier.weight(1f))
                                Box(Modifier.size(10.dp).clip(CircleShape).background(if (p.online || p.inGame) Good else Muted))
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { creating = false; name = ""; picked.clear() }, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.call_cancel))
                        }
                        Button(
                            enabled = connected && name.isNotBlank(),
                            onClick = {
                                client?.groupCreate(name.trim(), picked.toList())
                                creating = false; name = ""; picked.clear()
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text(stringResource(R.string.groups_create)) }
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        if (st.groups.isEmpty() && !creating) {
            Text(stringResource(R.string.groups_none), color = Muted)
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            items(st.groups, key = { it.id }) { g ->
                val mine = g.owner.equals(myName, ignoreCase = true)
                val live = g.live.isNotEmpty()
                Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(g.name, fontSize = 19.sp)
                        Text(stringResource(R.string.groups_owner, g.owner), color = Muted, fontSize = 13.sp)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(
                                g.members.joinToString("  ") { (if (it.online) "● " else "○ ") + it.name },
                                fontSize = 14.sp, modifier = Modifier.weight(1f),
                            )
                        }
                        if (live) {
                            Text(stringResource(R.string.groups_in_call, g.live.joinToString(", ")), color = Good, fontSize = 14.sp)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                            Button(
                                enabled = connected && !busy,
                                onClick = { client?.groupJoin(g.id) },
                                colors = ButtonDefaults.buttonColors(containerColor = Good, contentColor = Color.White),
                                modifier = Modifier.weight(1f),
                            ) { Text(stringResource(if (live) R.string.groups_join else R.string.groups_start)) }
                            OutlinedButton(enabled = connected, onClick = { addTo = g }, modifier = Modifier.weight(1f)) {
                                Text(stringResource(R.string.groups_add_member))
                            }
                        }
                        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                            TextButton(enabled = connected, onClick = { client?.groupLeave(g.id) }) {
                                Text(stringResource(R.string.groups_leave))
                            }
                            if (mine) {
                                TextButton(enabled = connected, onClick = { client?.groupDelete(g.id) }) {
                                    Text(stringResource(R.string.groups_delete), color = Danger)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val target = addTo
    if (target != null) {
        var who by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { addTo = null },
            title = { Text(stringResource(R.string.groups_add_member)) },
            text = {
                OutlinedTextField(
                    who, { who = it.trim() },
                    label = { Text(stringResource(R.string.groups_add_hint)) },
                    singleLine = true,
                )
            },
            confirmButton = {
                TextButton(enabled = who.isNotBlank(), onClick = { client?.groupAdd(target.id, who); addTo = null }) {
                    Text(stringResource(R.string.friends_add))
                }
            },
            dismissButton = { TextButton(onClick = { addTo = null }) { Text(stringResource(R.string.call_cancel)) } },
        )
    }
}

/** "X started a group call" banner with Join. Shown on top of every tab. */
@Composable
fun GroupRingBanner(ring: GroupRing) {
    val client = VoiceHub.client
    Card(
        colors = CardDefaults.cardColors(containerColor = Panel),
        border = BorderStroke(2.dp, Good),
        modifier = Modifier.fillMaxWidth().padding(10.dp),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.groups_started, ring.from, ring.name), fontSize = 16.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(onClick = { VoiceHub.dismissRing() }, modifier = Modifier.weight(1f)) {
                    Text(stringResource(R.string.groups_dismiss))
                }
                Button(
                    onClick = { client?.groupJoin(ring.id) },
                    colors = ButtonDefaults.buttonColors(containerColor = Good, contentColor = Color.White),
                    modifier = Modifier.weight(1f),
                ) { Text(stringResource(R.string.groups_join)) }
            }
        }
    }
}

/** Full-screen group call: who is in it, mute, speaker, leave. */
@Composable
fun RoomScreen(room: RoomInfo, myName: String) {
    val ctx = LocalContext.current
    val muted by VoiceHub.muted.collectAsState()
    val speaker by VoiceHub.speaker.collectAsState()
    val stats by VoiceHub.stats.collectAsState()
    val seconds by VoiceHub.callSeconds.collectAsState()
    val client = VoiceHub.client
    val ringAlpha by animateFloatAsState(if (stats.peerSpeaking || stats.speaking) 1f else 0.15f, label = "ring")

    Column(
        Modifier.fillMaxSize().background(Navy).padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f)) {
            Spacer(Modifier.height(16.dp))
            Box(
                Modifier.size(96.dp).border(BorderStroke(4.dp, Teal.copy(alpha = ringAlpha)), CircleShape).padding(8.dp).clip(CircleShape).background(Panel),
                contentAlignment = Alignment.Center,
            ) { Text(room.name.take(1).uppercase(), fontSize = 40.sp) }
            Spacer(Modifier.height(14.dp))
            Text(room.name, fontSize = 28.sp)
            Text("%02d:%02d".format(seconds / 60, seconds % 60), color = Muted, fontSize = 18.sp)
            if (muted) {
                Spacer(Modifier.height(4.dp))
                Text(stringResource(R.string.call_muted_label), color = Danger)
            }
            Spacer(Modifier.height(18.dp))
            Text(stringResource(R.string.room_members), color = Muted)
            Spacer(Modifier.height(6.dp))
            Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                for (m in room.members) {
                    val me = m.equals(myName, ignoreCase = true)
                    Text(if (me) "$m (${stringResource(R.string.room_you)})" else m, fontSize = 20.sp, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(4.dp))
                }
                if (room.members.size <= 1) {
                    Text(stringResource(R.string.overlay_alone), color = Muted)
                }
            }
        }
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
            Button(
                onClick = { client?.groupCallLeave() },
                colors = ButtonDefaults.buttonColors(containerColor = Danger, contentColor = Color.White),
                modifier = Modifier.fillMaxWidth().height(56.dp),
            ) { Text(stringResource(R.string.room_leave)) }
        }
    }
}
