package com.progklb.ktm690.core

import kotlin.math.abs

/**
 * Spots the kinds of erratic behaviour a failing throttle sensor causes, as
 * the readings come in. Pure logic: the same detector runs live while riding
 * and again over a saved session ("Re-check flags" in the log viewer).
 *
 * Sensor keys are the ones from the ID table: "apad", "thad", "rpm".
 */
enum class FlagKind(val title: String) {
    TPS_DROPOUT("Throttle sensor out of range"),
    TPS_SPIKE("Throttle sensor spike"),
    DIVERGENCE("Grip and valve disagree"),
    RPM_DROP("RPM drop"),
}

data class Flag(val tMs: Long, val kind: FlagKind, val sensor: String, val message: String)

data class FlagConfig(
    /** Grip sensor voltage fully closed / fully open (measured on the bike 2026-12-03). */
    val apadClosedV: Double = 0.72,
    val apadOpenV: Double = 4.06,
    /** Throttle valve sensor voltage closed (key on, engine off) / fully open. */
    val thadClosedV: Double = 0.65,
    val thadOpenV: Double = 3.73,
    /** Below or above these, a throttle sensor reading counts as a dropout or short. */
    val lowV: Double = 0.30,
    val highV: Double = 4.80,
    /** A jump this big that comes straight back, while the other sensor stays put. */
    val spikeV: Double = 0.8,
    val spikeWindowMs: Long = 700,
    /** Grip and valve positions further apart than this, for at least the hold time. */
    val divergencePct: Double = 25.0,
    val divergenceHoldMs: Long = 500,
    /** RPM falling by this much within the window, from above rpmMin, with the grip held steady. */
    val rpmDrop: Double = 800.0,
    val rpmWindowMs: Long = 700,
    val rpmMin: Double = 1500.0,
    val steadyGripPct: Double = 10.0,
) {
    fun apadPct(v: Double) = (v - apadClosedV) / (apadOpenV - apadClosedV) * 100
    fun thadPct(v: Double) = (v - thadClosedV) / (thadOpenV - thadClosedV) * 100
}

class FlagDetector(val cfg: FlagConfig = FlagConfig()) {
    private class Sample(val t: Long, val v: Double)

    private val history = HashMap<String, ArrayDeque<Sample>>()
    private val outOfRange = HashSet<String>()
    private var divergeSince: Long? = null
    private var divergeArmed = true
    private var lastRpmFlag = Long.MIN_VALUE / 2

    private fun hist(key: String) = history.getOrPut(key) { ArrayDeque() }

    private fun keepSince(key: String, t: Long) {
        val h = hist(key)
        while (h.size > 3 && h.first().t < t) h.removeFirst()
    }

    fun onSample(key: String, tMs: Long, value: Double): List<Flag> {
        if (key != "apad" && key != "thad" && key != "rpm") return emptyList()
        val out = ArrayList<Flag>(1)
        val h = hist(key)
        h.addLast(Sample(tMs, value))
        keepSince(key, tMs - 3000)
        if (key == "rpm") rpm(tMs, value, out) else {
            tps(key, tMs, value, out)
            divergence(tMs, out)
        }
        return out
    }

    private fun label(key: String) = key.uppercase()

    private fun tps(key: String, t: Long, v: Double, out: MutableList<Flag>) {
        val bad = v < cfg.lowV || v > cfg.highV
        if (bad && outOfRange.add(key)) {
            out += Flag(t, FlagKind.TPS_DROPOUT, key,
                "%s read %.2f V (normal range %.2f to %.2f V)".format(label(key), v, cfg.lowV, cfg.highV))
        } else if (!bad) {
            outOfRange.remove(key)
        }
        // Spike: up then straight back down (or down then up) on the last three readings.
        val h = hist(key)
        if (h.size < 3) return
        val s2 = h[h.size - 1]; val s1 = h[h.size - 2]; val s0 = h[h.size - 3]
        val d1 = s1.v - s0.v
        val d2 = s2.v - s1.v
        if (abs(d1) < cfg.spikeV || abs(d2) < cfg.spikeV || (d1 > 0) == (d2 > 0)) return
        if (s2.t - s0.t > cfg.spikeWindowMs) return
        if (s1.v < cfg.lowV || s1.v > cfg.highV) return // already flagged as out of range
        val partner = if (key == "thad") "apad" else "thad"
        val p = history[partner]?.filter { it.t in (s0.t - 150)..(s2.t + 150) }.orEmpty()
        val partnerNote: String
        if (p.isNotEmpty()) {
            val moved = p.maxOf { it.v } - p.minOf { it.v }
            if (moved >= cfg.spikeV / 2) return // the other sensor moved too: a real throttle blip
            partnerNote = "while ${label(partner)} stayed at %.2f V".format(p.last().v)
        } else {
            partnerNote = "(${label(partner)} not logged)"
        }
        out += Flag(s1.t, FlagKind.TPS_SPIKE, key,
            "%s jumped %.2f → %.2f → %.2f V in %d ms %s".format(label(key), s0.v, s1.v, s2.v, s2.t - s0.t, partnerNote))
    }

    private fun divergence(t: Long, out: MutableList<Flag>) {
        val a = history["apad"]?.lastOrNull() ?: return
        val th = history["thad"]?.lastOrNull() ?: return
        if (abs(a.t - th.t) > 600) return
        val ap = cfg.apadPct(a.v)
        val tp = cfg.thadPct(th.v)
        val diff = abs(ap - tp)
        if (diff > cfg.divergencePct) {
            val since = divergeSince ?: t.also { divergeSince = it }
            if (divergeArmed && t - since >= cfg.divergenceHoldMs) {
                divergeArmed = false
                out += Flag(since, FlagKind.DIVERGENCE, "thad",
                    "Grip %.0f%% but valve %.0f%% for %.1f s".format(ap, tp, (t - since) / 1000.0))
            }
        } else {
            divergeSince = null
            if (diff < cfg.divergencePct / 2) divergeArmed = true
        }
    }

    private fun rpm(t: Long, v: Double, out: MutableList<Flag>) {
        val window = hist("rpm").filter { it.t >= t - cfg.rpmWindowMs }
        val peak = window.maxByOrNull { it.v } ?: return
        if (peak.v < cfg.rpmMin || peak.v - v < cfg.rpmDrop) return
        if (t - lastRpmFlag < 2000) return
        val grip = history["apad"]
        val note: String
        if (grip != null && grip.isNotEmpty()) {
            // The most open the grip was from a little before the peak until now.
            val recent = grip.filter { it.t >= peak.t - cfg.rpmWindowMs }.ifEmpty { listOf(grip.last()) }
            val now = grip.last()
            val closed = cfg.apadPct(recent.maxOf { it.v }) - cfg.apadPct(now.v)
            if (closed > cfg.steadyGripPct) return // rider closed the throttle: normal
            note = "with the grip steady at %.0f%%".format(cfg.apadPct(now.v))
        } else {
            note = "(grip not logged)"
        }
        lastRpmFlag = t
        out += Flag(peak.t, FlagKind.RPM_DROP, "rpm",
            "RPM fell %.0f → %.0f in %.1f s %s".format(peak.v, v, (t - peak.t) / 1000.0, note))
    }
}
