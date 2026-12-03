package com.progklb.ktm690.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

class ProtocolTest {
    @Test fun frameRoundTrip() {
        val f = parseFrame(buildFrame(0xF1, 0x12, bytesOf(0x62, 0x01, 0x00, 0x0C, 0x80)))
        assertEquals(0xF1, f.target); assertEquals(0x12, f.source); assertEquals(true, f.checksumOk)
        assertArrayEquals(bytesOf(0x62, 0x01, 0x00, 0x0C, 0x80), f.data)
    }

    @Test fun parsesReal690Frames() {
        val init = parseFrame(hexToBytes("80F5D503C1DA8F77"))
        assertEquals(0xD5, init.source)
        assertArrayEquals(bytesOf(0xC1, 0xDA, 0x8F), init.data)
        assertEquals(true, init.checksumOk)
        // THAD read on the bike, 2026-12-03.
        val thad = parseFrame(hexToBytes("80 F5 D5 05 62 00 00 00 85 36"))
        assertEquals(true, thad.checksumOk)
        assertArrayEquals(bytesOf(0x62, 0x00, 0x00, 0x00, 0x85), thad.data)
        val neg = parseFrame(hexToBytes("80 F5 D5 03 7F 22 33 C1".replace(" C1", " " + "%02X".format(
            checksum(hexToBytes("80 F5 D5 03 7F 22 33"))))))
        assertTrue(neg.isNegative)
    }

    @Test fun sensorTableFromTheSharedJson() {
        val defs = parseSensorTable(File(System.getProperty("idTable")).readText())
        val by = defs.associateBy { it.key }
        assertEquals(0x0076, by["apad"]!!.ident)
        assertEquals(0x0000, by["thad"]!!.ident)
        assertEquals(0x0100, by["rpm"]!!.ident)
        assertEquals(0.65, by["thad"]!!.decode(bytesOf(0x00, 0x85))!!, 0.005) // 0.65 V closed
        assertEquals(0.72, by["apad"]!!.decode(bytesOf(0x00, 0x93))!!, 0.005)
        assertEquals(18.0, by["coolant_c"]!!.decode(bytesOf(0x00, 0x3A))!!, 1e-9)
        assertEquals(11.6, by["battery_v"]!!.decode(bytesOf(0x00, 0x74))!!, 1e-9)
        assertEquals(976.0, by["map"]!!.decode(bytesOf(0x03, 0xD0))!!, 1e-9)
        assertTrue(by["apad"]!!.isConfirmed)
    }

    private fun session(sim: SimEcu, ledger: SecurityLedger = SecurityLedger(MemoryLedgerStore()), quick: Boolean = true) =
        EcuSession(sim, ledger, sleep = {}, nowMs = { 0 }, quickReplies = quick, reconnectGapMs = 0)

    @Test fun sessionConnectsUnlocksAndReads() {
        val sim = SimEcu(clock = { 0 })
        val s = session(sim)
        s.setup(); s.connect()
        assertTrue(s.quickActive)
        val raw = s.read(0x0007)
        assertEquals(2, raw.size)
        // Only allowed services ever reached the bike.
        assertTrue(sim.wire.all { it[0].u in setOf(0x81, 0x27, 0x22, 0x82) })
        assertEquals(1, sim.wire.count { it[0].u == 0x27 && it[1].u == 0x04 })
    }

    @Test fun sessionReconnectsAndUnlocksOncePerConnection() {
        val sim = SimEcu(clock = { 0 })
        val led = SecurityLedger(MemoryLedgerStore())
        val s = session(sim, led)
        s.setup(); s.connect()
        s.read(0x0007)
        sim.inited = false; sim.unlocked = false // the ECU drops the session
        s.read(0x0007)
        assertEquals(1, s.reconnects)
        assertEquals(2, sim.wire.count { it[0].u == 0x27 && it[1].u == 0x04 })
        assertTrue(led.isVerified(0xD5))
    }

    @Test fun rejectedKeyBlocksForGood() {
        val store = MemoryLedgerStore()
        val sim = SimEcu(clock = { 0 }).apply { acceptKey = false }
        val s = session(sim, SecurityLedger(store))
        s.setup()
        try { s.connect(); fail() } catch (e: SafetyViolation) { assertTrue(e.message!!.contains("blocked")) }
        assertEquals(listOf(0x03, 0x04), sim.wire.filter { it[0].u == 0x27 }.map { it[1].u })
        // A new app start, a fresh ECU that would accept: still nothing is sent.
        val sim2 = SimEcu(clock = { 0 })
        val s2 = session(sim2, SecurityLedger(store))
        s2.setup()
        try { s2.connect(); fail() } catch (_: SafetyViolation) {}
        assertFalse(sim2.wire.any { it[0].u == 0x27 })
    }

    @Test fun quickRepliesFallBackToPlainReads() {
        val sim = SimEcu(clock = { 0 }, supportsQuickReplies = false)
        val s = session(sim)
        s.setup(); s.connect()
        repeat(4) { assertEquals(2, s.read(0x0000).size) }
        assertFalse(s.quickActive)
        assertEquals(0, s.reconnects)
    }

    @Test fun plainReadsWhenQuickRepliesOff() {
        val sim = SimEcu(clock = { 0 })
        val s = session(sim, quick = false)
        s.setup(); s.connect()
        s.read(0x0000)
        assertFalse(s.quickActive)
    }

    @Test fun lenbyteTxFraming() {
        val sim = SimEcu(clock = { 0 }, elmInsertsLen = false)
        val s = session(sim, quick = false)
        s.setup()
        s.adapter.setTarget(0xD5)
        assertTrue(s.adapter.fastInit())
        s.adapter.setMode(Framing.LENBYTE_TX)
        assertTrue(unlock(s.kwp, s.policy, 0xD5) {})
        assertNotNull(s.kwp.readCommonId(0x0007))
    }

    @Test fun pollPlanKeepsFastSensorsFast() {
        val defs = parseSensorTable(File(System.getProperty("idTable")).readText())
        val plan = PollPlan.of(defs, PollPlan.DEFAULT_RATES, slowEvery = 8)
        val batches = (0L until 16).map { c -> plan.batch(c).map { it.key } }
        assertTrue(batches.all { it.containsAll(listOf("apad", "thad", "rpm")) })
        assertEquals(2, batches.count { "coolant_c" in it })
        assertEquals(2, batches.count { "battery_v" in it })
        assertTrue(batches.all { it.size <= 4 })
    }

    @Test fun pollEngineLogsAndRecoversFromADroppedLink() {
        var t = 0L
        val sim = SimEcu(clock = { t }, faults = true)
        val defs = parseSensorTable(File(System.getProperty("idTable")).readText())
        val plan = PollPlan.of(defs, PollPlan.DEFAULT_RATES)
        val readings = HashMap<String, Int>()
        val flags = ArrayList<Flag>()
        val statuses = ArrayList<LinkStatus>()
        var opens = 0
        var dropped = false
        var hiccup = false
        lateinit var engine: PollEngine
        engine = PollEngine(
            open = {
                opens++
                if (opens == 2) throw AdapterError("BUS INIT: ERROR") // ignition off for a moment
                EcuSession(sim, SecurityLedger(MemoryLedgerStore()), sleep = {}, nowMs = { t }, reconnectGapMs = 0)
                    .apply { setup(); connect() }
            },
            plan = { plan },
            nowMs = { t },
            listener = object : PollListener {
                override fun onStatus(status: LinkStatus, message: String) { statuses += status }
                override fun onReading(def: SensorDef, tMs: Long, value: Double, raw: ByteArray) {
                    readings.merge(def.key, 1, Int::plus)
                    t += 70
                    if (t >= 5000 && !dropped) { dropped = true; sim.inited = false; sim.unlocked = false } // ECU drops once
                    if (t >= 7000 && !hiccup) { hiccup = true; throw AdapterError("STOPPED") } // Bluetooth hiccup
                    if (t > 80_000) engine.stopRequested = true
                }
                override fun onFlag(flag: Flag) { flags += flag }
            },
            detector = { det },
            sleep = { t += it },
        )
        engine.run()
        assertTrue(readings["apad"]!! > 300)
        assertTrue(readings["coolant_c"]!! > 10)
        assertTrue(LinkStatus.RECONNECTING in statuses)
        assertEquals(LinkStatus.STOPPED, statuses.last())
        // Every fault the demo injects gets flagged.
        val kinds = flags.map { it.kind }.toSet()
        for (k in FlagKind.entries) assertTrue("missing $k in $flags", k in kinds)
    }

    private val det = FlagDetector()
}
