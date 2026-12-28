package dev.horizonvoice.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.net.Uri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.io.File

/** Reads the picked picture, crops it to a centred square, scales it down and keeps it in app storage. */
fun saveCustomIcon(ctx: Context, uri: Uri, prefs: Prefs): Boolean {
    return try {
        val src = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } ?: return false
        val side = minOf(src.width, src.height)
        val square = Bitmap.createBitmap(src, (src.width - side) / 2, (src.height - side) / 2, side, side)
        val out = Bitmap.createScaledBitmap(square, 192, 192, true)
        val file = File(ctx.filesDir, "icon_" + System.currentTimeMillis() + ".png")
        file.outputStream().use { out.compress(Bitmap.CompressFormat.PNG, 100, it) }
        File(prefs.iconPath).takeIf { prefs.iconPath.isNotEmpty() }?.delete()
        prefs.iconPath = file.absolutePath
        true
    } catch (_: Throwable) {
        false
    }
}

fun resetCustomIcon(prefs: Prefs) {
    if (prefs.iconPath.isNotEmpty()) File(prefs.iconPath).delete()
    prefs.iconPath = ""
}

/** The saved icon as a circle, or null when none is set or it cannot be read. */
fun loadCircleIcon(path: String): Bitmap? {
    if (path.isEmpty()) return null
    return try {
        circleCrop(BitmapFactory.decodeFile(path) ?: return null)
    } catch (_: Throwable) {
        null
    }
}

/** The app's own logo as a circle: the default floating icon. */
fun appLogoCircle(ctx: Context): Bitmap? = try {
    circleCrop(BitmapFactory.decodeResource(ctx.resources, R.drawable.app_logo))
} catch (_: Throwable) {
    null
}

private fun circleCrop(src: Bitmap): Bitmap? {
    return try {
        val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        c.drawCircle(src.width / 2f, src.height / 2f, src.width / 2f, paint)
        paint.xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.SRC_IN)
        c.drawBitmap(src, 0f, 0f, paint)
        out
    } catch (_: Throwable) {
        null
    }
}

/** One person on a call screen: avatar with a speaking ring, name, and (for others) mute and volume. */
@Composable
fun PersonRow(name: String, slot: Int?, isMe: Boolean, prefs: Prefs, speaking: Boolean) {
    val all by VoiceHub.playerPrefs.collectAsState()
    val pref = all[name.lowercase()] ?: PlayerPref()
    Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(48.dp)
                        .border(BorderStroke(3.dp, if (speaking) Good else Muted.copy(alpha = 0.25f)), CircleShape)
                        .padding(4.dp).clip(CircleShape).background(Navy),
                    contentAlignment = Alignment.Center,
                ) { Text(name.take(1).uppercase(), fontSize = 20.sp) }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(if (isMe) name + " (" + stringResource(R.string.room_you) + ")" else name, fontSize = 18.sp)
                    if (!isMe && pref.muted) Text(stringResource(R.string.person_muted), color = Danger, fontSize = 12.sp)
                }
                if (!isMe) {
                    OutlinedButton(onClick = { VoiceHub.setPlayer(prefs, name, pref.copy(muted = !pref.muted)) }) {
                        Text(stringResource(if (pref.muted) R.string.person_unmute else R.string.person_mute))
                    }
                }
            }
            if (!isMe) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.person_volume), color = Muted, fontSize = 13.sp)
                    Slider(
                        value = pref.volume,
                        onValueChange = { VoiceHub.setPlayer(prefs, name, pref.copy(volume = it)) },
                        valueRange = 0f..2f,
                        modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                    )
                    Text((pref.volume * 100).toInt().toString() + "%", fontSize = 13.sp, modifier = Modifier.width(44.dp))
                }
            }
        }
    }
}
