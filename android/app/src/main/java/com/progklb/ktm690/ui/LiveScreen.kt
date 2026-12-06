package com.progklb.ktm690.ui

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.progklb.ktm690.KtmApp
import com.progklb.ktm690.core.EventType
import com.progklb.ktm690.core.LinkStatus
import com.progklb.ktm690.core.Rate
import com.progklb.ktm690.core.SensorDef
import kotlin.math.ceil
import kotlin.math.max

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LiveScreen(onStart: () -> Unit, onStop: () -> Unit, onMarker: () -> Unit) {
    val graph = KtmApp.graph
    val live = graph.live
    val settings by graph.prefs.flow.collectAsState()
    val link by live.link.collectAsState()
    @Suppress("UNUSED_VARIABLE") val tick = liveTick()
    val haptic = LocalHapticFeedback.current

    val view = LocalView.current
    DisposableEffect(link.running, settings.keepScreenOn) {
        view.keepScreenOn = link.running && settings.keepScreenOn
        onDispose { view.keepScreenOn = false }
    }

    val first = listOf("apad", "thad", "rpm")
    val selected = graph.sensors.filter { (settings.rates[it.key] ?: Rate.OFF) != Rate.OFF }
        .sortedBy { first.indexOf(it.key).let { i -> if (i < 0) 99 else i } }
    val now = if (link.running) (SystemClock.elapsedRealtime() - live.startedAtMs) / 1000.0
        else live.rings.values.maxOfOrNull { r -> r.since(0.0).first.lastOrNull() ?: 0.0 } ?: 0.0
    val from = now - settings.windowS

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val noData = live.secondsSinceData()
        StatusRow(link.status, link.message, link.running, link.demo, now, live.readsPerSec, link.quick, noData)

        // The Sensors tab can take over what's read; say so, or the tiles look stuck.
        val lab = graph.lab
        if (link.running && lab.mode != com.progklb.ktm690.Lab.Mode.IDLE) {
            Row(
                Modifier.fillMaxWidth().background(Color(0xFF2A2117), RoundedCornerShape(8.dp)).padding(start = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    when (lab.mode) {
                        com.progklb.ktm690.Lab.Mode.READ_ALL -> "Reading all ${lab.candidates().size} sensors (Sensors tab), so these update slowly."
                        com.progklb.ktm690.Lab.Mode.ROUTINE -> "A test routine is running on the Sensors tab."
                        else -> "An ID scan is running on the Sensors tab."
                    },
                    color = Palette.warn, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f),
                )
                if (lab.mode == com.progklb.ktm690.Lab.Mode.READ_ALL) {
                    TextButton(onClick = { lab.setReadAll(false) }) { Text("Read my sensors") }
                }
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!link.running) {
                Button(onClick = onStart, modifier = Modifier.weight(1f).height(64.dp)) {
                    Text(if (settings.demo) "Start (demo)" else "Start logging", fontSize = 20.sp)
                }
            } else {
                Button(
                    onClick = { haptic.performHapticFeedback(HapticFeedbackType.LongPress); onMarker() },
                    modifier = Modifier.weight(2f).height(72.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Palette.marker, contentColor = Color.Black),
                ) { Text("MARKER  (${live.markerCount})", fontSize = 22.sp, fontWeight = FontWeight.Bold) }
                Button(
                    onClick = onStop,
                    modifier = Modifier.weight(1f).height(72.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF3A3F45), contentColor = Color.White),
                ) { Text("Stop", fontSize = 18.sp) }
            }
        }

        if (selected.isEmpty()) {
            Text("No sensors selected. Choose some on the Sensors tab.", color = Palette.warn)
        }

        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
            maxItemsInEachRow = 3) {
            for (d in selected) {
                val st = live.stat(d.key)
                // Plain values, so the tile redraws whenever they change.
                Tile(d, st?.value, st?.min, st?.max, if (link.running) st?.ageS() else null, Modifier.weight(1f))
            }
        }

        val apad = live.ring("apad")?.since(from)
        val thad = live.ring("thad")?.since(from)
        val events = live.events()
        val marks = events.map { ChartMark(it.tS, if (it.type == EventType.MARKER) Palette.marker else Palette.flag) }
        if (apad != null || thad != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Throttle (V)", style = MaterialTheme.typography.titleSmall)
                Spacer(Modifier.width(12.dp))
                Legend("APAD grip" to Palette.apad, "THAD valve" to Palette.thad)
            }
            TimeChart(
                listOfNotNull(
                    apad?.let { ChartLine("APAD", Palette.apad, it.first, it.second) },
                    thad?.let { ChartLine("THAD", Palette.thad, it.first, it.second) },
                ),
                from, now, yMin = 0.0, yMax = 5.0, marks = marks, height = 190.dp,
            )
        }
        live.ring("rpm")?.since(from)?.let { r ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Engine speed (rpm)", style = MaterialTheme.typography.titleSmall)
            }
            val top = max(3000.0, ceil((r.second.maxOrNull() ?: 0.0) / 1000) * 1000)
            TimeChart(listOf(ChartLine("NE", Palette.rpm, r.first, r.second)), from, now,
                yMin = 0.0, yMax = top, marks = marks, height = 150.dp)
        }

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Graph window", color = Palette.dim)
            for (w in listOf(10, 20, 60)) {
                FilterChip(selected = settings.windowS == w, onClick = { graph.prefs.update { it.copy(windowS = w) } },
                    label = { Text("$w s") })
            }
        }

        if (events.isNotEmpty()) {
            Text("Markers and flags", style = MaterialTheme.typography.titleSmall)
            for (e in events.takeLast(6).reversed()) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Dot(if (e.type == EventType.MARKER) Palette.marker else Palette.flag)
                    Text("%d:%04.1f".format((e.tS / 60).toInt(), e.tS % 60), color = Palette.dim,
                        style = MaterialTheme.typography.bodySmall)
                    Text(e.text, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        for (m in live.messages()) Text(m, color = Palette.dim, style = MaterialTheme.typography.bodySmall)
        if (!settings.demo && settings.deviceName != null) {
            Text("Adapter: ${settings.deviceName}", color = Palette.dim, style = MaterialTheme.typography.bodySmall)
        }
    }
}

/** A tile's value counts as stale after this long without a reading. */
const val STALE_S = 5.0

@Composable
private fun StatusRow(status: LinkStatus, message: String, running: Boolean, demo: Boolean, t: Double, rps: Double,
                      quick: Boolean, noDataS: Double?) {
    // Connected but nothing coming in: the adapter or ECU stopped answering.
    val starving = running && status == LinkStatus.LIVE && (noDataS ?: t) > 3.0
    val color = when {
        starving -> Palette.bad
        status == LinkStatus.LIVE -> Palette.ok
        status == LinkStatus.CONNECTING || status == LinkStatus.RECONNECTING -> Palette.warn
        status == LinkStatus.BLOCKED -> Palette.bad
        else -> Palette.dim
    }
    Column(
        Modifier.fillMaxWidth().background(Palette.card, RoundedCornerShape(8.dp)).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Dot(color)
            Text(if (starving) "No data for %.0f s: the adapter or ECU isn't answering".format(noDataS ?: t) else message,
                modifier = Modifier.weight(1f), maxLines = 2, color = if (starving) Palette.bad else Color.Unspecified)
            if (demo) Text("DEMO", color = Palette.warn, fontWeight = FontWeight.Bold)
        }
        if (running) {
            val r = if (starving) 0.0 else rps
            Text("%d:%02d   %.1f reads/s%s".format((t / 60).toInt(), (t % 60).toInt(), r, if (quick) "   quick replies" else ""),
                color = Palette.dim, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun Tile(d: SensorDef, value: Double?, min: Double?, max: Double?, ageS: Double?, modifier: Modifier) {
    val stale = ageS != null && ageS > STALE_S
    Column(
        modifier.background(Palette.card, RoundedCornerShape(8.dp)).padding(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            if (d.key in setOf("apad", "thad", "rpm")) Dot(seriesColor(d.key))
            Text(d.label, style = MaterialTheme.typography.labelMedium, color = Palette.dim, maxLines = 1)
        }
        Row(verticalAlignment = Alignment.Bottom) {
            Text(fmtSensor(d, value), fontSize = if (d.states.isEmpty()) 26.sp else 22.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                color = if (stale) Palette.dim else Color.Unspecified)
            Spacer(Modifier.width(3.dp))
            Text(unitLabel(d.unit), color = Palette.dim, style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(bottom = 4.dp))
        }
        if (stale) {
            Text("no data %.0f s".format(ageS), color = Palette.bad, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        } else {
            Text(if (value == null) " " else if (d.states.isNotEmpty()) " " else "${fmtValue(min, d.unit)} – ${fmtValue(max, d.unit)}",
                color = Palette.dim, style = MaterialTheme.typography.labelSmall, maxLines = 1)
        }
    }
}
