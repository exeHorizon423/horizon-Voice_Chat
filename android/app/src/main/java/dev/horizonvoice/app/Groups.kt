package dev.horizonvoice.app

import android.content.Context
import android.media.AudioManager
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
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.text.input.PasswordVisualTransformation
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
    var newPass by rememberSaveable { mutableStateOf("") }
    var passFor by remember { mutableStateOf<Group?>(null) }
    var joinDir by remember { mutableStateOf<DirEntry?>(null) }
    LaunchedEffect(connected, st.groups.size) { if (connected) client?.groupList() }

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
                Text(groupMessage(res.msg), color = MaterialTheme.colorScheme.error)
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
                    OutlinedTextField(
                        newPass, { newPass = it.take(32) },
                        label = { Text(stringResource(R.string.groups_password_hint)) },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                        visualTransformation = PasswordVisualTransformation(),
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
                        OutlinedButton(onClick = { creating = false; name = ""; newPass = ""; picked.clear() }, modifier = Modifier.weight(1f)) {
                            Text(stringResource(R.string.call_cancel))
                        }
                        Button(
                            enabled = connected && name.isNotBlank(),
                            onClick = {
                                client?.groupCreate(name.trim(), picked.toList(), newPass)
                                creating = false; name = ""; newPass = ""; picked.clear()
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
            item(key = "dir-head") {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.groups_all_title), fontSize = 20.sp, modifier = Modifier.weight(1f))
                    TextButton(enabled = connected, onClick = { client?.groupList() }) { Text(stringResource(R.string.groups_refresh)) }
                }
            }
            val mineIds = st.groups.map { it.id }.toSet()
            val others = st.directory.filter { it.id !in mineIds }
            if (others.isEmpty()) {
                item(key = "dir-none") { Text(stringResource(R.string.groups_all_none), color = Muted) }
            }
            items(others, key = { "dir-" + it.id }) { d ->
                Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(d.name + if (d.locked) "  \uD83D\uDD12" else "", fontSize = 17.sp)
                            Text(stringResource(R.string.groups_owner, d.owner) + "  ·  " + stringResource(R.string.groups_count, d.count), color = Muted, fontSize = 13.sp)
                        }
                        Button(enabled = connected, onClick = { if (d.locked) joinDir = d else client?.groupEnter(d.id, "") }) {
                            Text(stringResource(R.string.groups_enter))
                        }
                    }
                }
            }
            item(key = "mine-head") {
                Text(stringResource(R.string.groups_mine_title), fontSize = 20.sp, modifier = Modifier.padding(top = 6.dp))
            }
            items(st.groups, key = { it.id }) { g ->
                val mine = g.owner.equals(myName, ignoreCase = true)
                val live = g.live.isNotEmpty()
                Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(g.name + if (g.locked) "  \uD83D\uDD12" else "", fontSize = 19.sp)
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
                                TextButton(enabled = connected, onClick = { passFor = g }) {
                                    Text(stringResource(R.string.groups_password))
                                }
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

    val jd = joinDir
    if (jd != null) {
        var pw by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { joinDir = null },
            title = { Text(stringResource(R.string.groups_enter_title, jd.name)) },
            text = {
                OutlinedTextField(
                    pw, { pw = it.take(32) },
                    label = { Text(stringResource(R.string.groups_password_hint)) },
                    singleLine = true, visualTransformation = PasswordVisualTransformation(),
                )
            },
            confirmButton = {
                TextButton(enabled = pw.isNotEmpty(), onClick = { client?.groupEnter(jd.id, pw); joinDir = null }) {
                    Text(stringResource(R.string.groups_enter))
                }
            },
            dismissButton = { TextButton(onClick = { joinDir = null }) { Text(stringResource(R.string.call_cancel)) } },
        )
    }
    val pf = passFor
    if (pf != null) {
        var pw by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { passFor = null },
            title = { Text(stringResource(R.string.groups_password_title, pf.name)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(if (pf.locked) R.string.groups_password_is_set else R.string.groups_password_not_set), color = Muted)
                    OutlinedTextField(
                        pw, { pw = it.take(32) },
                        label = { Text(stringResource(R.string.groups_password_hint)) },
                        singleLine = true, visualTransformation = PasswordVisualTransformation(),
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = pw.isNotEmpty(), onClick = { client?.groupSetPassword(pf.id, pw); passFor = null }) {
                    Text(stringResource(R.string.groups_password_save))
                }
            },
            dismissButton = {
                Row {
                    if (pf.locked) {
                        TextButton(onClick = { client?.groupSetPassword(pf.id, ""); passFor = null }) {
                            Text(stringResource(R.string.groups_password_remove), color = Danger)
                        }
                    }
                    TextButton(onClick = { passFor = null }) { Text(stringResource(R.string.call_cancel)) }
                }
            },
        )
    }
}

/** Server messages are English; show them in the app's language. */
@Composable
fun groupMessage(msg: String): String = when {
    msg == "busy" -> stringResource(R.string.err_busy)
    msg.startsWith("Wrong password") -> stringResource(R.string.gm_wrong_password)
    msg.startsWith("Too many wrong") -> stringResource(R.string.gm_too_many)
    msg.startsWith("No such group") -> stringResource(R.string.gm_no_group)
    msg.startsWith("Group is full") -> stringResource(R.string.gm_full)
    else -> msg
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

/** Full-screen group call: you on top, everyone else below with their own mute and volume. */
@Composable
fun RoomScreen(room: RoomInfo, prefs: Prefs) {
    val myName = prefs.userName
    val ctx = LocalContext.current
    val muted by VoiceHub.muted.collectAsState()
    val speaker by VoiceHub.speaker.collectAsState()
    val stats by VoiceHub.stats.collectAsState()
    val seconds by VoiceHub.callSeconds.collectAsState()
    val client = VoiceHub.client

    Column(
        Modifier.fillMaxSize().background(Navy).padding(horizontal = 20.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.weight(1f).fillMaxWidth()) {
            Text(room.name, fontSize = 26.sp)
            Text("%02d:%02d".format(seconds / 60, seconds % 60), color = Muted, fontSize = 16.sp)
            if (muted) Text(stringResource(R.string.call_muted_label), color = Danger)
            Spacer(Modifier.height(12.dp))
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                PersonRow(myName, null, true, prefs, stats.speaking && !muted)
                for (m in room.members) {
                    if (m.equals(myName, ignoreCase = true)) continue
                    val slot = room.slots[m]
                    PersonRow(m, slot, false, prefs, slot != null && slot in stats.talking)
                }
                if (room.members.size <= 1) {
                    Text(stringResource(R.string.overlay_alone), color = Muted, modifier = Modifier.align(Alignment.CenterHorizontally))
                }
            }
        }
        Spacer(Modifier.height(12.dp))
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
