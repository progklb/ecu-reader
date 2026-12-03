package com.progklb.ktm690.core

/**
 * The logging loop: open a connection, read the planned sensors round and
 * round as fast as the bus allows, run the flag detector, and ride out
 * dropouts (ignition off, Bluetooth gone) by reconnecting with a back-off.
 * Stops for good only on a safety stop.
 */
enum class LinkStatus { IDLE, CONNECTING, LIVE, RECONNECTING, BLOCKED, STOPPED }

interface PollListener {
    fun onStatus(status: LinkStatus, message: String) {}
    fun onReading(def: SensorDef, tMs: Long, value: Double, raw: ByteArray) {}
    fun onFlag(flag: Flag) {}
    fun onMessage(message: String) {}
    fun onConnected(session: EcuSession) {}
}

class PollEngine(
    /** Opens the adapter and returns a session that is connected and unlocked. */
    private val open: () -> EcuSession,
    private val plan: () -> PollPlan,
    /** Milliseconds since logging started. */
    private val nowMs: () -> Long,
    private val listener: PollListener,
    private val detector: () -> FlagDetector?,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val maxBackoffMs: Long = 10_000,
) {
    @Volatile var stopRequested = false
    private val notSupported = HashMap<String, Int>()

    fun run() {
        var session: EcuSession? = null
        var cycle = 0L
        var backoff = 2000L
        try {
            while (!stopRequested) {
                try {
                    if (session == null) {
                        listener.onStatus(LinkStatus.CONNECTING, "Connecting to the adapter...")
                        session = open()
                        listener.onConnected(session)
                        listener.onStatus(LinkStatus.LIVE, if (session.quickActive) "Live (quick replies)" else "Live")
                        backoff = 2000
                    }
                    val batch = plan().batch(cycle++).filter { (notSupported[it.key] ?: 0) < 2 }
                    if (batch.isEmpty()) {
                        sleep(200) // the adapter keeps the ECU awake with its own keep-alive
                        continue
                    }
                    for (d in batch) {
                        if (stopRequested) break
                        readOne(session, d)
                    }
                } catch (e: SafetyViolation) {
                    listener.onStatus(LinkStatus.BLOCKED, "Safety stop: ${e.message}")
                    return
                } catch (e: InterruptedException) {
                    return
                } catch (e: Exception) {
                    if (stopRequested) break
                    val why = e.message ?: e.javaClass.simpleName
                    listener.onStatus(LinkStatus.RECONNECTING, "Lost the ECU ($why). Retrying in ${backoff / 1000} s...")
                    session?.let { s -> runCatching { s.close() } }
                    session = null
                    var waited = 0L
                    while (waited < backoff && !stopRequested) { sleep(200); waited += 200 }
                    backoff = minOf(backoff * 2, maxBackoffMs)
                }
            }
        } finally {
            session?.let { s -> runCatching { s.close() } }
            listener.onStatus(LinkStatus.STOPPED, "Stopped")
        }
    }

    private fun readOne(session: EcuSession, d: SensorDef) {
        try {
            val raw = session.read(d.ident)
            val v = d.decode(raw) ?: return
            val t = nowMs()
            listener.onReading(d, t, v, raw)
            detector()?.onSample(d.key, t, v)?.forEach { listener.onFlag(it) }
            notSupported.remove(d.key)
        } catch (e: NegativeResponse) {
            if (e.nrc == 0x31) {
                val n = (notSupported[d.key] ?: 0) + 1
                notSupported[d.key] = n
                if (n >= 2) listener.onMessage("${d.label} isn't available on this ECU (${e.message}); no longer reading it.")
            } else {
                listener.onMessage("${d.label}: ${e.message}")
            }
        } catch (e: KwpError) {
            if (e.message?.contains("No response") == true) throw e
            listener.onMessage("${d.label}: ${e.message}")
        }
    }
}
