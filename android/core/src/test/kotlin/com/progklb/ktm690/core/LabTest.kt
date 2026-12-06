package com.progklb.ktm690.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LabTest {
    private val table = parseSensorTable(File(System.getProperty("idTable")).readText())
    private val scan = parseScanFound(File(System.getProperty("idTable")).readText())

    private fun two(v: Int) = bytesOf((v shr 8) and 0xFF, v and 0xFF)

    @Test fun scanFoundIsInTheTable() {
        assertTrue(scan.size >= 40)
        assertEquals("00 ff", scan[0x0041])
    }

    @Test fun switchesConfirmedOnTheBikeNameTheirStates() {
        val byId = table.associateBy { it.ident }
        assertEquals("down", byId.getValue(0x0042).stateName(255.0))
        assertEquals("up", byId.getValue(0x0042).stateName(0.0))
        assertEquals("pulled", byId.getValue(0x0041).stateName(two(0).let { byId.getValue(0x0041).decode(it) }))
        assertEquals("in gear", byId.getValue(0x0040).stateName(255.0))
        assertNull(byId.getValue(0x0076).stateName(147.0))
        for (id in listOf(0x0040, 0x0041, 0x0042, 0x0021)) assertTrue(byId.getValue(id).isConfirmed)
    }

    @Test fun candidatesAddUnknownIdsOnce() {
        val c = candidateDefs(table, scan.keys)
        assertEquals(c.size, c.map { it.ident }.toSet().size)
        assertTrue(c.any { it.ident == 0x0043 && it.unit == "raw" })
        assertTrue(c.any { it.ident == 0x0076 && it.label == "APAD" })
    }

    @Test fun routineFindsTheSwitchAndIgnoresNoise() {
        val defs = candidateDefs(table, listOf(0x0041, 0x0042))
        val run = RoutineRun(ROUTINES.first { it.id == "side_stand" }, defs, "t", demo = true, cyclesPerStep = 3)
        val states = listOf(0xFF, 0x00, 0xFF)
        for (s in states.indices) {
            run.record()
            run.onSample(0x0041, two(0x55)) // from the cycle already running: dropped
            run.onCycle() // the next cycle starts: recording begins
            for (c in 0 until 3) {
                run.onSample(0x0041, two(states[s]))
                run.onSample(0x0042, two(0xFF))
                run.onSample(0x0076, two(147 + c % 2)) // wobble of 1
                run.onCycle()
            }
        }
        assertEquals(RoutineRun.Phase.DONE, run.phase)
        val r = run.result()
        assertEquals(listOf(0x0041), r.changes.map { it.ident })
        assertTrue(r.changes[0].returns)
        assertTrue(r.toText().contains("0x0041"))
        assertTrue(r.toJson().contains("\"raw_samples\""))
    }

    @Test fun scanAsksEveryIdOnce() {
        val s = ScanRun((0..20).toList(), chunk = 8)
        val asked = ArrayList<Int>()
        while (true) { val b = s.nextBatch() ?: break; asked += b.map { it.ident } }
        assertEquals((0..20).toList(), asked)
        assertTrue(s.done)
        assertNull(s.nextBatch())
    }
}
