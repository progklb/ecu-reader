package com.progklb.ktm690.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.Writer

/**
 * Saved sessions. Each session is two files in the sessions folder:
 *
 *  - `<id>.csv`: one line per reading, in the order they were read, with the
 *    exact time of each read. Markers and flags are lines too.
 *  - `<id>.json`: a summary (start time, sensors, counts, adapter).
 *
 * The CSV columns are `time_s,key,label,value,unit,raw,note`. Events use the
 * key `#marker` or `#flag:<KIND>` and carry their text in `note`.
 */
const val CSV_HEADER = "time_s,key,label,value,unit,raw,note"

private fun csvQuote(s: String) =
    if (s.any { it == ',' || it == '"' || it == '\n' }) "\"" + s.replace("\"", "\"\"").replace("\n", " ") + "\"" else s

/** Splits one CSV line, honouring double quotes. */
fun splitCsv(line: String): List<String> {
    val out = ArrayList<String>()
    val sb = StringBuilder()
    var q = false
    var i = 0
    while (i < line.length) {
        val c = line[i]
        when {
            q && c == '"' && i + 1 < line.length && line[i + 1] == '"' -> { sb.append('"'); i++ }
            c == '"' -> q = !q
            c == ',' && !q -> { out += sb.toString(); sb.clear() }
            else -> sb.append(c)
        }
        i++
    }
    out += sb.toString()
    return out
}

data class SessionMeta(
    val id: String,
    val startedIso: String,
    val startedEpochMs: Long,
    val demo: Boolean,
    var durationS: Double = 0.0,
    var readings: Int = 0,
    var markers: Int = 0,
    var flags: Int = 0,
    var reconnects: Int = 0,
    var adapter: String = "",
    val sensors: LinkedHashMap<String, Pair<String, String>> = LinkedHashMap(), // key -> (label, unit)
    var finished: Boolean = false,
) {
    fun toJson(): String = JSONObject().apply {
        put("id", id); put("started", startedIso); put("started_epoch_ms", startedEpochMs)
        put("demo", demo); put("duration_s", durationS); put("readings", readings)
        put("markers", markers); put("flags", flags); put("reconnects", reconnects)
        put("adapter", adapter); put("finished", finished)
        put("sensors", JSONArray().apply {
            sensors.forEach { (k, v) -> put(JSONObject().put("key", k).put("label", v.first).put("unit", v.second)) }
        })
    }.toString(2)

    companion object {
        fun fromJson(text: String): SessionMeta {
            val o = JSONObject(text)
            val m = SessionMeta(
                o.getString("id"), o.optString("started"), o.optLong("started_epoch_ms"), o.optBoolean("demo"),
                o.optDouble("duration_s", 0.0), o.optInt("readings"), o.optInt("markers"), o.optInt("flags"),
                o.optInt("reconnects"), o.optString("adapter"), finished = o.optBoolean("finished"),
            )
            val a = o.optJSONArray("sensors") ?: JSONArray()
            for (i in 0 until a.length()) {
                val s = a.getJSONObject(i)
                m.sensors[s.getString("key")] = s.optString("label") to s.optString("unit")
            }
            return m
        }
    }
}

class SessionWriter(val dir: File, val meta: SessionMeta, private val flushEveryMs: Long = 1000) {
    val csvFile = File(dir, "${meta.id}.csv")
    val metaFile = File(dir, "${meta.id}.json")
    private val w: BufferedWriter
    private var lastFlush = 0L

    init {
        dir.mkdirs()
        w = csvFile.bufferedWriter()
        w.write("# KTM 690 logger session ${meta.id}, started ${meta.startedIso}${if (meta.demo) " (DEMO: simulated ECU)" else ""}\n")
        w.write(CSV_HEADER + "\n")
        writeMeta()
    }

    private fun t(ms: Long) = "%.3f".format(java.util.Locale.US, ms / 1000.0)

    @Synchronized
    fun reading(tMs: Long, def: SensorDef, value: Double, raw: ByteArray) {
        meta.sensors.getOrPut(def.key) { def.label to def.unit }
        meta.readings++
        meta.durationS = tMs / 1000.0
        w.write("${t(tMs)},${def.key},${csvQuote(def.label)},${"%.5g".format(java.util.Locale.US, value)},${def.unit},${raw.hex("")},\n")
        maybeFlush(tMs)
    }

    @Synchronized
    fun marker(tMs: Long, text: String) {
        meta.markers++
        w.write("${t(tMs)},#marker,MARKER,,,,${csvQuote(text)}\n")
        w.flush()
        writeMeta()
    }

    @Synchronized
    fun flag(f: Flag) {
        meta.flags++
        w.write("${t(f.tMs)},#flag:${f.kind.name},FLAG,,,,${csvQuote(f.kind.title + ": " + f.message)}\n")
        maybeFlush(f.tMs)
    }

    @Synchronized
    fun note(tMs: Long, text: String) {
        w.write("${t(tMs)},#note,NOTE,,,,${csvQuote(text)}\n")
    }

    private fun maybeFlush(tMs: Long) {
        if (tMs - lastFlush >= flushEveryMs) {
            lastFlush = tMs
            w.flush()
            writeMeta()
        }
    }

    @Synchronized
    fun writeMeta() {
        val tmp = File(dir, "${meta.id}.json.tmp")
        tmp.writeText(meta.toJson())
        tmp.renameTo(metaFile)
    }

    @Synchronized
    fun close() {
        meta.finished = true
        w.flush()
        w.close()
        writeMeta()
    }
}

class Series(val key: String, val label: String, val unit: String, val t: DoubleArray, val v: DoubleArray) {
    val size get() = t.size

    /** Index of the first sample at or after [x]. */
    fun lowerBound(x: Double): Int {
        var lo = 0
        var hi = t.size
        while (lo < hi) {
            val m = (lo + hi) ushr 1
            if (t[m] < x) lo = m + 1 else hi = m
        }
        return lo
    }

    /** The latest value at or before [x], or null. */
    fun valueAt(x: Double): Double? {
        val i = lowerBound(x)
        return when {
            i < t.size && t[i] == x -> v[i]
            i > 0 -> v[i - 1]
            else -> null
        }
    }
}

enum class EventType { MARKER, FLAG, NOTE }

data class SessionEvent(val tS: Double, val type: EventType, val kind: String, val text: String)

class SessionData(val series: Map<String, Series>, val events: List<SessionEvent>) {
    val endS: Double get() = maxOf(series.values.maxOfOrNull { if (it.size > 0) it.t.last() else 0.0 } ?: 0.0,
        events.maxOfOrNull { it.tS } ?: 0.0)
}

fun readSessionCsv(lines: Sequence<String>): SessionData {
    val ts = LinkedHashMap<String, ArrayList<Double>>()
    val vs = HashMap<String, ArrayList<Double>>()
    val labels = HashMap<String, Pair<String, String>>()
    val events = ArrayList<SessionEvent>()
    for (line in lines) {
        if (line.isBlank() || line.startsWith("#") || line.startsWith("time_s")) continue
        val c = splitCsv(line)
        if (c.size < 7) continue
        val t = c[0].toDoubleOrNull() ?: continue
        val key = c[1]
        when {
            key == "#marker" -> events += SessionEvent(t, EventType.MARKER, "MARKER", c[6])
            key.startsWith("#flag:") -> events += SessionEvent(t, EventType.FLAG, key.removePrefix("#flag:"), c[6])
            key == "#note" -> events += SessionEvent(t, EventType.NOTE, "NOTE", c[6])
            else -> {
                val v = c[3].toDoubleOrNull() ?: continue
                ts.getOrPut(key) { ArrayList() } += t
                vs.getOrPut(key) { ArrayList() } += v
                labels.getOrPut(key) { c[2] to c[4] }
            }
        }
    }
    val series = ts.mapValues { (k, t) ->
        Series(k, labels[k]!!.first, labels[k]!!.second, t.toDoubleArray(), vs[k]!!.toDoubleArray())
    }
    return SessionData(series, events.sortedBy { it.tS })
}

/** Re-runs the flag detector over a saved session (for new thresholds). */
fun recheckFlags(data: SessionData, cfg: FlagConfig): List<Flag> {
    val all = data.series.values.flatMap { s -> (0 until s.size).map { Triple(s.t[it], s.key, s.v[it]) } }
        .sortedBy { it.first }
    val det = FlagDetector(cfg)
    return all.flatMap { (t, k, v) -> det.onSample(k, (t * 1000).toLong(), v) }
}

/**
 * The same session with one row per poll cycle and one column per sensor,
 * like the Python live CSV. A new row starts whenever a sensor comes round
 * again. Markers and flags go in the last column of the row they fall in.
 */
fun writeWideCsv(lines: Sequence<String>, out: Writer) {
    class Row(var t: Double, var hasData: Boolean = false) {
        val values = HashMap<String, String>()
        val events = ArrayList<String>()
    }
    val rows = ArrayList<Row>()
    val columns = LinkedHashMap<String, String>()
    for (line in lines) {
        if (line.isBlank() || line.startsWith("#") || line.startsWith("time_s")) continue
        val c = splitCsv(line)
        if (c.size < 7) continue
        val t = c[0].toDoubleOrNull() ?: continue
        val key = c[1]
        if (key.startsWith("#")) {
            (rows.lastOrNull() ?: Row(t).also { rows += it }).events += c[6]
            continue
        }
        columns.getOrPut(key) { "${c[2]} (${c[4]})" }
        var cur = rows.lastOrNull()
        if (cur == null || cur.values.containsKey(key)) { cur = Row(t); rows += cur }
        // A row opened by an event before any reading takes the first reading's time.
        if (!cur.hasData) { cur.t = t; cur.hasData = true }
        cur.values[key] = c[3]
    }
    out.write("time_s," + columns.values.joinToString(",") { csvQuote(it) } + ",events\n")
    for (r in rows) {
        out.write("%.3f".format(java.util.Locale.US, r.t))
        for (k in columns.keys) { out.write(","); out.write(r.values[k] ?: "") }
        out.write(",")
        out.write(csvQuote(r.events.joinToString(" | ")))
        out.write("\n")
    }
    out.flush()
}
