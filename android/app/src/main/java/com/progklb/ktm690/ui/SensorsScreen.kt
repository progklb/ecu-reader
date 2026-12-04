package com.progklb.ktm690.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.progklb.ktm690.KtmApp
import com.progklb.ktm690.core.PollPlan
import com.progklb.ktm690.core.Rate

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LogSetupScreen() {
    val graph = KtmApp.graph
    val settings by graph.prefs.flow.collectAsState()
    @Suppress("UNUSED_VARIABLE") val tick = liveTick(1)
    val rates = settings.rates
    val fast = graph.sensors.count { rates[it.key] == Rate.FAST }
    val slow = graph.sensors.count { rates[it.key] == Rate.SLOW }
    val measured = graph.live.msPerRead
    val perRead = if (measured > 0) measured / 1000.0 else if (settings.quickReplies && !settings.demo) 0.08 else 0.22
    // Mirrors PollPlan: one slow sensor every `period` cycles, in turn.
    val period = if (slow > 0) maxOf(1, settings.slowEvery / slow) else 1
    val cycle = (fast + if (slow > 0) 1.0 / period else 0.0) * perRead
    val slowPeriod = cycle * period * slow

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Choose what to log", style = MaterialTheme.typography.titleLarge)
                Text("Fast sensors are read every cycle. Slow ones are read in turn, one now and then, so the fast " +
                    "ones stay fast. Each read takes about %.2f s%s.".format(perRead, if (measured > 0) " (measured)" else " (estimate)"),
                    color = Palette.dim, style = MaterialTheme.typography.bodySmall)
                Text(
                    if (fast == 0 && slow == 0) "Nothing selected." else
                        "Fast sensors update about every %.2f s (%.1f times a second).".format(cycle, 1 / cycle) +
                            if (slow > 0) " Slow ones about every %.0f s.".format(slowPeriod) else "",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { graph.prefs.update { it.copy(rates = PollPlan.DEFAULT_RATES) } }) { Text("Defaults") }
                    TextButton(onClick = {
                        graph.prefs.update { it.copy(rates = mapOf("apad" to Rate.FAST, "thad" to Rate.FAST)) }
                    }) { Text("Throttle only") }
                    TextButton(onClick = { graph.prefs.update { it.copy(rates = emptyMap()) } }) { Text("None") }
                }
            }
        }
        items(graph.sensors, key = { it.key }) { d ->
            val r = rates[d.key] ?: Rate.OFF
            Column(
                Modifier.fillMaxWidth().background(Palette.card, RoundedCornerShape(8.dp)).padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(d.label, style = MaterialTheme.typography.titleMedium)
                    Text(d.name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    Text(if (d.isConfirmed) "confirmed" else "guess",
                        color = if (d.isConfirmed) Palette.ok else Palette.warn, style = MaterialTheme.typography.labelSmall)
                }
                Text("${d.idHex} · ${unitLabel(d.unit)}" + (if (d.confirmed.isNotEmpty()) " · ${d.confirmed}" else "") +
                    (if (d.note.isNotEmpty()) " · ${d.note}" else ""),
                    color = Palette.dim, style = MaterialTheme.typography.bodySmall)
                SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                    Rate.entries.forEachIndexed { i, opt ->
                        SegmentedButton(
                            selected = r == opt,
                            onClick = { graph.prefs.update { s -> s.copy(rates = s.rates + (d.key to opt)) } },
                            shape = SegmentedButtonDefaults.itemShape(i, Rate.entries.size),
                        ) { Text(opt.name.lowercase().replaceFirstChar { it.uppercase() }) }
                    }
                }
            }
        }
        item { Text("Changes take effect straight away, even while logging.", color = Palette.dim,
            style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = 16.dp)) }
    }
}
