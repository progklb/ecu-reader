package com.progklb.ktm690.core

/**
 * ELM327 / STN (OBDLink MX+) adapter for KWP2000 over K-line. A port of
 * ecureader/elm.py.
 *
 * The only way bytes reach the bike is [ElmAdapter.request], which runs every
 * payload through the [SafetyPolicy] first. AT/ST commands are limited to a
 * fixed allow-list, and the two that put bytes on the K-line by themselves
 * (ATWM wake-up message, ATFI StartCommunication) are checked too.
 */
interface Transport {
    fun write(data: ByteArray)
    fun readUntilPrompt(timeoutMs: Long): String
    fun close()
}

class AdapterError(message: String) : Exception(message)

private val AT_ALLOWED = listOf(
    "ATZ", "ATE0", "ATL0", "ATS1", "ATH1", "ATI", "ATRV", "ATDP",
    "STI", "STDI", "ATSP5", "ATIB10", "ATKW0", "ATKW", "ATAT1", "ATPC",
    "ATST[0-9A-F]{2}", "ATSW[0-9A-F]{2}",
    "ATSH8[0-3][0-9A-F]{4}",   // format + target + source
    "ATWM8[0-9A-F]{5,}",       // wake-up message, payload checked below
    "ATFI",                    // fast init + StartCommunication (0x81)
)
private val AT_RE = Regex("^(?:" + AT_ALLOWED.joinToString("|") + ")$")
private val HEX_LINE = Regex("^[0-9A-F]{2}( [0-9A-F]{2})*$")

val ADAPTER_ERRORS = listOf(
    "NO DATA", "?", "UNABLE TO CONNECT", "BUS INIT", "BUS ERROR", "STOPPED",
    "DATA ERROR", "FB ERROR", "BUFFER FULL", "LV RESET", "ERR",
)

enum class Framing {
    /** header 81, length in the format byte (most KWP ECUs) */
    FMT,
    /** header 80, the adapter inserts the length byte itself (what the 690 needs with the STN) */
    LENBYTE,
    /** header 80, we send the length byte as the first data byte */
    LENBYTE_TX,
}

fun isAllowedAdapterCommand(cmd: String) = AT_RE.matches(cmd.replace(" ", "").uppercase())

class ElmAdapter(
    private val t: Transport,
    val policy: SafetyPolicy,
    private val log: (String) -> Unit = {},
    var tester: Int = 0xF1,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) : KwpRequester {
    var ecu: Int? = null
        private set
    var mode = Framing.FMT
        private set

    private fun sendLine(line: String, timeoutMs: Long): List<String> {
        log("TX $line")
        t.write((line + "\r").toByteArray(Charsets.US_ASCII))
        val raw = t.readUntilPrompt(timeoutMs)
        val out = raw.replace("\n", "\r").split("\r")
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != ">" && it != line }
            .map { it.trimEnd('>').trim() }
            .filter { it.isNotEmpty() }
        out.forEach { log("RX $it") }
        return out
    }

    fun at(cmd: String, timeoutMs: Long = 2000): List<String> {
        val norm = cmd.replace(" ", "").uppercase()
        if (!AT_RE.matches(norm)) throw SafetyViolation("Adapter command '$cmd' is not on the allow-list")
        if (norm.startsWith("ATWM")) {
            val wm = hexToBytes(norm.substring(4))
            if (wm.size < 4) throw SafetyViolation("Wake-up message too short")
            // format, target, source, [length], payload: the payload must be allowed too
            val body = if (wm[0].u and 0x3F == 0) wm.copyOfRange(4, wm.size) else wm.copyOfRange(3, wm.size)
            policy.check(wm[1].u, body)
        }
        if (norm == "ATFI") {
            val target = ecu ?: throw AdapterError("Set a target with setTarget() before fast init")
            policy.check(target, bytesOf(0x81))
        }
        return sendLine(cmd, timeoutMs)
    }

    fun setup(): Map<String, String> {
        val info = LinkedHashMap<String, String>()
        at("ATZ", 3000)
        sleep(500)
        for (c in listOf("ATE0", "ATL0", "ATS1", "ATH1", "ATAT1")) at(c)
        info["elm"] = at("ATI").joinToString(" ")
        info["stn"] = at("STI").joinToString(" ")
        info["adapter_volts"] = at("ATRV").joinToString(" ")
        at("ATSP5")   // ISO 14230-4 KWP, fast init
        at("ATIB10")  // 10,400 baud
        at("ATKW0")   // don't reject the ECU for unusual key bytes
        return info
    }

    /** Header for fast init (StartCommunication always uses 81 tt ss 81). */
    fun setTarget(ecu: Int, tester: Int? = null, keepaliveMs: Int = 300) {
        if (tester != null) this.tester = tester
        this.ecu = ecu
        mode = Framing.FMT
        at("ATSH 81 %02X %02X".format(ecu, this.tester))
        // Keep-alive: TesterPresent 3E 01 to this ECU, sent by the adapter when idle.
        at("ATWM 82 %02X %02X 3E 01".format(ecu, this.tester))
        at("ATSW %02X".format((keepaliveMs / 20).coerceIn(1, 0xFF)))
    }

    /** Switch request framing after a successful init. */
    fun setMode(mode: Framing) {
        val e = ecu ?: throw AdapterError("No target ECU set")
        when (mode) {
            Framing.FMT -> {
                at("ATSH 81 %02X %02X".format(e, tester))
                at("ATWM 82 %02X %02X 3E 01".format(e, tester))
            }
            Framing.LENBYTE, Framing.LENBYTE_TX -> {
                at("ATSH 80 %02X %02X".format(e, tester))
                at("ATWM 80 %02X %02X 02 3E 01".format(e, tester))
            }
        }
        this.mode = mode
    }

    fun keywords(): String = at("ATKW").joinToString(" ")

    fun fastInit(): Boolean {
        val text = at("ATFI", 5000).joinToString(" ").uppercase()
        val ok = "OK" in text && "ERROR" !in text
        if (ok) policy.ledger.newConnection(ecu!!)
        return ok
    }

    fun close() {
        try {
            at("ATPC")
        } finally {
            t.close()
        }
    }

    /**
     * Sends one request. [expectOne] appends the ELM "number of responses"
     * digit (`22 00 00 1`), which makes the adapter return as soon as one reply
     * arrives instead of waiting out its timeout. It changes nothing on the
     * K-line: the adapter strips the digit before sending.
     */
    override fun request(payload: ByteArray, expectOne: Boolean): List<Frame> = request(payload, 2000, expectOne)

    fun request(payload: ByteArray, timeoutMs: Long, expectOne: Boolean = false): List<Frame> {
        val target = ecu ?: throw AdapterError("No target ECU set")
        policy.check(target, payload) // the choke point
        if (payload.size > 0x3F) throw AdapterError("Request too long")
        val wire = if (mode == Framing.LENBYTE_TX) byteArrayOf(payload.size.toByte()) + payload else payload
        val line = wire.hex() + if (expectOne) " 1" else ""
        val lines = sendLine(line, timeoutMs)
        val frames = ArrayList<Frame>()
        for (l in lines) {
            val up = l.uppercase()
            if (ADAPTER_ERRORS.any { up.startsWith(it) }) {
                if (up.startsWith("NO DATA")) return emptyList()
                throw AdapterError(l)
            }
            if (!HEX_LINE.matches(up)) continue
            val f = try {
                parseFrame(hexToBytes(up))
            } catch (e: KwpError) {
                log("!! ${e.message}"); continue
            }
            if (f.source != null && f.source != target) {
                log("!! ignoring frame from 0x%02X".format(f.source)); continue
            }
            if (f.checksumOk == false) {
                log("!! bad checksum, ignoring frame"); continue
            }
            frames.add(f)
        }
        return frames
    }
}
