package com.progklb.ktm690.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.progklb.ktm690.KtmApp
import com.progklb.ktm690.core.FlagConfig
import com.progklb.ktm690.core.KTM690_ECU
import kotlin.math.roundToInt

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(Palette.card, RoundedCornerShape(8.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        content()
    }
}

@Composable
private fun Toggle(title: String, detail: String, on: Boolean, set: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(detail, color = Palette.dim, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = on, onCheckedChange = set)
    }
}

@Composable
private fun Num(title: String, value: Double, range: ClosedFloatingPointRange<Double>, fmt: String, step: Double, set: (Double) -> Unit) {
    Column {
        Row {
            Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text(fmt.format(value), style = MaterialTheme.typography.bodyMedium)
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { set(((it / step).roundToInt() * step)) },
            valueRange = range.start.toFloat()..range.endInclusive.toFloat(),
        )
    }
}

@Composable
fun SettingsScreen() {
    val ctx = LocalContext.current
    val graph = KtmApp.graph
    val s by graph.prefs.flow.collectAsState()
    val link by graph.live.link.collectAsState()
    var permTick by remember { mutableIntStateOf(0) }
    val askBt = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { permTick++ }
    fun flags(f: (FlagConfig) -> FlagConfig) = graph.prefs.update { it.copy(flags = f(it.flags)) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text("Settings", style = MaterialTheme.typography.titleLarge)

        Section("Adapter") {
            Toggle("Demo mode", "Use a simulated ECU with throttle faults every 40 s. No bike or Bluetooth needed.",
                s.demo) { v -> graph.prefs.update { it.copy(demo = v) } }
            if (link.running) Text("Changes here apply the next time you start.", color = Palette.warn,
                style = MaterialTheme.typography.bodySmall)
            val devices = remember(permTick) { bondedDevices(ctx) }
            if (!hasBtPermission(ctx)) {
                Text("The app needs the Nearby devices permission to see the OBDLink.", color = Palette.dim,
                    style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { if (Build.VERSION.SDK_INT >= 31) askBt.launch(Manifest.permission.BLUETOOTH_CONNECT) }) {
                    Text("Allow Bluetooth access")
                }
            } else if (devices.isEmpty()) {
                Text("No paired devices. Pair the OBDLink MX+ in Android's Bluetooth settings first (press its button to make it visible).",
                    color = Palette.dim, style = MaterialTheme.typography.bodySmall)
            }
            for (d in devices) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = s.deviceAddress == d.address,
                        onClick = { graph.prefs.update { it.copy(deviceAddress = d.address, deviceName = d.name) } })
                    Column {
                        Text(d.name)
                        Text(d.address, color = Palette.dim, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
            TextButton(onClick = { ctx.startActivity(Intent(AndroidSettings.ACTION_BLUETOOTH_SETTINGS)) }) {
                Text("Open Bluetooth settings")
            }
            Toggle("Quick replies", "Tell the adapter to answer as soon as the ECU replies, instead of waiting " +
                "for more. About 3x faster. Falls back to plain reads by itself if the adapter doesn't support it.",
                s.quickReplies) { v -> graph.prefs.update { it.copy(quickReplies = v) } }
        }

        Section("While logging") {
            Toggle("Keep the screen on", "Only while logging and the Live tab is showing. Logging carries on with the screen off either way.",
                s.keepScreenOn) { v -> graph.prefs.update { it.copy(keepScreenOn = v) } }
            Num("Slow sensors: one read every … cycles", s.slowEvery.toDouble(), 2.0..30.0, "%.0f", 1.0) { v ->
                graph.prefs.update { it.copy(slowEvery = v.toInt()) }
            }
            Text("Some phones stop background apps to save battery. If logging stops with the screen off, " +
                "set this app's battery use to Unrestricted.", color = Palette.dim, style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { ctx.startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }) {
                Text("Open battery settings")
            }
        }

        Section("Flags") {
            Toggle("Flag erratic behaviour", "Mark throttle sensor dropouts and spikes, grip and valve disagreeing, and RPM drops while logging.",
                s.flagsOn) { v -> graph.prefs.update { it.copy(flagsOn = v) } }
            val f = s.flags
            Text("Sensor calibration (from the bike, 2026-12-03)", style = MaterialTheme.typography.labelLarge)
            Num("APAD grip closed", f.apadClosedV, 0.3..1.5, "%.2f V", 0.01) { v -> flags { it.copy(apadClosedV = v) } }
            Num("APAD grip fully open", f.apadOpenV, 3.0..4.9, "%.2f V", 0.01) { v -> flags { it.copy(apadOpenV = v) } }
            Num("THAD valve closed", f.thadClosedV, 0.3..1.5, "%.2f V", 0.01) { v -> flags { it.copy(thadClosedV = v) } }
            Num("THAD valve fully open", f.thadOpenV, 3.0..4.9, "%.2f V", 0.01) { v -> flags { it.copy(thadOpenV = v) } }
            Text("Thresholds", style = MaterialTheme.typography.labelLarge)
            Num("Out of range below", f.lowV, 0.0..1.0, "%.2f V", 0.01) { v -> flags { it.copy(lowV = v) } }
            Num("Out of range above", f.highV, 4.0..5.0, "%.2f V", 0.01) { v -> flags { it.copy(highV = v) } }
            Num("Spike size", f.spikeV, 0.2..3.0, "%.1f V", 0.1) { v -> flags { it.copy(spikeV = v) } }
            Num("Grip vs valve difference", f.divergencePct, 5.0..80.0, "%.0f %%", 1.0) { v -> flags { it.copy(divergencePct = v) } }
            Num("… lasting at least", f.divergenceHoldMs.toDouble(), 100.0..3000.0, "%.0f ms", 50.0) { v ->
                flags { it.copy(divergenceHoldMs = v.toLong()) }
            }
            Num("RPM drop", f.rpmDrop, 200.0..3000.0, "%.0f rpm", 50.0) { v -> flags { it.copy(rpmDrop = v) } }
            Num("… only above", f.rpmMin, 0.0..6000.0, "%.0f rpm", 100.0) { v -> flags { it.copy(rpmMin = v) } }
            TextButton(onClick = { graph.prefs.update { it.copy(flags = FlagConfig()) } }) { Text("Reset flag settings") }
        }

        Section("Safety") {
            val blocked = graph.ledger.blockedReason(KTM690_ECU)
            if (blocked != null) {
                Text("Security access to the ECU is BLOCKED for good: $blocked", color = Palette.bad)
                Text("The app won't try again. Don't reset this without understanding why the key was rejected.",
                    color = Palette.dim, style = MaterialTheme.typography.bodySmall)
            } else {
                Text("ECU 0x%02X: key proven. Unlocks from this phone: %d.".format(KTM690_ECU, graph.ledger.unlocks(KTM690_ECU)))
            }
            Text("The app only sends read requests (0x18, 0x1A, 0x21, 0x22), the standard session (10 81), " +
                "start/stop communication and keep-alive, plus one security unlock per connection with the proven key. " +
                "Anything else is refused in code before it reaches the adapter. If the ECU ever rejects the key, " +
                "the app blocks security access for good.",
                color = Palette.dim, style = MaterialTheme.typography.bodySmall)
        }
        Text("690 Logger ${ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName}", color = Palette.dim,
            style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(bottom = 16.dp))
    }
}
