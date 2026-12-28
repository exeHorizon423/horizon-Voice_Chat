package dev.horizonvoice.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

private fun open(ctx: Context, vararg intents: Intent) {
    for (i in intents) {
        try {
            ctx.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        } catch (_: Exception) {
        }
    }
}

fun isBatteryExempt(ctx: Context): Boolean =
    (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)

fun requestBatteryExemption(ctx: Context) = open(
    ctx,
    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${ctx.packageName}")),
    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
)

/**
 * Proof that voice really runs in the background: every row reads the live state, and every row
 * that is not OK has a button that opens the exact system page to fix it.
 */
@Composable
fun DiagnosticsCard() {
    val ctx = LocalContext.current
    val diag by VoiceHub.diag.collectAsState()
    var tick by remember { mutableStateOf(0) }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    // Re-read the system state each time the screen comes back from a settings page.
    val battery = remember(tick) { isBatteryExempt(ctx) }
    val notif = remember(tick) {
        Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }
    val overlayAllowed = remember(tick) { Settings.canDrawOverlays(ctx) }
    val stats by VoiceHub.stats.collectAsState()
    val link = VoiceHub.state.collectAsState().value.link

    Card(colors = CardDefaults.cardColors(containerColor = Panel), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.diag_title), fontSize = 18.sp)
            DiagRow(label = R.string.diag_service, ok = diag.serviceRunning)
            DiagRow(label = R.string.diag_wakelock, ok = diag.wakeLock)
            DiagRow(label = R.string.diag_wifilock, ok = diag.wifiLock)
            DiagRow(label = R.string.diag_engine, ok = NativeCore.loaded)
            if (link == Link.CONNECTED) {
                DiagRow(label = R.string.diag_udp, ok = stats.udpOk)
                if (!stats.udpOk) {
                    Text(stringResource(R.string.diag_udp_hint), color = Muted, fontSize = 13.sp)
                }
            }
            DiagRow(
                label = R.string.diag_battery, ok = battery,
                fix = { requestBatteryExemption(ctx) },
            )
            DiagRow(
                label = R.string.diag_notif, ok = notif,
                fix = {
                    open(
                        ctx,
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName),
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")),
                    )
                },
            )
            DiagRow(
                label = R.string.diag_overlay, ok = overlayAllowed && (diag.overlayShown || !diag.serviceRunning),
                fix = {
                    open(
                        ctx,
                        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}")),
                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}")),
                    )
                },
            )
            if (diag.error != null) {
                Spacer(Modifier.height(4.dp))
                Text(stringResource(R.string.diag_error) + " " + diag.error, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
            }
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.diag_hint), color = Muted, fontSize = 13.sp)
        }
    }
}

@Composable
private fun DiagRow(label: Int, ok: Boolean, fix: (() -> Unit)? = null) {
    androidx.compose.foundation.layout.Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(label), modifier = Modifier.weight(1f), fontSize = 15.sp)
        Text(
            stringResource(if (ok) R.string.diag_on else R.string.diag_off),
            color = if (ok) Good else Danger,
            fontSize = 15.sp,
        )
        if (!ok && fix != null) {
            TextButton(onClick = fix) { Text(stringResource(R.string.diag_fix)) }
        }
    }
}
