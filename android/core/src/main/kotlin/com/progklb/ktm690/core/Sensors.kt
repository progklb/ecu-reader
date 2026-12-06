package com.progklb.ktm690.core

import org.json.JSONObject

/**
 * The data-ID table, read from the same JSON the Python tools use
 * (ecureader/data/ktm690_ids.json, copied into the app at build time).
 */
data class SensorDef(
    val key: String,
    val ident: Int,
    val label: String,
    val unit: String,
    val scale: Double,
    val offset: Double,
    val plausibleParked: ClosedFloatingPointRange<Double>?,
    /** shown by default in the Python live readout */
    val live: Boolean,
    /** non-empty when the ID was confirmed on Kev's bike */
    val confirmed: String,
    val note: String,
    /** For on/off switches: raw value -> word, such as 255 -> "down". */
    val states: Map<Int, String> = emptyMap(),
) {
    val isConfirmed get() = confirmed.isNotEmpty()
    val name get() = FRIENDLY_NAMES[key] ?: label
    val idHex get() = "0x%04X".format(ident)

    /** The switch position for [v], or null when this isn't a switch or the value has no name. */
    fun stateName(v: Double?): String? = v?.let { states[it.toInt()] }

    /** Big-endian unsigned of whatever length the ECU returns. */
    fun decode(raw: ByteArray): Double? {
        if (raw.isEmpty()) return null
        var v = 0L
        for (b in raw) v = (v shl 8) or b.u.toLong()
        return v * scale + offset
    }

    companion object {
        val FRIENDLY_NAMES = mapOf(
            "apad" to "Throttle grip sensor",
            "thad" to "Throttle valve sensor",
            "atp" to "Throttle position",
            "u0077" to "Unknown (grip flag?)",
            "rpm" to "Engine speed",
            "coolant_c" to "Coolant temperature",
            "coolant_v" to "Coolant sensor voltage",
            "battery_v" to "Battery voltage",
            "battery_raw" to "Battery, raw value",
            "iat_c" to "Intake air temperature",
            "iat_v" to "Intake air sensor voltage",
            "map" to "Manifold pressure",
            "map_v" to "Manifold pressure voltage",
            "thref" to "Throttle reference",
            "side_stand" to "Side stand switch",
            "side_stand_v" to "Side stand switch voltage",
            "clutch" to "Clutch switch",
            "gear" to "Neutral switch",
        )
    }
}

fun parseSensorTable(json: String): List<SensorDef> {
    val root = JSONObject(json)
    val ids = root.getJSONArray("ids")
    return (0 until ids.length()).map { i ->
        val e = ids.getJSONObject(i)
        val p = e.optJSONArray("plausible_parked")
        SensorDef(
            key = e.getString("key"),
            ident = e.getString("id").removePrefix("0x").toInt(16),
            label = e.getString("label"),
            unit = e.getString("unit"),
            scale = e.getDouble("scale"),
            offset = e.getDouble("offset"),
            plausibleParked = p?.let { it.getDouble(0)..it.getDouble(1) },
            live = e.optBoolean("live", false),
            confirmed = e.optString("confirmed", ""),
            note = e.optString("note", ""),
            states = e.optJSONObject("states")?.let { st -> st.keys().asSequence().associate { it.toInt() to st.getString(it) } }
                ?: emptyMap(),
        )
    }
}

/** How often a sensor is read while logging. */
enum class Rate { FAST, SLOW, OFF }

/**
 * Which sensors to read in which poll cycle. Fast sensors are read every
 * cycle; slow ones are spread out so that each is read about every
 * [slowEvery] cycles, which keeps the fast sensors fast.
 */
class PollPlan(val fast: List<SensorDef>, val slow: List<SensorDef>, val slowEvery: Int = 8) {
    val isEmpty get() = fast.isEmpty() && slow.isEmpty()

    fun batch(cycle: Long): List<SensorDef> {
        if (slow.isEmpty()) return fast
        if (fast.isEmpty()) return slow
        // One slow sensor per cycle at most, round robin, so the gap between
        // fast reads stays even.
        val period = maxOf(1, slowEvery / slow.size)
        if (cycle % period != 0L) return fast
        val s = slow[((cycle / period) % slow.size).toInt()]
        return fast + s
    }

    companion object {
        fun of(sensors: List<SensorDef>, rates: Map<String, Rate>, slowEvery: Int = 8) = PollPlan(
            sensors.filter { rates[it.key] == Rate.FAST },
            sensors.filter { rates[it.key] == Rate.SLOW },
            slowEvery,
        )

        /** APAD, THAD and RPM fast; coolant and battery slow. */
        val DEFAULT_RATES = mapOf(
            "apad" to Rate.FAST, "thad" to Rate.FAST, "rpm" to Rate.FAST,
            "coolant_c" to Rate.SLOW, "battery_v" to Rate.SLOW,
        )
    }
}
