package com.progklb.ktm690.core

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * A simulated OBDLink MX+ with a fake 2008 690 ECU behind it, for tests and
 * the app's demo mode. Protocol behaviour follows ecureader/sim.py: the ECU
 * sits at 0xD5, only answers frames with a separate length byte, needs
 * SecurityAccess 27 03 / 27 04 before 0x22 reads, and drops the session on
 * 0x82. The values come from a small riding model (grip, valve, RPM, warming
 * coolant) instead of fixed numbers, and [faults] injects the problems the
 * app is meant to catch.
 */
class SimEcu(
    val ecu: Int = KTM690_ECU,
    var requireSecurity: Boolean = true,
    val longFormOnly: Boolean = true,
    val elmInsertsLen: Boolean = true,
    /** Accept the "expect one reply" digit after a request (STN chips do). */
    val supportsQuickReplies: Boolean = true,
    /** Simulated time in ms; tests drive it, the demo uses the real clock. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Pause before each bus reply, like a real adapter. 0 in tests. */
    private val replyDelay: (quick: Boolean) -> Long = { 0 },
    private val sleep: (Long) -> Unit = { if (it > 0) Thread.sleep(it) },
    val faults: Boolean = false,
    seed: Int = 690,
) : Transport {
    var hdrFmt = 0x81
    var target: Int? = null
    var tester = 0xF1
    var inited = false
    var unlocked = false
    var acceptKey = true
    /** Every KWP payload that "reached the bike". */
    val wire = ArrayList<ByteArray>()
    private var out = ""
    private val rnd = Random(seed)
    private var seedBytes = bytesOf(0x12, 0x34)
    private val t0 = clock()

    /** Fixed overrides by ID (raw bytes), checked before the model. */
    val overrides: MutableMap<Int, ByteArray> = java.util.concurrent.ConcurrentHashMap()

    /** Answers for IDs the model doesn't cover (demo mode fills it from the bike's scan). */
    val fallback: MutableMap<Int, ByteArray> = java.util.concurrent.ConcurrentHashMap()

    override fun write(data: ByteArray) {
        val line = data.toString(Charsets.US_ASCII).trim()
        val cmd = line.replace(" ", "").uppercase()
        val lines = if (cmd.startsWith("AT") || cmd.startsWith("ST")) at(cmd) else kwpLine(line)
        out = lines.joinToString("\r") + "\r\r>"
    }

    override fun readUntilPrompt(timeoutMs: Long): String {
        val o = out
        out = ""
        return o
    }

    override fun close() {}

    private fun reply(payload: ByteArray) = buildFrame(tester, ecu, payload, longForm = longFormOnly).hex()

    private fun at(cmd: String): List<String> = when {
        cmd == "ATZ" -> listOf("", "ELM327 v1.4b")
        cmd == "ATI" -> listOf("ELM327 v1.4b")
        cmd == "STI" -> listOf("STN2255 v5.12.4 (simulated)")
        cmd == "ATRV" -> listOf("%.1fV".format(battery()))
        cmd.startsWith("ATSH") -> {
            val h = hexToBytes(cmd.substring(4))
            if (h[1].u != target || h[2].u != tester) inited = false
            hdrFmt = h[0].u; target = h[1].u; tester = h[2].u
            listOf("OK")
        }
        cmd == "ATKW" -> listOf(if (longFormOnly) "1:DA 2:8F" else "1:E9 2:8F")
        cmd == "ATFI" -> {
            if (target == ecu && hdrFmt == 0x81) {
                wire.add(bytesOf(0x81))
                inited = true
                unlocked = false
                listOf("BUS INIT: ...OK")
            } else listOf("BUS INIT: ...ERROR")
        }
        else -> listOf("OK")
    }

    private fun kwpLine(lineIn: String): List<String> {
        var line = lineIn.trim()
        var quick = false
        val parts = line.split(" ")
        if (parts.last().length == 1) {
            if (!supportsQuickReplies) return listOf("?")
            quick = true
            line = parts.dropLast(1).joinToString(" ")
        }
        sleep(replyDelay(quick))
        val bytes = hexToBytes(line)
        // What the ECU actually receives after the adapter frames it.
        val longForm: Boolean
        val p: ByteArray
        if (hdrFmt and 0x3F != 0) {
            longForm = false; p = bytes
        } else if (elmInsertsLen) {
            longForm = true; p = bytes
        } else {
            longForm = true
            if (bytes.isEmpty() || bytes[0].u != bytes.size - 1) return listOf("NO DATA")
            p = bytes.copyOfRange(1, bytes.size)
        }
        wire.add(p)
        if (target != ecu || !inited) return listOf("NO DATA")
        if (longFormOnly && !longForm) return listOf("NO DATA")
        return when (p[0].u) {
            0x22 -> {
                if (requireSecurity && !unlocked) return listOf(reply(bytesOf(0x7F, 0x22, 0x33)))
                val ident = (p[1].u shl 8) or p[2].u
                val v = value(ident) ?: return listOf(reply(bytesOf(0x7F, 0x22, 0x31)))
                listOf(reply(bytesOf(0x62, p[1].u, p[2].u) + v))
            }
            0x1A -> listOf(reply(bytesOf(0x5A, p[1].u) + "SIM690".toByteArray()))
            0x10 -> listOf(reply(bytesOf(0x50, p[1].u)))
            0x3E -> listOf(reply(bytesOf(0x7E, 0x01)))
            0x82 -> { inited = false; listOf(reply(bytesOf(0xC2))) }
            0x27 -> when {
                p[1].u == 0x03 -> {
                    seedBytes = bytesOf(rnd.nextInt(1, 256), rnd.nextInt(256))
                    listOf(reply(bytesOf(0x67, 0x03) + seedBytes))
                }
                p[1].u == 0x04 && acceptKey && p.copyOfRange(2, p.size).contentEquals(ktmKeihinKey(seedBytes)) -> {
                    unlocked = true
                    listOf(reply(bytesOf(0x67, 0x04)))
                }
                else -> listOf(reply(bytesOf(0x7F, 0x27, 0x35)))
            }
            else -> listOf(reply(bytesOf(0x7F, p[0].u, 0x11)))
        }
    }

    // ---- the riding model ------------------------------------------------

    private fun seconds() = (clock() - t0) / 1000.0

    /** Grip position 0..1: a made-up ride of accelerations, cruising and stops. */
    fun grip(s: Double): Double {
        val cycle = s % 40.0
        val base = when {
            cycle < 4 -> 0.0                              // idling at a stop
            cycle < 7 -> (cycle - 4) / 3 * 0.7            // pulling away
            cycle < 9 -> 0.15                             // shift
            cycle < 18 -> 0.35 + 0.1 * sin(cycle)         // cruising
            cycle < 19 -> 0.95                            // a burst
            cycle < 26 -> 0.25 + 0.05 * sin(cycle * 2)
            cycle < 30 -> 0.05                            // rolling off
            else -> 0.45 + 0.25 * sin((cycle - 30) / 10 * 2 * PI)
        }
        return base.coerceIn(0.0, 1.0)
    }

    private fun valve(s: Double): Double {
        // The valve follows the grip about 80 ms behind, and opens a little at idle.
        val g = grip(s - 0.08)
        return max(g, 0.04)
    }

    private fun rpm(s: Double): Double {
        val g = grip(s - 0.25)
        var r = 1500 + g * 6500
        val cycle = s % 40.0
        if (cycle in 7.0..9.0) r -= 1200 * sin((cycle - 7) / 2 * PI) // gear change
        return max(0.0, r + sin(s * 7) * 40)
    }

    /** Which fault, if any, is active at [s] (repeats every 40 s, demo only). */
    fun faultAt(s: Double): String? {
        if (!faults) return null
        val c = s % 40.0
        return when {
            c in 12.0..12.5 -> "thad_dropout"
            c in 15.0..15.3 -> "thad_spike"
            c in 17.5..19.5 -> "stuck_valve"
            c in 33.0..33.8 -> "stutter"
            else -> null
        }
    }

    private fun battery() = 13.9 + sin(seconds() / 5) * 0.1

    private fun volts(v: Double) = (v / 5 * 1023).roundToInt().coerceIn(0, 1023)

    private fun two(v: Int) = bytesOf((v shr 8) and 0xFF, v and 0xFF)

    private fun value(ident: Int): ByteArray? {
        overrides[ident]?.let { return it }
        val s = seconds()
        val fault = faultAt(s)
        val noise = (rnd.nextDouble() - 0.5) * 0.01
        return when (ident) {
            0x0076 -> two(volts(0.72 + grip(s) * 3.34 + noise))                 // APAD
            0x0000 -> {                                                          // THAD
                val v = when (fault) {
                    "thad_dropout" -> 0.04
                    "thad_spike" -> 4.4
                    "stuck_valve" -> 0.65 + valve(s - (s % 40 - 17.5)) * 3.08
                    else -> 0.65 + valve(s) * 3.08 + noise
                }
                two(volts(v))
            }
            0x0001 -> two((7 + grip(s) * 245).roundToInt())                      // ATP
            0x0077 -> two(if (grip(s) > 0.95) 255 else 0)
            0x0100 -> {                                                          // NE, x0.25
                var r = rpm(s)
                if (fault == "stutter") r -= 1800 * sin((s % 40 - 33.0) / 0.8 * PI)
                two((max(0.0, r) / 0.25).roundToInt().coerceAtMost(0xFFFF))
            }
            0x0009 -> two((20 + 65 * (1 - exp(-s / 240))).roundToInt() + 40)     // TW
            0x0008 -> two(volts(3.16 - (1 - exp(-s / 240)) * 2.4))               // TWAD
            0x0007 -> two((battery() * 10).roundToInt())                         // VBAT
            0x0006 -> two(0x79)
            0x0011 -> two(59)                                                    // TA 19 C
            0x0010 -> two(volts(2.9))
            0x0003 -> two((350 + grip(s) * 620).roundToInt().let { min(it, 990) }) // PM1M
            0x0002 -> two(volts(1.0 + grip(s) * 2.5))
            0x0140 -> two(0x800D)
            else -> fallback[ident]
        }
    }
}
