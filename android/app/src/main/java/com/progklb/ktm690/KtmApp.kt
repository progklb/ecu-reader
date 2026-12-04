package com.progklb.ktm690

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import com.progklb.ktm690.core.FileLedgerStore
import com.progklb.ktm690.core.KTM690_ECU
import com.progklb.ktm690.core.SecurityLedger
import com.progklb.ktm690.core.SensorDef
import com.progklb.ktm690.core.SessionMeta
import com.progklb.ktm690.core.parseScanFound
import com.progklb.ktm690.core.parseSensorTable
import java.io.File

class KtmApp : Application() {
    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(LoggerService.CHANNEL, "Logging", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shows while the logger is reading the bike"
            }
        )
    }

    companion object {
        lateinit var graph: AppGraph
            private set
    }
}

/** The app's shared objects. One of each, made when the app starts. */
class AppGraph(ctx: Context) {
    val prefs = Prefs(ctx)

    /** Same table the Python tools use, copied in at build time. */
    private val idTableJson = ctx.assets.open("ktm690_ids.json").bufferedReader().readText()
    val sensors: List<SensorDef> = parseSensorTable(idTableJson)

    /** IDs the bike answered in the 2026-12-03 scan (raw hex), from the same table. */
    val scanFound: Map<Int, String> = parseScanFound(idTableJson)

    val sessionsDir = File(ctx.filesDir, "sessions").apply { mkdirs() }
    val exportsDir = File(ctx.cacheDir, "exports").apply { mkdirs() }

    /**
     * The bike's security-access record. The key formula was proven on this
     * ECU with the Python tools on 2026-12-03, so the phone starts in the
     * "one unlock per connection" mode. A rejection still blocks it for good.
     */
    val ledger = SecurityLedger(FileLedgerStore(File(ctx.filesDir, "security_access_ledger.json"))).apply {
        markProven(KTM690_ECU, "proven on the bike with the Python tools, 2026-12-03 (seed 23 9C, key C5 88)")
    }

    /** Demo mode keeps its own record, so it can never affect the bike's. */
    val simLedger = SecurityLedger(FileLedgerStore(File(ctx.filesDir, "sim_ledger.json")))

    val live = LiveState()

    val lab = Lab(this, ctx.filesDir)

    fun listSessions(): List<SessionMeta> = sessionsDir.listFiles { f -> f.name.endsWith(".json") }.orEmpty()
        .mapNotNull { runCatching { SessionMeta.fromJson(it.readText()) }.getOrNull() }
        .sortedByDescending { it.id }

    fun sessionFile(id: String, ext: String) = File(sessionsDir, "$id.$ext")

    fun deleteSession(id: String) {
        for (ext in listOf("csv", "json", "log")) sessionFile(id, ext).delete()
    }
}
