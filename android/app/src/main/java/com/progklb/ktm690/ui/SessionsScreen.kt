package com.progklb.ktm690.ui

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.progklb.ktm690.KtmApp
import com.progklb.ktm690.core.SessionMeta
import com.progklb.ktm690.core.writeWideCsv
import java.io.File

enum class ShareKind(val title: String) {
    CYCLES("CSV, one row per cycle (for spreadsheets)"),
    RAW("CSV, every reading with its exact time"),
    BUS("Bus log (every byte sent and received)"),
}

/** Writes the chosen export to the cache folder (off the main thread) and opens Android's share sheet. */
fun shareSession(ctx: Context, id: String, kind: ShareKind) {
    val graph = KtmApp.graph
    val main = ContextCompat.getMainExecutor(ctx)
    Thread {
        val src = graph.sessionFile(id, "csv")
        val out: File = when (kind) {
            ShareKind.CYCLES -> File(graph.exportsDir, "ktm690-$id.csv").also { f ->
                f.bufferedWriter().use { w -> src.bufferedReader().useLines { writeWideCsv(it, w) } }
            }
            ShareKind.RAW -> File(graph.exportsDir, "ktm690-$id-raw.csv").also { src.copyTo(it, overwrite = true) }
            ShareKind.BUS -> {
                val log = graph.sessionFile(id, "log")
                if (!log.exists()) {
                    main.execute { Toast.makeText(ctx, "No bus log for this session", Toast.LENGTH_SHORT).show() }
                    return@Thread
                }
                File(graph.exportsDir, "ktm690-$id-bus.log").also { log.copyTo(it, overwrite = true) }
            }
        }
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", out)
        val send = Intent(Intent.ACTION_SEND)
            .setType(if (kind == ShareKind.BUS) "text/plain" else "text/csv")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, "KTM 690 log $id")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        main.execute { ctx.startActivity(Intent.createChooser(send, "Share ${out.name}")) }
    }.start()
}

@Composable
fun ShareDialog(id: String, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Share session") },
        text = {
            Column {
                for (k in ShareKind.entries) {
                    TextButton(onClick = { onDismiss(); shareSession(ctx, id, k) }) { Text(k.title) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

fun fmtDuration(s: Double): String {
    val t = s.toInt()
    return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, t / 60 % 60, t % 60) else "%d:%02d".format(t / 60, t % 60)
}

fun prettyId(id: String): String =
    if (id.length >= 15) "${id.substring(0, 4)}-${id.substring(4, 6)}-${id.substring(6, 8)}  ${id.substring(9, 11)}:${id.substring(11, 13)}" else id

@Composable
fun SessionsScreen(onOpen: (String) -> Unit) {
    val graph = KtmApp.graph
    var refresh by remember { mutableIntStateOf(0) }
    val link by graph.live.link.collectAsState()
    val sessions = remember(refresh, link.running) { graph.listSessions() }
    var deleting by remember { mutableStateOf<SessionMeta?>(null) }
    var sharing by remember { mutableStateOf<String?>(null) }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Text("Saved sessions", style = MaterialTheme.typography.titleLarge, modifier = Modifier.padding(top = 12.dp)) }
        if (sessions.isEmpty()) item { Text("Nothing yet. Start logging on the Live tab.", color = Palette.dim) }
        items(sessions, key = { it.id }) { m ->
            val recording = link.running && link.sessionId == m.id
            Row(
                Modifier.fillMaxWidth().background(Palette.card, RoundedCornerShape(8.dp))
                    .clickable { onOpen(m.id) }.padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(prettyId(m.id), style = MaterialTheme.typography.titleMedium)
                        if (m.demo) Text("demo", color = Palette.warn, style = MaterialTheme.typography.labelSmall)
                        if (recording) Text("recording", color = Palette.ok, style = MaterialTheme.typography.labelSmall)
                    }
                    Text("%s · %d readings · %d markers · %d flags".format(fmtDuration(m.durationS), m.readings, m.markers, m.flags),
                        color = if (m.flags > 0) Palette.flag else Palette.dim, style = MaterialTheme.typography.bodySmall)
                    Text(m.sensors.values.joinToString(", ") { it.first }, color = Palette.dim,
                        style = MaterialTheme.typography.bodySmall, maxLines = 1)
                }
                IconButton(onClick = { sharing = m.id }) { Icon(Icons.Filled.Share, "Share") }
                if (!recording) IconButton(onClick = { deleting = m }) { Icon(Icons.Filled.Delete, "Delete") }
            }
        }
    }

    sharing?.let { id -> ShareDialog(id) { sharing = null } }
    deleting?.let { m ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete this session?") },
            text = { Text("${prettyId(m.id)}, ${fmtDuration(m.durationS)}. This removes it from the phone and can't be undone. Share it first if you want a copy.") },
            confirmButton = { TextButton(onClick = { graph.deleteSession(m.id); deleting = null; refresh++ }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("Cancel") } },
        )
    }
}
