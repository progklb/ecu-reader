package com.progklb.ktm690.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Mirrors tests/test_safety.py, plus the Android-only parts. */
class SafetyTest {
    private fun policy(store: LedgerStore = MemoryLedgerStore()) = SafetyPolicy(SecurityLedger(store))

    private fun assertBlocked(block: () -> Unit) {
        try {
            block()
            fail("expected SafetyViolation")
        } catch (_: SafetyViolation) {
        }
    }

    @Test fun dangerousServicesBlocked() {
        val p = policy()
        for (sid in Services.KNOWN_DANGEROUS.keys) assertBlocked { p.check(0xD5, bytesOf(sid, 0x00)) }
    }

    @Test fun onlyTheReadOnlyListIsAllowed() {
        val p = policy()
        val allowed = setOf(0x18, 0x1A, 0x21, 0x22, 0x10, 0x3E, 0x81, 0x82)
        for (sid in 0..255) {
            val payload = if (sid == 0x10) bytesOf(sid, 0x81) else bytesOf(sid, 0x00)
            if (sid in allowed) p.check(0xD5, payload) else assertBlocked { p.check(0xD5, payload) }
        }
    }

    @Test fun onlyStandardSession() {
        val p = policy()
        for (sub in listOf(0x85, 0x86, 0x87, 0x89, 0x92)) assertBlocked { p.check(0xD5, bytesOf(0x10, sub)) }
        assertBlocked { p.check(0xD5, bytesOf(0x10)) }
        assertBlocked { p.check(0xD5, bytesOf(0x10, 0x81, 0x00)) }
    }

    @Test fun readMemoryOffByDefault() {
        assertBlocked { policy().check(0xD5, bytesOf(0x23, 0x00, 0x10, 0x00, 0x02)) }
    }

    @Test fun emptyRequestBlocked() {
        assertBlocked { policy().check(0xD5, ByteArray(0)) }
    }

    @Test fun securityOffByDefault() {
        assertBlocked { policy().check(0xD5, bytesOf(0x27, 0x03)) }
    }

    @Test fun unprovenKeyGetsOneAttemptEverPersisted() {
        val dir = Files.createTempDirectory("ledger").toFile()
        val f = File(dir, "l.json")
        val p = SafetyPolicy(SecurityLedger(FileLedgerStore(f)), allowSecurityAccess = true)
        p.check(0x12, bytesOf(0x27, 0x03))
        assertBlocked { p.check(0x12, bytesOf(0x27, 0x03)) } // second seed request
        p.check(0x12, bytesOf(0x27, 0x04, 1, 2)) // the one key
        assertBlocked { p.check(0x12, bytesOf(0x27, 0x04, 1, 3)) }
        val p2 = SafetyPolicy(SecurityLedger(FileLedgerStore(f)), allowSecurityAccess = true) // a restart
        assertBlocked { p2.check(0x12, bytesOf(0x27, 0x03)) }
    }

    @Test fun provenKeyOncePerConnectionAndRejectionBlocksForGood() {
        val store = MemoryLedgerStore()
        val led = SecurityLedger(store)
        val p = SafetyPolicy(led, allowSecurityAccess = true)
        p.check(0xD5, bytesOf(0x27, 0x03)); p.check(0xD5, bytesOf(0x27, 0x04, 1, 2))
        led.recordResult(0xD5, true)
        repeat(3) {
            led.newConnection(0xD5)
            p.check(0xD5, bytesOf(0x27, 0x03)); p.check(0xD5, bytesOf(0x27, 0x04, 1, 2))
            assertBlocked { p.check(0xD5, bytesOf(0x27, 0x03)) } // second seed, same connection
            assertBlocked { p.check(0xD5, bytesOf(0x27, 0x04, 1, 3)) } // second key, same connection
        }
        assertEquals(3, led.unlocks(0xD5)) // counted once the key was proven
        led.recordResult(0xD5, false, "7F 27 35")
        led.newConnection(0xD5)
        assertBlocked { p.check(0xD5, bytesOf(0x27, 0x03)) }
        assertNotNull(led.blockedReason(0xD5))
        val p2 = SafetyPolicy(SecurityLedger(store), allowSecurityAccess = true)
        assertBlocked { p2.check(0xD5, bytesOf(0x27, 0x03)) }
    }

    @Test fun markProvenNeverClearsAFailure() {
        val led = SecurityLedger(MemoryLedgerStore())
        led.recordResult(0xD5, false, "7F 27 35")
        led.markProven(0xD5, "test")
        val p = SafetyPolicy(led, allowSecurityAccess = true)
        assertBlocked { p.check(0xD5, bytesOf(0x27, 0x03)) }
    }

    @Test fun ledgerJsonMatchesPythonLayout() {
        val store = MemoryLedgerStore()
        val led = SecurityLedger(store) { "2026-12-03T21:38:00" }
        led.markProven(0xD5, "proven with the Python tools")
        assertTrue(store.text!!.contains("\"0xD5\""))
        assertTrue(store.text!!.contains("\"verified\": \"2026-12-03T21:38:00\""))
        assertNull(SecurityLedger(store).blockedReason(0xD5))
        assertTrue(SecurityLedger(store).isVerified(0xD5))
    }

    private fun adapter(sim: SimEcu = SimEcu(ecu = 0x12, requireSecurity = false, longFormOnly = false)) =
        ElmAdapter(sim, policy(), sleep = {})

    @Test fun adapterBlocksWritesAndNothingReachesTheWire() {
        val sim = SimEcu(ecu = 0x12, requireSecurity = false, longFormOnly = false)
        val a = adapter(sim)
        a.setTarget(0x12)
        assertTrue(a.fastInit())
        for (p in listOf(bytesOf(0x14, 0xFF, 0x00), bytesOf(0x2E, 0x01, 0, 0), bytesOf(0x31, 0xA5, 0x01),
                bytesOf(0x3B, 0x01, 0x00), bytesOf(0x11, 0x01), bytesOf(0x34, 0, 0, 0), bytesOf(0x10, 0x85))) {
            assertBlocked { a.request(p) }
        }
        assertTrue(sim.wire.all { it[0].u == 0x81 })
    }

    @Test fun adapterCommandAllowList() {
        val a = adapter()
        for (bad in listOf("STPX h:8112F1, d:14FF00", "ATMA", "ATWM 81 12 F1 14", "ATWM 82 12 F1 31 01", "ATBD",
                "ATSH 84 12 F1", "STSBR 9600", "ATPP 2C SV 01")) {
            assertBlocked { a.at(bad) }
        }
        assertFalse(isAllowedAdapterCommand("ATMA"))
        assertTrue(isAllowedAdapterCommand("ATSH 80 D5 F5"))
    }

    @Test fun wakeupLongFormChecked() {
        val a = adapter()
        a.at("ATWM 80 D5 F5 02 3E 01")
        assertBlocked { a.at("ATWM 80 D5 F5 02 31 01") }
    }

    @Test fun keyFormula() {
        assertArrayEquals(bytesOf(0x4E, 0x00), ktmKeihinKey(bytesOf(0x01, 0x00)))
        assertArrayEquals(bytesOf(0x4D, 0x4E), ktmKeihinKey(bytesOf(0x00, 0x01)))
        // Seeds and keys the bike accepted on 2026-12-03.
        assertArrayEquals(bytesOf(0xC5, 0x88), ktmKeihinKey(bytesOf(0x23, 0x9C)))
        assertArrayEquals(bytesOf(0x1E, 0xB4), ktmKeihinKey(bytesOf(0xFB, 0x16)))
    }
}
