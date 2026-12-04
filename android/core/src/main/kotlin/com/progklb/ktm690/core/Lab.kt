package com.progklb.ktm690.core

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Sensor lab: guided routines that find out which data ID belongs to which
 * sensor, the way the grip twist found APAD and THAD. Every routine is
 * read-only: it just reads 0x22 IDs while you put the bike in different
 * states, then compares the states.
 *
 * No Android classes here, so it runs as plain JVM unit tests.
 */

data class RoutineStep(val name: String, val instruction: String)

data class Routine(
    val id: String,
    val title: String,
    /** What we hope to find. */
    val goal: String,
    /** Shown before starting. Empty when there is nothing special. */
    val safety: String,
    val steps: List<RoutineStep>,
)

val ROUTINES = listOf(
    Routine(
        "grip", "Throttle grip", "Confirms APAD, THAD and throttle position.",
        "Ignition on, engine off.",
        listOf(
            RoutineStep("closed", "Let go of the throttle grip completely."),
            RoutineStep("half", "Hold the grip about half open."),
            RoutineStep("open", "Twist the grip fully open and hold it."),
        ),
    ),
    Routine(
        "side_stand", "Side stand", "Finds the side stand switch (KTM: 2–3 V up, 4–5 V down).",
        "Ignition on, engine off. Support the bike on a paddock stand, or have someone hold it upright, so the side stand can move.",
        listOf(
            RoutineStep("up", "Side stand fully UP."),
            RoutineStep("down", "Side stand fully DOWN."),
            RoutineStep("up_again", "Side stand UP again."),
        ),
    ),
    Routine(
        "clutch", "Clutch lever", "Finds the clutch switch.",
        "Ignition on, engine off.",
        listOf(
            RoutineStep("released", "Clutch lever released."),
            RoutineStep("pulled", "Pull the clutch lever in fully and hold it."),
            RoutineStep("released_again", "Release the clutch lever again."),
        ),
    ),
    Routine(
        "neutral", "Neutral / in gear", "Finds the neutral switch.",
        "Ignition on, engine off. Rock the bike gently to select a gear.",
        listOf(
            RoutineStep("neutral", "Gearbox in NEUTRAL (green light on)."),
            RoutineStep("gear", "Select 1st gear (neutral light off)."),
            RoutineStep("neutral_again", "Back to NEUTRAL."),
        ),
    ),
    Routine(
        "tip_over", "Tip-over sensor", "Finds the tip-over sensor voltage (KTM: 0.4–1.4 V normal).",
        "Never lay the bike down. Only do this if you can reach the tip-over sensor and tilt the sensor itself by hand while it stays plugged in. Ignition on, engine off.",
        listOf(
            RoutineStep("upright", "Sensor in its normal, upright position."),
            RoutineStep("tilted", "Tilt the sensor itself about 90° and hold it."),
            RoutineStep("upright_again", "Back to its normal position."),
        ),
    ),
    Routine(
        "map_switch", "Map switch", "Finds the map select input, if your bike has one.",
        "Ignition on, engine off.",
        listOf(
            RoutineStep("map1", "Map switch / plug in its first position."),
            RoutineStep("map2", "Change to the other position."),
            RoutineStep("map1_again", "Back to the first position."),
        ),
    ),
    Routine(
        "kill_switch", "Kill switch", "Finds the run/stop switch input.",
        "Ignition on, engine off. The ECU may restart its connection when the switch is off; that is fine.",
        listOf(
            RoutineStep("run", "Kill switch on RUN."),
            RoutineStep("stop", "Kill switch on STOP (off)."),
            RoutineStep("run_again", "Kill switch back on RUN."),
        ),
    ),
    Routine(
        "engine", "Engine off vs idling", "Finds engine values: ignition advance, injector time, lambda, load, fuel pump.",
        "Outdoors, bike on a stand, you next to it the whole time.",
        listOf(
            RoutineStep("off", "Ignition on, engine OFF."),
            RoutineStep("idle", "Start the engine and let it idle. Don't touch the throttle."),
            RoutineStep("rev", "Hold the engine steady at about 3,000 rpm."),
        ),
    ),
)

/** Raw value of an ID as an unsigned big-endian number. */
fun rawInt(raw: ByteArray): Long {
    var v = 0L
    for (b in raw) v = (v shl 8) or b.u.toLong()
    return v
}

/** A definition for an ID that isn't in the table yet. */
fun unknownDef(ident: Int) = SensorDef(
    key = "id_%04x".format(ident), ident = ident, label = "ID%04X".format(ident), unit = "raw",
    scale = 1.0, offset = 0.0, plausibleParked = null, live = false, confirmed = "", note = "",
)

/** The IDs the bike answered in the scan stored in the table (`scan_found`). */
fun parseScanFound(json: String): Map<Int, String> {
    val o = JSONObject(json).optJSONObject("scan_found")?.optJSONObject("ids") ?: return emptyMap()
    return o.keys().asSequence().associate { it.removePrefix("0x").toInt(16) to o.getString(it) }
}

/** Every ID worth reading: the table's sensors plus any other ID the ECU answers. */
fun candidateDefs(table: List<SensorDef>, discovered: Collection<Int>): List<SensorDef> {
    val known = table.associateBy { it.ident }
    val extra = discovered.filter { it !in known }.sorted().map { unknownDef(it) }
    return table + extra
}

data class IdChange(
    val ident: Int,
    val label: String,
    val name: String,
    /** Mean raw value in each step, in step order. */
    val means: List<Double>,
    val biggestDelta: Double,
    /** Whether it went back to its first value in a "... again" step. */
    val returns: Boolean,
)

data class RoutineResult(
    val routine: Routine,
    val startedIso: String,
    val demo: Boolean,
    val defs: List<SensorDef>,
    /** step index -> ident -> raw samples */
    val samples: List<Map<Int, List<Long>>>,
) {
    val changes: List<IdChange> by lazy { analyze() }

    private fun analyze(): List<IdChange> {
        val out = ArrayList<IdChange>()
        val base = samples.firstOrNull() ?: return out
        for (d in defs) {
            val per = samples.map { it[d.ident].orEmpty() }
            if (per.any { it.isEmpty() }) continue
            val means = per.map { s -> s.average() }
            val noise = per.maxOf { s -> spread(s) }
            val b = means[0]
            val deltas = means.drop(1).map { it - b }
            val biggest = deltas.maxByOrNull { abs(it) } ?: 0.0
            // Same rule as the Python scanner: a change bigger than 2 counts and
            // than twice the wobble within a step.
            if (abs(biggest) > max(2.0, 2 * noise)) {
                val last = means.last()
                val returns = routine.steps.last().name.endsWith("again") && abs(last - b) <= max(2.0, 2 * noise)
                out += IdChange(d.ident, d.label, d.name, means, biggest, returns)
            }
        }
        if (base.isEmpty()) return out
        // IDs that went back to their first value come first: those are the switches.
        return out.sortedWith(compareByDescending<IdChange> { it.returns }
            .thenByDescending { abs(it.biggestDelta) / max(1.0, it.means.maxOf { m -> abs(m) }) })
    }

    private fun spread(s: List<Long>): Double {
        if (s.size < 2) return 0.0
        val m = s.average()
        return sqrt(s.sumOf { (it - m) * (it - m) } / (s.size - 1)) * 2
    }

    fun toJson(): String = JSONObject().apply {
        put("kind", "ktm690_sensor_routine")
        put("routine", routine.id)
        put("title", routine.title)
        put("started", startedIso)
        put("demo", demo)
        put("steps", JSONArray().apply {
            routine.steps.forEachIndexed { i, st ->
                put(JSONObject().apply {
                    put("name", st.name)
                    put("instruction", st.instruction)
                    val ids = JSONObject()
                    for (d in defs) samples.getOrNull(i)?.get(d.ident)?.let { ids.put(d.idHex, JSONArray(it)) }
                    put("raw_samples", ids)
                })
            }
        })
        put("changed", JSONArray().apply {
            for (c in changes) put(JSONObject().apply {
                put("id", "0x%04X".format(c.ident)); put("label", c.label); put("name", c.name)
                put("means", JSONArray(c.means.map { Math.round(it * 10) / 10.0 }))
                put("returns_to_start", c.returns)
            })
        })
    }.toString(1)

    fun toText(): String = buildString {
        append("KTM 690 sensor routine: ${routine.title}${if (demo) " (DEMO, simulated ECU)" else ""}\n")
        append("Started $startedIso. Steps: ${routine.steps.joinToString(" -> ") { it.name }}\n\n")
        if (changes.isEmpty()) append("No ID changed between the steps.\n") else {
            append("IDs that changed (mean raw value per step; volts assume raw x 5/1023):\n")
            for (c in changes) {
                val vals = c.means.joinToString(" -> ") { "%.0f".format(it) }
                val volts = if (c.means.all { it in 0.0..1023.0 })
                    "  [" + c.means.joinToString(" -> ") { "%.2f V".format(it * 5 / 1023) } + "]" else ""
                append("  0x%04X %-8s %s%s%s\n".format(c.ident, c.label, vals, volts,
                    if (c.returns) "  (returned to start)" else if (routine.steps.last().name.endsWith("again")) "  (did not return: drift?)" else ""))
            }
        }
        append("\nEvery ID's mean raw value per step:\n")
        for (d in defs) {
            val means = samples.map { it[d.ident]?.takeIf { s -> s.isNotEmpty() }?.average() }
            if (means.all { it == null }) continue
            append("  ${d.idHex} %-8s ".format(d.label) + means.joinToString(" | ") { m -> m?.let { "%.1f".format(it) } ?: "-" } + "\n")
        }
    }
}

/**
 * One routine in progress. The poll loop reads every candidate ID once per
 * cycle; a step records [cyclesPerStep] full cycles. Samples from the cycle
 * that was running when you pressed Record are thrown away, so every sample
 * belongs to the state you are holding.
 */
class RoutineRun(
    val routine: Routine,
    val defs: List<SensorDef>,
    val startedIso: String,
    val demo: Boolean,
    val cyclesPerStep: Int = 3,
) {
    enum class Phase { WAITING, RECORDING, DONE }

    @Volatile var step = 0; private set
    @Volatile var phase = Phase.WAITING; private set
    @Volatile var cyclesDone = 0; private set
    private var armed = false
    private val samples = List(routine.steps.size) { HashMap<Int, MutableList<Long>>() }

    val currentStep get() = routine.steps[step]

    @Synchronized fun record() {
        if (phase != Phase.WAITING) return
        phase = Phase.RECORDING
        cyclesDone = 0
        armed = false
        samples[step].clear()
    }

    /** Called by the poll loop each time it starts a new cycle. */
    @Synchronized fun onCycle() {
        if (phase != Phase.RECORDING) return
        if (!armed) { armed = true; return } // the cycle already running when Record was pressed doesn't count
        cyclesDone++
        if (cyclesDone >= cyclesPerStep) {
            if (step + 1 < routine.steps.size) { step++; phase = Phase.WAITING } else phase = Phase.DONE
        }
    }

    @Synchronized fun onSample(ident: Int, raw: ByteArray) {
        if (phase != Phase.RECORDING || !armed) return
        samples[step].getOrPut(ident) { ArrayList() }.add(rawInt(raw))
    }

    @Synchronized fun result() = RoutineResult(routine, startedIso, demo, defs, samples.map { it.toMap() })
}

/** Reads every ID in a range once, to see which ones the ECU answers. */
class ScanRun(val ids: List<Int>, private val chunk: Int = 8) {
    @Volatile var next = 0; private set
    @Volatile var done = false; private set
    val found = java.util.concurrent.ConcurrentHashMap<Int, ByteArray>()

    val progress get() = if (ids.isEmpty()) 1.0 else next.toDouble() / ids.size

    /** The next batch to read, or null once every ID has been asked. */
    @Synchronized fun nextBatch(): List<SensorDef>? {
        if (next >= ids.size) { done = true; return null }
        val end = minOf(ids.size, next + chunk)
        val b = ids.subList(next, end).map { unknownDef(it) }
        next = end
        return b
    }

    fun onSample(ident: Int, raw: ByteArray) { found[ident] = raw }
}
