package com.progklb.ktm690.ui

import com.progklb.ktm690.core.SensorDef
import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.foundation.background
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.progklb.ktm690.KtmApp
import kotlinx.coroutines.delay

object Palette {
    val apad = Color(0xFFFF8A00)
    val thad = Color(0xFF29B6F6)
    val rpm = Color(0xFF66BB6A)
    val other = Color(0xFFBA68C8)
    val marker = Color(0xFFFFD54F)
    val flag = Color(0xFFEF5350)
    val ok = Color(0xFF66BB6A)
    val warn = Color(0xFFFFB300)
    val bad = Color(0xFFEF5350)
    val dim = Color(0xFF9AA3AD)
    val card = Color(0xFF1C2025)
}

fun seriesColor(key: String) = when (key) {
    "apad" -> Palette.apad
    "thad" -> Palette.thad
    "rpm" -> Palette.rpm
    else -> Palette.other
}

@Composable
fun KtmTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Color(0xFFFF6A00),
            onPrimary = Color.Black,
            secondary = Palette.marker,
            onSecondary = Color.Black,
            background = Color(0xFF101214),
            surface = Color(0xFF101214),
            surfaceVariant = Palette.card,
            surfaceContainer = Color(0xFF15181C),
        ),
        content = content,
    )
}

/** Recomposes about [hz] times a second while the live state changes. */
@Composable
fun liveTick(hz: Int = 10): Long {
    var v by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) {
            // New readings redraw at once; the seconds part keeps redrawing once a
            // second even when nothing comes in, so "no data" timers can count up.
            v = KtmApp.graph.live.version * 100_000 + android.os.SystemClock.elapsedRealtime() / 1000 % 100_000
            delay(1000L / hz)
        }
    }
    return v
}

@Composable
fun Dot(color: Color) {
    androidx.compose.foundation.layout.Box(Modifier.size(10.dp).background(color, CircleShape))
}

@Composable
fun Legend(vararg items: Pair<String, Color>) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        for ((label, c) in items) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Dot(c)
                Text(label, style = MaterialTheme.typography.labelMedium, color = Palette.dim)
            }
        }
    }
}

fun fmtValue(v: Double?, unit: String): String = when {
    v == null -> "–"
    unit == "rpm" -> "%.0f".format(v)
    unit == "V" -> "%.2f".format(v)
    unit == "C" || unit == "mbar" || unit == "raw" || unit == "state" -> "%.0f".format(v)
    else -> "%.1f".format(v)
}

fun unitLabel(unit: String) = when (unit) { "C" -> "°C"; "state" -> ""; else -> unit }

/** A sensor's value as shown: the switch position for switches, else the number. */
fun fmtSensor(d: SensorDef, v: Double?): String = d.stateName(v)?.uppercase() ?: fmtValue(v, d.unit)

fun hasBtPermission(ctx: Context) = Build.VERSION.SDK_INT < 31 ||
    ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

data class BondedDevice(val name: String, val address: String)

@SuppressLint("MissingPermission")
fun bondedDevices(ctx: Context): List<BondedDevice> {
    if (!hasBtPermission(ctx)) return emptyList()
    val bt = ctx.getSystemService(BluetoothManager::class.java)?.adapter ?: return emptyList()
    return runCatching {
        bt.bondedDevices.map { BondedDevice(it.name ?: it.address, it.address) }
            .sortedByDescending { it.name.contains("OBD", ignoreCase = true) }
    }.getOrDefault(emptyList())
}
