package com.progklb.ktm690

import com.progklb.ktm690.core.PollPlan
import com.progklb.ktm690.core.Routine
import com.progklb.ktm690.core.RoutineResult
import com.progklb.ktm690.core.RoutineRun
import com.progklb.ktm690.core.ScanRun
import com.progklb.ktm690.core.SensorDef
import com.progklb.ktm690.core.SimEcu
import com.progklb.ktm690.core.bytesOf
import com.progklb.ktm690.core.candidateDefs
import com.progklb.ktm690.core.hex
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * The Sensors screen's engine. While the logger is running, it can take over
 * what gets read: every known ID ("read all"), a guided routine, or a scan of
 * an ID range. Everything stays read-only (0x22 reads through the same safety
 * layer). Results are saved under files/lab and can be shared.
 */
class Lab(private val graph: AppGraph, filesDir: File) {
    enum class Mode { IDLE, READ_ALL, ROUTINE, SCAN }

    private val dir = File(filesDir, "lab").apply { mkdirs() }
    val resultsDir = File(dir, "results").apply { mkdirs() }
    private val discoveredFile = File(dir, "discovered.json")

    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version
    private fun bump() { _version.value++ }

    @Volatile var mode = Mode.IDLE; private set
    /** What to go back to when a routine or scan ends: what was on before it started. */
    @Volatile private var resumeMode = Mode.IDLE
    @Volatile var run: RoutineRun? = null; private set
    @Volatile var scan: ScanRun? = null; private set
    @Volatile var lastResult: RoutineResult? = null; private set
    /** File name (without extension) of the last routine's saved result. */
    @Volatile var lastResultBase: String? = null; private set
    @Volatile var lastScanSummary: String? = null; private set

    /** Where a routine's start/end notes go in the session log (set by the logger). */
    @Volatile var noteSink: ((String) -> Unit)? = null

    /** The simulated ECU while in demo mode, so routines can act out the switches. */
    @Volatile var demoSim: SimEcu? = null

    /** Latest raw bytes per ID, for display. */
    val raws = ConcurrentHashMap<Int, ByteArray>()

    /** IDs the ECU is known to answer: the bike's stored scan plus any scan run in the app. */
    val discovered: MutableSet<Int> = java.util.Collections.synchronizedSet(LinkedHashSet<Int>())

    init {
        discovered += graph.scanFound.keys
        runCatching {
            val a = JSONArray(discoveredFile.readText())
            for (i in 0 until a.length()) discovered += a.getString(i).removePrefix("0x").toInt(16)
        }
    }

    fun candidates(): List<SensorDef> = candidateDefs(graph.sensors, discovered.toList())

    // --- called by the poll loop ---------------------------------------------------

    /** The plan for the next poll cycle, or null to use the normal logging plan. */
    fun plan(): PollPlan? = when (mode) {
        Mode.IDLE -> null
        Mode.READ_ALL -> PollPlan(candidates(), emptyList())
        Mode.ROUTINE -> {
            val r = run
            if (r == null) null else {
                val before = r.phase to r.step
                r.onCycle()
                if (r.phase == RoutineRun.Phase.DONE) finishRoutine(r)
                if ((r.phase to r.step) != before) bump()
                PollPlan(r.defs, emptyList())
            }
        }
        Mode.SCAN -> {
            val s = scan
            val b = s?.nextBatch()
            bump()
            if (s == null || b == null) { s?.let { finishScan(it) }; null } else PollPlan(b, emptyList())
        }
    }

    fun onReading(def: SensorDef, raw: ByteArray) {
        raws[def.ident] = raw
        run?.onSample(def.ident, raw)
        scan?.onSample(def.ident, raw)
    }

    // --- called by the screen ---------------------------------------------------------

    fun setReadAll(on: Boolean) {
        if (mode == Mode.ROUTINE || mode == Mode.SCAN) return
        mode = if (on) Mode.READ_ALL else Mode.IDLE
        bump()
    }

    /**
     * Called when a new logging session starts: anything left over from the
     * last one (a routine, a scan, "read every sensor") is dropped, so the
     * logger reads the sensors picked in Log setup again.
     */
    fun reset() {
        run = null
        scan = null
        clearDemo()
        demoSim = null
        mode = Mode.IDLE
        resumeMode = Mode.IDLE
        bump()
    }

    private fun rememberMode() {
        if (mode == Mode.IDLE || mode == Mode.READ_ALL) resumeMode = mode
    }

    fun startRoutine(r: Routine) {
        val demo = graph.live.link.value.demo
        run = RoutineRun(r, candidates(), iso(Date()), demo)
        lastResult = null
        rememberMode()
        mode = Mode.ROUTINE
        noteSink?.invoke("Routine started: ${r.title}")
        bump()
    }

    fun record() {
        val r = run ?: return
        if (r.phase != RoutineRun.Phase.WAITING) return
        if (r.demo) actOutDemoStep(r)
        r.record()
        noteSink?.invoke("Routine ${r.routine.title}: recording '${r.currentStep.name}'")
        bump()
    }

    fun cancel() {
        run?.let { noteSink?.invoke("Routine cancelled: ${it.routine.title}") }
        run = null
        scan = null
        clearDemo()
        mode = resumeMode
        bump()
    }

    fun startScan(from: Int, to: Int) {
        scan = ScanRun((from..to).toList())
        rememberMode()
        mode = Mode.SCAN
        noteSink?.invoke("Scan started: 0x%04X-0x%04X".format(from, to))
        bump()
    }

    fun dismissResult() { lastResult = null; lastScanSummary = null; bump() }

    // --- results ----------------------------------------------------------------------

    private fun finishRoutine(r: RoutineRun) {
        val res = r.result()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val base = "$stamp-${r.routine.id}${if (r.demo) "-demo" else ""}"
        File(resultsDir, "$base.json").writeText(res.toJson())
        File(resultsDir, "$base.txt").writeText(res.toText())
        lastResult = res
        lastResultBase = base
        run = null
        clearDemo()
        mode = resumeMode
        noteSink?.invoke("Routine finished: ${r.routine.title}; changed: " +
            res.changes.joinToString { "0x%04X".format(it.ident) }.ifEmpty { "nothing" })
    }

    private fun finishScan(s: ScanRun) {
        val newOnes = s.found.keys.filter { it !in discovered }.sorted()
        discovered += s.found.keys
        discoveredFile.writeText(JSONArray(discovered.sorted().map { "0x%04X".format(it) }).toString())
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val demo = graph.live.link.value.demo
        val o = JSONObject().put("kind", "ktm690_id_scan").put("started", stamp).put("demo", demo)
            .put("range", "0x%04X-0x%04X".format(s.ids.first(), s.ids.last()))
            .put("found", JSONObject().apply { s.found.toSortedMap().forEach { (k, v) -> put("0x%04X".format(k), v.hex(" ")) } })
            .put("new_ids", JSONArray(newOnes.map { "0x%04X".format(it) }))
        File(resultsDir, "$stamp-scan${if (demo) "-demo" else ""}.json").writeText(o.toString(1))
        lastScanSummary = "${s.found.size} IDs answered" +
            if (newOnes.isEmpty()) ", none new." else ". New: " + newOnes.joinToString { "0x%04X".format(it) }
        noteSink?.invoke("Scan finished: $lastScanSummary")
        scan = null
        mode = resumeMode
    }

    fun resultFiles(): List<File> = resultsDir.listFiles().orEmpty().sortedByDescending { it.name }

    fun deleteResult(base: String) {
        resultsDir.listFiles { f -> f.nameWithoutExtension == base }.orEmpty().forEach { it.delete() }
        bump()
    }

    // --- demo mode ----------------------------------------------------------------------

    private fun actOutDemoStep(r: RoutineRun) {
        val sim = demoSim ?: return
        for ((ident, values) in DEMO_EFFECTS[r.routine.id].orEmpty()) {
            val v = values[r.step.coerceAtMost(values.size - 1)]
            sim.overrides[ident] = bytesOf((v shr 8) and 0xFF, v and 0xFF)
        }
    }

    private fun clearDemo() {
        val sim = demoSim ?: return
        DEMO_EFFECTS.values.flatMap { it.keys }.forEach { sim.overrides.remove(it) }
    }

    companion object {
        private fun iso(d: Date) = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(d)

        /** Demo only: how the simulated ECU "reacts" in each routine step (raw values per step). */
        val DEMO_EFFECTS: Map<String, Map<Int, List<Int>>> = mapOf(
            "grip" to mapOf(0x0076 to listOf(147, 489, 831), 0x0000 to listOf(133, 448, 763),
                0x0001 to listOf(7, 130, 252), 0x0077 to listOf(0, 0, 255)),
            "side_stand" to mapOf(0x0041 to listOf(255, 0, 255)),
            "clutch" to mapOf(0x0042 to listOf(255, 0, 255)),
            "neutral" to mapOf(0x0040 to listOf(0, 255, 0)),
            "tip_over" to mapOf(0x0004 to listOf(731, 180, 731)),
            "map_switch" to mapOf(0x0050 to listOf(0, 1, 0)),
            "kill_switch" to mapOf(0x0045 to listOf(255, 0, 255)),
            "engine" to mapOf(0x0120 to listOf(128, 148, 178), 0x0110 to listOf(0, 2400, 3100)),
        )
    }
}
