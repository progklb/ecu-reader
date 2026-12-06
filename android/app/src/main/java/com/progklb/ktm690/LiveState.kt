package com.progklb.ktm690

import com.progklb.ktm690.core.EventType
import com.progklb.ktm690.core.LinkStatus
import com.progklb.ktm690.core.SessionEvent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** A fixed-size ring of (time, value) samples for the live graphs. */
class Ring(private val cap: Int = 6000) {
    private val t = DoubleArray(cap)
    private val v = DoubleArray(cap)
    private var start = 0
    private var n = 0

    @Synchronized fun add(ts: Double, value: Double) {
        val i = (start + n) % cap
        t[i] = ts; v[i] = value
        if (n < cap) n++ else start = (start + 1) % cap
    }

    /** Copies of the samples at or after [from]. */
    @Synchronized fun since(from: Double): Pair<DoubleArray, DoubleArray> {
        var first = n
        for (k in 0 until n) if (t[(start + k) % cap] >= from) { first = k; break }
        val m = n - first
        val ot = DoubleArray(m); val ov = DoubleArray(m)
        for (k in 0 until m) { val i = (start + first + k) % cap; ot[k] = t[i]; ov[k] = v[i] }
        return ot to ov
    }
}

class SensorStat(@Volatile var value: Double, @Volatile var min: Double, @Volatile var max: Double, @Volatile var count: Int,
                 /** When it was last read, by SystemClock.elapsedRealtime(). */
                 @Volatile var at: Long = android.os.SystemClock.elapsedRealtime()) {
    /** Seconds since this sensor was last read. */
    fun ageS(): Double = (android.os.SystemClock.elapsedRealtime() - at) / 1000.0
}

data class LinkInfo(
    val status: LinkStatus = LinkStatus.IDLE,
    val message: String = "Not running",
    val running: Boolean = false,
    val demo: Boolean = false,
    val sessionId: String? = null,
    val quick: Boolean = false,
    val adapter: String = "",
)

/**
 * What the dashboard shows, filled by the logging service. The UI redraws on
 * a 10 Hz timer from these, so readings can come in as fast as they like.
 */
class LiveState {
    private val _link = MutableStateFlow(LinkInfo())
    val link: StateFlow<LinkInfo> = _link

    /** Seconds since logging started, by the phone's elapsed clock. */
    @Volatile var startedAtMs = 0L
    @Volatile var version = 0L
        private set

    val rings = HashMap<String, Ring>()
    val stats = HashMap<String, SensorStat>()
    private val _events = ArrayList<SessionEvent>()
    private val _messages = ArrayList<String>()
    private val readTimes = ArrayDeque<Long>()
    @Volatile var readsPerSec = 0.0
        private set
    @Volatile var msPerRead = 0.0
        private set
    @Volatile var markerCount = 0
    /** When any reading last came in (SystemClock.elapsedRealtime()), 0 before the first. */
    @Volatile var lastReadingAt = 0L
        private set

    /** Seconds since the last reading of any sensor, or null before the first one. */
    fun secondsSinceData(): Double? =
        if (lastReadingAt == 0L) null else (android.os.SystemClock.elapsedRealtime() - lastReadingAt) / 1000.0

    @Synchronized fun reset(demo: Boolean, sessionId: String, startedAt: Long) {
        rings.clear(); stats.clear(); _events.clear(); _messages.clear(); readTimes.clear()
        readsPerSec = 0.0; markerCount = 0; startedAtMs = startedAt; lastReadingAt = 0L
        _link.value = LinkInfo(LinkStatus.CONNECTING, "Starting...", running = true, demo = demo, sessionId = sessionId)
        version++
    }

    fun setLink(f: (LinkInfo) -> LinkInfo) { _link.value = f(_link.value); version++ }

    @Synchronized fun reading(key: String, tMs: Long, value: Double) {
        rings.getOrPut(key) { Ring() }.add(tMs / 1000.0, value)
        val s = stats[key]
        if (s == null) stats[key] = SensorStat(value, value, value, 1) else {
            s.value = value; s.count++; s.at = android.os.SystemClock.elapsedRealtime()
            if (value < s.min) s.min = value
            if (value > s.max) s.max = value
        }
        lastReadingAt = android.os.SystemClock.elapsedRealtime()
        readTimes.addLast(tMs)
        while (readTimes.isNotEmpty() && readTimes.first() < tMs - 3000) readTimes.removeFirst()
        if (readTimes.size > 1) {
            val span = (readTimes.last() - readTimes.first()).coerceAtLeast(1)
            readsPerSec = (readTimes.size - 1) * 1000.0 / span
            msPerRead = span.toDouble() / (readTimes.size - 1)
        }
        version++
    }

    @Synchronized fun event(e: SessionEvent) {
        _events.add(e)
        if (_events.size > 200) _events.removeAt(0)
        if (e.type == EventType.MARKER) markerCount++
        version++
    }

    @Synchronized fun message(m: String) {
        _messages.add(m)
        if (_messages.size > 4) _messages.removeAt(0)
        version++
    }

    @Synchronized fun events(): List<SessionEvent> = _events.toList()
    @Synchronized fun messages(): List<String> = _messages.toList()
    @Synchronized fun ring(key: String): Ring? = rings[key]
    @Synchronized fun stat(key: String): SensorStat? = stats[key]
}
