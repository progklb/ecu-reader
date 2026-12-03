package com.progklb.ktm690.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.progklb.ktm690.KtmApp
import com.progklb.ktm690.core.EventType
import com.progklb.ktm690.core.SessionData
import com.progklb.ktm690.core.SessionEvent
import com.progklb.ktm690.core.SessionMeta
import com.progklb.ktm690.core.readSessionCsv
import com.progklb.ktm690.core.recheckFlags
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.max

@Composable
fun ViewerScreen(id: String, onBack: () -> Unit) {
    val graph = KtmApp.graph
    var reload by remember { mutableIntStateOf(0) }
    val loaded by produceState<Pair<SessionMeta?, SessionData>?>(null, id, reload) {
        value = withContext(Dispatchers.IO) {
            val meta = runCatching { SessionMeta.fromJson(graph.sessionFile(id, "json").readText()) }.getOrNull()
            val data = graph.sessionFile(id, "csv").bufferedReader().useLines { readSessionCsv(it) }
            meta to data
        }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Back") }
            Text(prettyId(id), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            IconButton(onClick = { reload++ }) { Icon(Icons.Filled.Refresh, "Reload") }
            var share by remember { mutableStateOf(false) }
            IconButton(onClick = { share = true }) { Icon(Icons.Filled.Share, "Share") }
            if (share) ShareDialog(id) { share = false }
        }
        val l = loaded
        if (l == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        } else {
            Viewer(l.first, l.second)
        }
    }
}

@Composable
private fun Viewer(meta: SessionMeta?, data: SessionData) {
    val graph = KtmApp.graph
    val end = max(1.0, data.endS)
    var window by remember(data) { mutableStateOf(TimeWindow(0.0, end)) }
    var cursor by remember(data) { mutableStateOf<Double?>(null) }
    var rechecked by remember(data) { mutableStateOf<List<SessionEvent>?>(null) }
    val others = data.series.keys.filter { it !in setOf("apad", "thad", "rpm") }
    var other by remember(data) { mutableStateOf(others.firstOrNull()) }

    fun setWindow(w: TimeWindow) {
        val span = w.span.coerceIn(0.5, end + 2)
        val s = w.start.coerceIn(-1.0, end + 1 - span)
        window = TimeWindow(s, s + span)
    }
    fun focus(t: Double) {
        setWindow(TimeWindow(t - 5, t + 5)); cursor = t
    }

    val flags = rechecked ?: data.events.filter { it.type == EventType.FLAG }
    val events = (data.events.filter { it.type != EventType.FLAG } + flags).sortedBy { it.tS }
    val marks = events.filter { it.type != EventType.NOTE }
        .map { ChartMark(it.tS, if (it.type == EventType.MARKER) Palette.marker else Palette.flag) }
    fun line(key: String) = data.series[key]?.let { ChartLine(it.label, seriesColor(key), it.t, it.v) }

    meta?.let {
        Text("%s · %d readings · %d markers · %d flags%s".format(fmtDuration(it.durationS), it.readings, it.markers,
            flags.size, if (it.demo) " · demo" else ""), color = Palette.dim, style = MaterialTheme.typography.bodySmall)
    }
    // Values under the cursor.
    val c = cursor
    Text(
        if (c == null) "Pinch to zoom, drag to pan, tap for values, double-tap to see it all." else
            "%s   ".format(fmtTimeOfDay(c)) + data.series.values.joinToString("   ") { s ->
                "${s.label} ${fmtValue(s.valueAt(c), s.unit)}"
            },
        style = MaterialTheme.typography.bodySmall,
        color = if (c == null) Palette.dim else MaterialTheme.colorScheme.onSurface,
        maxLines = 2,
    )
    Spacer(Modifier.width(4.dp))

    val onZoom: (TimeWindow) -> Unit = { setWindow(it) }
    val onTap: (Double) -> Unit = { cursor = it }
    val onDouble = { setWindow(TimeWindow(0.0, end)); cursor = null }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val throttle = listOfNotNull(line("apad"), line("thad"))
        if (throttle.isNotEmpty()) {
            Legend(*throttle.map { it.label to it.color }.toTypedArray())
            TimeChart(throttle, window.start, window.end, yMin = 0.0, yMax = 5.0, marks = marks, cursor = cursor,
                onZoom = onZoom, onTap = onTap, onDoubleTap = onDouble, height = 180.dp)
        }
        line("rpm")?.let { r ->
            val top = max(3000.0, ceil((r.v.maxOrNull() ?: 0.0) / 1000) * 1000)
            TimeChart(listOf(r), window.start, window.end, yMin = 0.0, yMax = top, marks = marks, cursor = cursor,
                onZoom = onZoom, onTap = onTap, onDoubleTap = onDouble, height = 130.dp)
        }
        if (others.isNotEmpty()) {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (k in others) {
                    FilterChip(selected = other == k, onClick = { other = if (other == k) null else k },
                        label = { Text(data.series[k]!!.label) })
                }
            }
            other?.let { k ->
                line(k)?.let { o ->
                    TimeChart(listOf(o), window.start, window.end, marks = marks, cursor = cursor,
                        onZoom = onZoom, onTap = onTap, onDoubleTap = onDouble, height = 110.dp)
                }
            }
        }
    }

    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Markers and flags (${events.count { it.type != EventType.NOTE }})", style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f))
        TextButton(onClick = {
            rechecked = if (rechecked == null) recheckFlags(data, graph.prefs.value.flags).map {
                SessionEvent(it.tMs / 1000.0, EventType.FLAG, it.kind.name, "${it.kind.title}: ${it.message}")
            } else null
        }) { Text(if (rechecked == null) "Re-check flags" else "Saved flags") }
    }
    if (rechecked != null) {
        Text("Showing flags found with the thresholds in Settings now.", color = Palette.dim, style = MaterialTheme.typography.bodySmall)
    }
    LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        items(events) { e ->
            Row(
                Modifier.fillMaxWidth().background(Palette.card, RoundedCornerShape(6.dp)).clickable { focus(e.tS) }.padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                Dot(when (e.type) { EventType.MARKER -> Palette.marker; EventType.FLAG -> Palette.flag; else -> Palette.dim })
                Text(fmtTimeOfDay(e.tS), color = Palette.dim, style = MaterialTheme.typography.bodySmall)
                Text(e.text, style = MaterialTheme.typography.bodySmall,
                    color = if (e.type == EventType.NOTE) Palette.dim else MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}

private fun fmtTimeOfDay(s: Double) = "%d:%04.1f".format((s / 60).toInt(), s % 60)
