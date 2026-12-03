package com.progklb.ktm690.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.StringWriter
import java.nio.file.Files

class FlagsAndLogTest {
    /** Feeds APAD and THAD at 10 Hz from a function of time; returns the flags. */
    private fun ride(ms: Long, d: FlagDetector = FlagDetector(), f: (Long) -> Triple<Double, Double, Double?>): List<Flag> {
        val out = ArrayList<Flag>()
        var t = 0L
        while (t < ms) {
            val (a, th, rpm) = f(t)
            out += d.onSample("apad", t, a)
            out += d.onSample("thad", t + 30, th)
            if (rpm != null) out += d.onSample("rpm", t + 60, rpm)
            t += 100
        }
        return out
    }

    private fun apadAt(pct: Double) = 0.72 + pct / 100 * (4.06 - 0.72)
    private fun thadAt(pct: Double) = 0.65 + pct / 100 * (3.73 - 0.65)

    @Test fun healthyRideRaisesNoFlags() {
        val flags = ride(20_000) { t ->
            val pct = ((t / 50) % 100).toDouble() // slow sweeps
            Triple(apadAt(pct), thadAt(pct), 1500 + pct * 60)
        }
        assertEquals(emptyList<Flag>(), flags)
    }

    @Test fun throttleBlipIsNotASpike() {
        val flags = ride(3000) { t ->
            val pct = if (t in 1000L..1150L) 90.0 else 0.0
            Triple(apadAt(pct), thadAt(pct), null)
        }
        assertTrue(flags.none { it.kind == FlagKind.TPS_SPIKE })
    }

    @Test fun dropoutFlaggedOnce() {
        val flags = ride(3000) { t -> Triple(apadAt(30.0), if (t in 1000L..1500L) 0.02 else thadAt(30.0), null) }
        val drops = flags.filter { it.kind == FlagKind.TPS_DROPOUT }
        assertEquals(1, drops.size)
        assertEquals("thad", drops[0].sensor)
    }

    @Test fun spikeOnValveWhileGripSteady() {
        val flags = ride(3000) { t -> Triple(apadAt(20.0), if (t == 1000L) 3.5 else thadAt(20.0), null) }
        assertTrue(flags.any { it.kind == FlagKind.TPS_SPIKE && it.sensor == "thad" })
    }

    @Test fun divergenceNeedsToLast() {
        val short = ride(3000) { t -> Triple(apadAt(if (t in 1000L..1200L) 80.0 else 10.0), thadAt(10.0), null) }
        assertTrue(short.none { it.kind == FlagKind.DIVERGENCE })
        val long = ride(4000) { t -> Triple(apadAt(if (t in 1000L..2500L) 80.0 else 10.0), thadAt(10.0), null) }
        assertEquals(1, long.count { it.kind == FlagKind.DIVERGENCE })
    }

    @Test fun rpmDropWithSteadyGripIsFlaggedButRollingOffIsNot() {
        val stutter = ride(4000) { t -> Triple(apadAt(50.0), thadAt(50.0), if (t in 2000L..2400L) 3500.0 else 5000.0) }
        assertEquals(1, stutter.count { it.kind == FlagKind.RPM_DROP })
        val rollOff = ride(4000) { t ->
            val pct = if (t >= 2000) 0.0 else 50.0
            Triple(apadAt(pct), thadAt(pct), if (t >= 2100) 2000.0 else 5000.0)
        }
        assertTrue(rollOff.toString(), rollOff.none { it.kind == FlagKind.RPM_DROP })
    }

    private val defs by lazy { parseSensorTable(File(System.getProperty("idTable")).readText()).associateBy { it.key } }

    @Test fun sessionFilesRoundTripAndExportWide() {
        val dir = Files.createTempDirectory("sessions").toFile()
        val meta = SessionMeta("20261203-221500", "2026-12-03T22:15:00", 0L, demo = true)
        val w = SessionWriter(dir, meta)
        var t = 0L
        repeat(5) {
            w.reading(t, defs["apad"]!!, 0.72, bytesOf(0, 0x93)); t += 70
            w.reading(t, defs["thad"]!!, 0.65, bytesOf(0, 0x85)); t += 70
            w.reading(t, defs["rpm"]!!, 1500.0, bytesOf(0x17, 0x70)); t += 70
        }
        w.marker(500, "Marker 1, \"stutter\"")
        w.flag(Flag(600, FlagKind.DIVERGENCE, "thad", "Grip 40% but valve 5%"))
        w.close()

        val m = SessionMeta.fromJson(File(dir, "20261203-221500.json").readText())
        assertEquals(15, m.readings); assertEquals(1, m.markers); assertEquals(1, m.flags); assertTrue(m.finished)
        assertEquals(listOf("apad", "thad", "rpm"), m.sensors.keys.toList())

        val data = readSessionCsv(w.csvFile.readLines().asSequence())
        assertEquals(5, data.series["thad"]!!.size)
        assertEquals(0.65, data.series["thad"]!!.v[0], 1e-9)
        assertEquals(2, data.events.size)
        assertEquals("Marker 1, \"stutter\"", data.events[0].text)
        assertEquals(1500.0, data.series["rpm"]!!.valueAt(0.5)!!, 1e-9)

        val sw = StringWriter()
        writeWideCsv(w.csvFile.readLines().asSequence(), sw)
        val rows = sw.toString().trim().lines()
        assertEquals("time_s,APAD (V),THAD (V),NE (rpm),events", rows[0])
        assertEquals(6, rows.size) // header + 5 cycles
        assertTrue(rows.any { it.contains("Marker 1") && it.contains("Grip and valve disagree") })
    }

    @Test fun recheckFindsFlagsInASavedSession() {
        val dir = Files.createTempDirectory("sessions").toFile()
        val w = SessionWriter(dir, SessionMeta("x", "", 0L, demo = true))
        var t = 0L
        while (t < 4000) {
            w.reading(t, defs["apad"]!!, apadAt(if (t in 1000L..2500L) 80.0 else 10.0), ByteArray(2))
            w.reading(t + 30, defs["thad"]!!, thadAt(10.0), ByteArray(2))
            t += 100
        }
        w.close()
        val data = readSessionCsv(w.csvFile.readLines().asSequence())
        assertEquals(1, recheckFlags(data, FlagConfig()).count { it.kind == FlagKind.DIVERGENCE })
        assertEquals(0, recheckFlags(data, FlagConfig(divergencePct = 90.0)).size)
    }
}
