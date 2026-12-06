package com.progklb.ktm690.ui

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.progklb.ktm690.KtmApp
import com.progklb.ktm690.Lab
import com.progklb.ktm690.core.LinkStatus
import com.progklb.ktm690.core.ROUTINES
import com.progklb.ktm690.core.Routine
import com.progklb.ktm690.core.RoutineResult
import com.progklb.ktm690.core.RoutineRun
import com.progklb.ktm690.core.SensorDef
import com.progklb.ktm690.core.hex
import com.progklb.ktm690.core.rawInt
import java.io.File

/**
 * Every known sensor with its live value, guided routines to identify unknown
 * ones, and the saved results, ready to share.
 */
@Composable
fun LabScreen(onStart: () -> Unit) {
    val graph = KtmApp.graph
    val lab = graph.lab
    @Suppress("UNUSED_VARIABLE") val v by lab.version.collectAsState()
    val tick = liveTick(4)
    val link by graph.live.link.collectAsState()
    val live = link.running && link.status == LinkStatus.LIVE
    var confirm by remember { mutableStateOf<Routine?>(null) }
    var confirmScan by remember { mutableStateOf(false) }
    val defs = lab.candidates()
    val ctx = LocalContext.current

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Spacer(Modifier.padding(top = 4.dp)) }
        item { ConnectionCard(link.running, live, link.message, link.demo, if (live) graph.live.secondsSinceData() else null, onStart) }

        // The active routine, scan or result goes at the top.
        lab.run?.let { r ->
            val phase = r.phase; val step = r.step; val cycles = r.cyclesDone
            item { RoutineCard(r, phase, step, cycles, live, onRecord = lab::record, onCancel = lab::cancel) }
        }
        lab.scan?.let { s ->
            val asked = s.next; val answered = s.found.size
            item {
                Card {
                    Text("Scanning IDs", style = MaterialTheme.typography.titleMedium)
                    LinearProgressIndicator(progress = { asked.toFloat() / s.ids.size }, modifier = Modifier.fillMaxWidth())
                    Text("$asked of ${s.ids.size} asked · $answered answered", color = Palette.dim,
                        style = MaterialTheme.typography.bodySmall)
                    TextButton(onClick = lab::cancel) { Text("Stop scan") }
                }
            }
        }
        lab.lastResult?.let { res -> item { ResultCard(res, onDismiss = lab::dismissResult) } }
        lab.lastScanSummary?.let { s ->
            item {
                Card {
                    Text("Scan finished", style = MaterialTheme.typography.titleMedium)
                    Text(s, style = MaterialTheme.typography.bodyMedium)
                    TextButton(onClick = lab::dismissResult) { Text("OK") }
                }
            }
        }

        if (lab.run == null && lab.scan == null) {
            item {
                Card {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Read every sensor", style = MaterialTheme.typography.titleMedium)
                            Text("Reads all ${defs.size} known IDs instead of the ones picked in Log setup. " +
                                "A full round takes about %.0f s.".format(defs.size * perReadS()),
                                color = Palette.dim, style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = lab.mode == Lab.Mode.READ_ALL, onCheckedChange = lab::setReadAll)
                    }
                }
            }
            item { SectionTitle("Test routines", "Put the bike in each state when asked. The app compares the states and lists the IDs that changed. Read-only, like everything else here.") }
            items(ROUTINES, key = { it.id }) { r ->
                Card(Modifier.clickable(enabled = live) { confirm = r }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(r.title, style = MaterialTheme.typography.titleMedium)
                            Text(r.goal, color = Palette.dim, style = MaterialTheme.typography.bodySmall)
                        }
                        Text(if (live) "Start" else "Connect first", color = if (live) MaterialTheme.colorScheme.primary else Palette.dim,
                            style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
            item {
                Card(Modifier.clickable(enabled = live) { confirmScan = true }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Scan for IDs", style = MaterialTheme.typography.titleMedium)
                            Text("Asks the ECU for every ID from 0x0000 to 0x01FF (about 2 minutes) and adds any new ones to the list. " +
                                "Try it with the engine idling too.", color = Palette.dim, style = MaterialTheme.typography.bodySmall)
                        }
                        Text(if (live) "Start" else "Connect first", color = if (live) MaterialTheme.colorScheme.primary else Palette.dim,
                            style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }

        item { SectionTitle("Sensors", "Values update while they're being read. Min and max are since logging started.") }
        val groups = listOf(
            "Confirmed on the bike" to defs.filter { it.isConfirmed && !it.key.startsWith("id_") },
            "Guesses" to defs.filter { !it.isConfirmed && !it.key.startsWith("id_") },
            "Not identified yet" to defs.filter { it.key.startsWith("id_") },
        )
        for ((title, list) in groups) {
            if (list.isEmpty()) continue
            item(key = "h_$title") { Text("$title (${list.size})", style = MaterialTheme.typography.labelLarge, color = Palette.dim,
                modifier = Modifier.padding(top = 4.dp)) }
            items(list, key = { it.key }) { d -> SensorRow(d) }
        }

        item { SectionTitle("Saved results", "Share them and upload the files to the chat.") }
        val files = lab.resultFiles()
        val bases = files.map { it.nameWithoutExtension }.distinct()
        if (bases.isEmpty()) item { Text("Nothing saved yet.", color = Palette.dim, style = MaterialTheme.typography.bodySmall) }
        else item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { shareFiles(ctx, files, "KTM 690 sensor results") }) {
                    Text("Share all (${bases.size})")
                }
            }
        }
        items(bases, key = { "r_$it" }) { b -> SavedRow(b, files.filter { it.nameWithoutExtension == b }) }
        item { Spacer(Modifier.padding(bottom = 24.dp)) }
    }

    confirm?.let { r ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(r.title) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(r.goal)
                    if (r.safety.isNotEmpty()) Text(r.safety, color = Palette.warn)
                    Text("Steps: " + r.steps.joinToString(" → ") { it.name.replace('_', ' ') }, color = Palette.dim)
                    Text("Each step reads all ${defs.size} IDs three times, about %.0f s. Hold each position until it says done."
                        .format(defs.size * perReadS() * 4), color = Palette.dim)
                }
            },
            confirmButton = { TextButton(onClick = { lab.startRoutine(r); confirm = null }) { Text("Start") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } },
        )
    }
    if (confirmScan) {
        AlertDialog(
            onDismissRequest = { confirmScan = false },
            title = { Text("Scan for IDs") },
            text = { Text("Reads IDs 0x0000 to 0x01FF once each with service 0x22. Read-only. Takes about 2 minutes.") },
            confirmButton = { TextButton(onClick = { lab.startScan(0x0000, 0x01FF); confirmScan = false }) { Text("Start") } },
            dismissButton = { TextButton(onClick = { confirmScan = false }) { Text("Cancel") } },
        )
    }
}

/** Seconds per read: measured while logging, else the bike's usual 0.22 s. */
private fun perReadS(): Double {
    val m = KtmApp.graph.live.msPerRead
    return if (m > 0) m / 1000.0 else 0.22
}

@Composable
private fun Card(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier.fillMaxWidth().background(Palette.card, RoundedCornerShape(8.dp)).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) { content() }
}

@Composable
private fun SectionTitle(title: String, sub: String) {
    Column(Modifier.padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(title, style = MaterialTheme.typography.titleLarge)
        Text(sub, color = Palette.dim, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun ConnectionCard(running: Boolean, live: Boolean, message: String, demo: Boolean, noDataS: Double?,
                           onStart: () -> Unit) {
    // Connected, but nothing has come back for a while: say so plainly.
    val starving = live && (noDataS ?: 0.0) > 3.0
    Card {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Dot(if (starving) Palette.bad else if (live) Palette.ok else if (running) Palette.warn else Palette.dim)
            Text(
                if (!running) "Not connected"
                else if (starving) "No data for %.0f s: the adapter or ECU isn't answering".format(noDataS)
                else message + if (demo) " (demo)" else "",
                modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                color = if (starving) Palette.bad else Color.Unspecified,
            )
            if (!running) Button(onClick = onStart) { Text("Connect") }
        }
        if (!running) Text("Connecting starts a logging session too, so everything read here is also in the session log.",
            color = Palette.dim, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun RoutineCard(r: RoutineRun, phase: RoutineRun.Phase, step: Int, cyclesDone: Int, live: Boolean,
                        onRecord: () -> Unit, onCancel: () -> Unit) {
    val routine = r.routine
    Column(
        Modifier.fillMaxWidth().background(Color(0xFF2A2117), RoundedCornerShape(8.dp)).padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("${routine.title} · step ${step + 1} of ${routine.steps.size}", style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary)
        Text(routine.steps[step].instruction, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        when (phase) {
            RoutineRun.Phase.WAITING -> {
                Text("Get into position, then tap Record and hold it there.", color = Palette.dim, style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onRecord, enabled = live) { Text("Record") }
                    TextButton(onClick = onCancel) { Text("Cancel routine") }
                }
                if (!live) Text("Waiting for the connection...", color = Palette.warn, style = MaterialTheme.typography.bodySmall)
            }
            RoutineRun.Phase.RECORDING -> {
                Text("Hold it there... $cyclesDone of ${r.cyclesPerStep} rounds read", color = Palette.warn,
                    style = MaterialTheme.typography.bodyMedium)
                LinearProgressIndicator(progress = { cyclesDone.toFloat() / r.cyclesPerStep }, modifier = Modifier.fillMaxWidth())
                TextButton(onClick = onCancel) { Text("Cancel routine") }
            }
            RoutineRun.Phase.DONE -> Text("Done.", color = Palette.ok)
        }
    }
}

@Composable
private fun ResultCard(res: RoutineResult, onDismiss: () -> Unit) {
    Card {
        Text("${res.routine.title}: result${if (res.demo) " (demo)" else ""}", style = MaterialTheme.typography.titleMedium)
        if (res.changes.isEmpty()) Text("No ID changed between the steps.", color = Palette.dim)
        for (c in res.changes.take(8)) {
            val volts = if (c.means.all { it in 0.0..1023.0 }) "  (" + c.means.joinToString(" → ") { "%.2f V".format(it * 5 / 1023) } + ")" else ""
            Text("0x%04X %s: ".format(c.ident, c.label) + c.means.joinToString(" → ") { "%.0f".format(it) } + volts +
                if (c.returns) " ✓ back to start" else if (res.routine.steps.last().name.endsWith("again")) " (didn't go back: drift?)" else "",
                fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        }
        if (res.changes.size > 8) Text("…and ${res.changes.size - 8} more in the saved file.", color = Palette.dim,
            style = MaterialTheme.typography.bodySmall)
        Text("Saved below under Saved results.", color = Palette.dim, style = MaterialTheme.typography.bodySmall)
        val ctx = LocalContext.current
        Row {
            TextButton(onClick = {
                val lab = KtmApp.graph.lab
                val base = lab.lastResultBase
                if (base != null) shareFiles(ctx, lab.resultFiles().filter { it.nameWithoutExtension == base }, base)
            }) { Text("Share") }
            TextButton(onClick = onDismiss) { Text("OK") }
        }
    }
}

/** A copy of a sensor's numbers at one moment, so a change always redraws the row. */
private data class Snap(val value: Double, val min: Double, val max: Double, val count: Int, val ageS: Double)

@Composable
private fun SensorRow(d: SensorDef) {
    val graph = KtmApp.graph
    // Each row watches for new readings itself. Lazy list rows don't reliably
    // redraw when only the parent's tick changes, so the values used to stick.
    val tick = liveTick(4)
    val st = remember(tick) { graph.live.stat(d.key)?.let { Snap(it.value, it.min, it.max, it.count, it.ageS()) } }
    val raw = remember(tick) { graph.lab.raws[d.ident] }
    val unknown = d.key.startsWith("id_")
    Column(
        Modifier.fillMaxWidth().background(Palette.card, RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(d.label, style = MaterialTheme.typography.titleSmall, modifier = Modifier.width(72.dp))
            Text(if (unknown) "" else d.name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                color = Palette.dim)
            val value = when {
                st == null -> "–"
                unknown && raw != null -> "${rawInt(raw)}" + if (rawInt(raw) <= 1023) "  %.2f V".format(rawInt(raw) * 5.0 / 1023) else ""
                d.states.isNotEmpty() -> fmtSensor(d, st.value)
                else -> fmtValue(st.value, d.unit) + " " + unitLabel(d.unit)
            }
            Text(value, style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace)
        }
        val bits = buildList {
            add(d.idHex)
            raw?.let { add("raw " + it.hex(" ")) }
            st?.takeIf { d.states.isEmpty() }?.let { if (it.count > 1) add("min " + fmtValue(it.min, d.unit) + " · max " + fmtValue(it.max, d.unit)) }
            if (!unknown) add(if (d.isConfirmed) "confirmed" else "guess")
            st?.ageS?.takeIf { graph.live.link.value.running && it > 15 }?.let { add("last read %.0f s ago".format(it)) }
        }
        Text(bits.joinToString(" · "), color = Palette.dim, style = MaterialTheme.typography.labelSmall)
        val about = listOf(d.confirmed, d.note).filter { it.isNotEmpty() }.joinToString(" · ")
        if (about.isNotEmpty()) Text(about, color = Palette.dim, style = MaterialTheme.typography.labelSmall)
        graph.scanFound[d.ident]?.takeIf { unknown }?.let {
            Text("Bike scan 2026-12-03 (engine off): $it", color = Palette.dim, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun SavedRow(base: String, files: List<File>) {
    val ctx = LocalContext.current
    val lab = KtmApp.graph.lab
    var ask by remember { mutableStateOf(false) }
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(base, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                Text(files.joinToString { it.extension }, color = Palette.dim, style = MaterialTheme.typography.labelSmall)
            }
            TextButton(onClick = { shareFiles(ctx, files, base) }) { Text("Share") }
            TextButton(onClick = { ask = true }) { Text("Delete") }
        }
    }
    if (ask) AlertDialog(
        onDismissRequest = { ask = false },
        title = { Text("Delete $base?") },
        confirmButton = { TextButton(onClick = { lab.deleteResult(base); ask = false }) { Text("Delete") } },
        dismissButton = { TextButton(onClick = { ask = false }) { Text("Keep") } },
    )
}

/** Copies the files to the shareable cache folder and opens Android's share sheet. */
fun shareFiles(ctx: Context, files: List<File>, subject: String) {
    val graph = KtmApp.graph
    val main = ContextCompat.getMainExecutor(ctx)
    Thread {
        val uris = ArrayList<Uri>()
        for (f in files) {
            val out = File(graph.exportsDir, "ktm690-lab-" + f.name)
            f.copyTo(out, overwrite = true)
            uris += FileProvider.getUriForFile(ctx, ctx.packageName + ".files", out)
        }
        if (uris.isEmpty()) {
            main.execute { Toast.makeText(ctx, "Nothing to share", Toast.LENGTH_SHORT).show() }
            return@Thread
        }
        val send = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        else Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        send.setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, subject).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        main.execute { ctx.startActivity(Intent.createChooser(send, "Share $subject")) }
    }.start()
}
