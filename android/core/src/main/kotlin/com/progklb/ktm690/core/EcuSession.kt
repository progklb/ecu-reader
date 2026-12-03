package com.progklb.ktm690.core

/**
 * A ready-to-read connection to the KTM 690 EFI ECU, with automatic reconnect
 * and unlock. A port of ecureader/session.py.
 *
 * Known on Kev's 2008 690 (confirmed 2026-12-03): ECU 0xD5, tester 0xF5, fast
 * init at 10,400 baud, key bytes DA 8F, frames with a separate length byte
 * (header 80, the STN inserts the length), SecurityAccess 27 03 / 27 04 needed
 * before 0x22 reads.
 */
class UnlockFailed(message: String) : Exception(message)

const val KTM690_ECU = 0xD5
const val KTM690_TESTER = 0xF5

/**
 * One SecurityAccess exchange (seed, then the formula key). The ledger
 * enforces one per connection once the key is proven, and a permanent block
 * if the ECU ever rejects it.
 */
fun unlock(kwp: KwpClient, policy: SafetyPolicy, ecu: Int, say: (String) -> Unit): Boolean {
    policy.allowSecurityAccess = true
    try {
        val rsp = kwp.send(bytesOf(0x27, 0x03), retries = 1) // 67 03 XX YY -> [03, XX, YY]
        val seed = rsp.copyOfRange(1, rsp.size)
        say("Seed (27 03) -> ${seed.hex()}")
        if (seed.isNotEmpty() && seed.all { it.toInt() == 0 }) {
            say("Seed is zero: the ECU is already unlocked.")
            return true
        }
        val key = ktmKeihinKey(seed)
        say("Sending key 27 04 ${key.hex()}")
        try {
            kwp.send(bytesOf(0x27, 0x04) + key, retries = 1)
        } catch (e: Exception) {
            if (e is KwpError || e is AdapterError) policy.ledger.recordResult(ecu, false, e.message ?: "")
            throw e
        }
        policy.ledger.recordResult(ecu, true)
        say("Security access granted.")
        return true
    } catch (e: Exception) {
        if (e !is KwpError && e !is AdapterError && e !is SafetyViolation && e !is IllegalArgumentException) throw e
        say("Security access failed: ${e.message}.")
        return false
    } finally {
        policy.allowSecurityAccess = false
    }
}

class EcuSession(
    transport: Transport,
    ledger: SecurityLedger,
    private val log: (String) -> Unit = {},
    private val say: (String) -> Unit = {},
    val ecu: Int = KTM690_ECU,
    tester: Int = KTM690_TESTER,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Ask the adapter to return as soon as one reply is in (see [ElmAdapter.request]). */
    val quickReplies: Boolean = true,
    /** Never reconnect faster than this (the Python tools use 2 s). */
    private val reconnectGapMs: Long = 2000,
) {
    val policy = SafetyPolicy(ledger)
    val adapter = ElmAdapter(transport, policy, log, tester, sleep)
    val kwp = KwpClient(adapter)
    var info: Map<String, String> = emptyMap()
        private set
    var reconnects = -1
        private set
    private var lastConnect = Long.MIN_VALUE / 2

    /** Whether quick replies are in use on this connection. */
    var quickActive = false
        private set
    private var quickMisses = 0

    fun setup(): Map<String, String> {
        info = adapter.setup()
        if (info["elm"].isNullOrBlank() && info["stn"].isNullOrBlank()) {
            throw AdapterError("The adapter isn't answering (asleep, or held by another device).")
        }
        return info
    }

    fun connect() {
        val wait = reconnectGapMs - (nowMs() - lastConnect)
        if (wait > 0) sleep(wait)
        lastConnect = nowMs()
        reconnects++
        var ok = false
        for (i in 0 until 3) {
            adapter.setTarget(ecu)
            if (adapter.fastInit()) { ok = true; break }
            sleep(500)
        }
        if (!ok) throw AdapterError("ECU 0x%02X did not answer fast init".format(ecu))
        adapter.setMode(Framing.LENBYTE)
        if (!unlock(kwp, policy, ecu, say)) {
            val blocked = policy.ledger.blockedReason(ecu)
            throw if (blocked != null) SafetyViolation("Security access is blocked for good: $blocked")
            else UnlockFailed("Could not unlock the ECU.")
        }
        quickActive = quickReplies
        quickMisses = 0
    }

    private fun readOnce(ident: Int): ByteArray {
        if (!quickActive) return kwp.readCommonId(ident)
        try {
            val r = kwp.readCommonId(ident, expectOne = true)
            quickMisses = 0
            return r
        } catch (e: NegativeResponse) {
            throw e
        } catch (e: Exception) {
            if (e !is KwpError && e !is AdapterError) throw e
            log("## quick read of %04X failed (%s); trying a plain read".format(ident, e.message))
        }
        val r = kwp.readCommonId(ident) // a failure here means the link really dropped
        if (++quickMisses >= 3) {
            quickActive = false
            say("Quick replies didn't work with this adapter; using plain reads on this connection.")
        }
        return r
    }

    /** 0x22 read; reconnects once if the session has dropped. */
    fun read(ident: Int): ByteArray {
        try {
            return readOnce(ident)
        } catch (e: NegativeResponse) {
            if (e.nrc != 0x33) throw e
        } catch (e: KwpError) {
            if (e.message?.contains("No response") != true) throw e
        } catch (e: AdapterError) {
            // fall through to reconnect
        }
        say("Connection dropped; reconnecting...")
        connect()
        return readOnce(ident)
    }

    fun close() {
        try { kwp.stopCommunication() } catch (_: Exception) {}
        try { adapter.close() } catch (_: Exception) {}
    }
}
