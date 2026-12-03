package com.progklb.ktm690

import android.content.Context
import com.progklb.ktm690.core.FlagConfig
import com.progklb.ktm690.core.PollPlan
import com.progklb.ktm690.core.Rate
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject

data class Settings(
    val deviceAddress: String? = null,
    val deviceName: String? = null,
    /** Use the simulated ECU instead of the bike. */
    val demo: Boolean = false,
    /** Ask the adapter to answer as soon as one reply is in (about 3x faster). */
    val quickReplies: Boolean = true,
    val keepScreenOn: Boolean = true,
    val rates: Map<String, Rate> = PollPlan.DEFAULT_RATES,
    /** Each slow sensor is read about once every this many cycles. */
    val slowEvery: Int = 8,
    val windowS: Int = 20,
    val flagsOn: Boolean = true,
    val flags: FlagConfig = FlagConfig(),
)

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(load())
    val flow: StateFlow<Settings> = state
    val value: Settings get() = state.value

    fun update(f: (Settings) -> Settings) {
        val s = f(state.value)
        state.value = s
        sp.edit().putString("json", toJson(s)).apply()
    }

    private fun load(): Settings = sp.getString("json", null)?.let { runCatching { fromJson(it) }.getOrNull() } ?: Settings()

    private fun toJson(s: Settings) = JSONObject().apply {
        put("deviceAddress", s.deviceAddress); put("deviceName", s.deviceName)
        put("demo", s.demo); put("quickReplies", s.quickReplies); put("keepScreenOn", s.keepScreenOn)
        put("rates", JSONObject(s.rates.mapValues { it.value.name }))
        put("slowEvery", s.slowEvery); put("windowS", s.windowS); put("flagsOn", s.flagsOn)
        val f = s.flags
        put("flags", JSONObject().apply {
            put("apadClosedV", f.apadClosedV); put("apadOpenV", f.apadOpenV)
            put("thadClosedV", f.thadClosedV); put("thadOpenV", f.thadOpenV)
            put("lowV", f.lowV); put("highV", f.highV); put("spikeV", f.spikeV)
            put("divergencePct", f.divergencePct); put("divergenceHoldMs", f.divergenceHoldMs)
            put("rpmDrop", f.rpmDrop); put("rpmMin", f.rpmMin); put("steadyGripPct", f.steadyGripPct)
        })
    }.toString()

    private fun fromJson(text: String): Settings {
        val o = JSONObject(text)
        val d = Settings()
        val r = o.optJSONObject("rates")
        val rates = r?.keys()?.asSequence()?.associateWith { k -> runCatching { Rate.valueOf(r.getString(k)) }.getOrDefault(Rate.OFF) }
        val f = o.optJSONObject("flags")
        val df = FlagConfig()
        val flags = if (f == null) df else df.copy(
            apadClosedV = f.optDouble("apadClosedV", df.apadClosedV), apadOpenV = f.optDouble("apadOpenV", df.apadOpenV),
            thadClosedV = f.optDouble("thadClosedV", df.thadClosedV), thadOpenV = f.optDouble("thadOpenV", df.thadOpenV),
            lowV = f.optDouble("lowV", df.lowV), highV = f.optDouble("highV", df.highV), spikeV = f.optDouble("spikeV", df.spikeV),
            divergencePct = f.optDouble("divergencePct", df.divergencePct),
            divergenceHoldMs = f.optLong("divergenceHoldMs", df.divergenceHoldMs),
            rpmDrop = f.optDouble("rpmDrop", df.rpmDrop), rpmMin = f.optDouble("rpmMin", df.rpmMin),
            steadyGripPct = f.optDouble("steadyGripPct", df.steadyGripPct),
        )
        return Settings(
            deviceAddress = o.optString("deviceAddress").takeIf { it.isNotEmpty() && it != "null" },
            deviceName = o.optString("deviceName").takeIf { it.isNotEmpty() && it != "null" },
            demo = o.optBoolean("demo", d.demo),
            quickReplies = o.optBoolean("quickReplies", d.quickReplies),
            keepScreenOn = o.optBoolean("keepScreenOn", d.keepScreenOn),
            rates = rates ?: d.rates,
            slowEvery = o.optInt("slowEvery", d.slowEvery),
            windowS = o.optInt("windowS", d.windowS),
            flagsOn = o.optBoolean("flagsOn", d.flagsOn),
            flags = flags,
        )
    }
}
