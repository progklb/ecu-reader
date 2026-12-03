package com.progklb.ktm690.core

import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Safety layer: the single choke point every KWP2000 request passes through.
 * A port of ecureader/safety.py, with the same rules:
 *
 *  - Only read services (0x18, 0x1A, 0x21, 0x22) plus StartCommunication (0x81),
 *    StopCommunication (0x82) and TesterPresent (0x3E) may be sent.
 *  - 0x10 StartDiagnosticSession only as `10 81`, the standard session.
 *  - 0x23 ReadMemoryByAddress is refused unless explicitly enabled.
 *  - SecurityAccess (0x27): before a key is proven, one attempt ever. Once
 *    proven, one seed request and one key per connection. Any rejection blocks
 *    0x27 to that ECU for good, recorded on disk so a restart can't undo it.
 */
class SafetyViolation(message: String) : Exception(message)

object Services {
    val READ = mapOf(
        0x18 to "ReadDiagnosticTroubleCodesByStatus",
        0x1A to "ReadEcuIdentification",
        0x21 to "ReadDataByLocalIdentifier",
        0x22 to "ReadDataByCommonIdentifier",
    )
    val SESSION = mapOf(
        0x10 to "StartDiagnosticSession",
        0x3E to "TesterPresent",
        0x81 to "StartCommunication",
        0x82 to "StopCommunication",
    )
    const val READ_MEMORY = 0x23
    const val SECURITY_ACCESS = 0x27
    const val STANDARD_SESSION = 0x81

    /** Named so refusals are clear. Anything not allowed is refused anyway. */
    val KNOWN_DANGEROUS = mapOf(
        0x11 to "EcuReset",
        0x14 to "ClearDiagnosticInformation",
        0x2E to "WriteDataByCommonIdentifier",
        0x2F to "InputOutputControlByCommonIdentifier",
        0x30 to "InputOutputControlByLocalIdentifier",
        0x31 to "StartRoutineByLocalIdentifier",
        0x32 to "StopRoutineByLocalIdentifier",
        0x34 to "RequestDownload",
        0x35 to "RequestUpload",
        0x36 to "TransferData",
        0x37 to "RequestTransferExit",
        0x3B to "WriteDataByLocalIdentifier",
        0x3D to "WriteMemoryByAddress",
    )
}

/** Where the security ledger's JSON lives. */
interface LedgerStore {
    fun load(): String?
    fun save(text: String)
}

class FileLedgerStore(private val file: File) : LedgerStore {
    override fun load(): String? = if (file.exists()) file.readText() else null
    override fun save(text: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(file)) {
            file.delete()
            check(tmp.renameTo(file)) { "Could not write $file" }
        }
    }
    override fun toString() = file.path
}

class MemoryLedgerStore(var text: String? = null) : LedgerStore {
    override fun load() = text
    override fun save(text: String) { this.text = text }
    override fun toString() = "memory"
}

internal fun isoNow(): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(Date())

/**
 * Persistent record of SecurityAccess attempts per ECU address. Same JSON
 * layout as the Python ledger (~/.ecu-reader/security_access_ledger.json).
 */
class SecurityLedger(private val store: LedgerStore, private val now: () -> String = ::isoNow) {
    private val data: JSONObject = store.load()?.let { JSONObject(it) } ?: JSONObject()
    private val conn = HashMap<Int, IntArray>() // per-connection [seeds, keys]

    private fun name(ecu: Int) = "0x%02X".format(ecu)

    private fun entry(ecu: Int): JSONObject {
        val k = name(ecu)
        if (!data.has(k)) data.put(k, JSONObject().put("seed_requests", 0).put("key_sent", false))
        return data.getJSONObject(k)
    }

    /** Called after each successful fast init. */
    @Synchronized
    fun newConnection(ecu: Int) { conn.remove(ecu) }

    @Synchronized
    fun blockedReason(ecu: Int): String? {
        val k = name(ecu)
        if (!data.has(k)) return null
        val e = data.getJSONObject(k)
        if (e.has("failed")) return e.getString("failed")
        if (!e.has("verified") && e.optBoolean("key_sent")) return "the one attempt allowed before the key was proven is used up"
        return null
    }

    @Synchronized
    fun isVerified(ecu: Int): Boolean = data.optJSONObject(name(ecu))?.has("verified") == true

    @Synchronized
    fun unlocks(ecu: Int): Int = data.optJSONObject(name(ecu))?.optInt("unlocks", 0) ?: 0

    @Synchronized
    fun checkAndRecord(ecu: Int, sub: Int) {
        val e = entry(ecu)
        if (e.has("failed")) {
            throw SafetyViolation(
                "SecurityAccess to ECU ${name(ecu)} failed before (${e.getString("failed")}); blocked for good (ledger: $store)."
            )
        }
        val isSeed = sub % 2 == 1
        if (e.has("verified")) {
            val c = conn.getOrPut(ecu) { IntArray(2) }
            val i = if (isSeed) 0 else 1
            if (c[i] >= 1) {
                throw SafetyViolation("Only one SecurityAccess ${if (isSeed) "seed" else "key"} per connection to ECU ${name(ecu)}.")
            }
            c[i]++
            if (!isSeed) e.put("unlocks", e.optInt("unlocks", 0) + 1)
            save()
            return
        }
        if (e.optBoolean("key_sent")) {
            throw SafetyViolation("SecurityAccess to ECU ${name(ecu)} already used its one attempt (ledger: $store). Refusing; no brute force.")
        }
        if (isSeed) {
            if (e.optInt("seed_requests") >= 1) {
                throw SafetyViolation("Seed already requested from ECU ${name(ecu)} once; refusing a second request.")
            }
            e.put("seed_requests", e.optInt("seed_requests") + 1)
        } else {
            e.put("key_sent", true)
            e.put("key_sent_at", now())
        }
        save()
    }

    @Synchronized
    fun recordResult(ecu: Int, granted: Boolean, detail: String = "") {
        val e = entry(ecu)
        if (granted) {
            if (!e.has("verified")) e.put("verified", now())
        } else {
            e.put("failed", "${now()} $detail".trim())
        }
        save()
    }

    /**
     * Records that the key formula is already proven on this ECU (done once on
     * the bike with the Python tools, 2026-12-03), so the phone starts in the
     * one-unlock-per-connection mode. Never clears a failure.
     */
    @Synchronized
    fun markProven(ecu: Int, note: String) {
        val e = entry(ecu)
        if (!e.has("verified")) {
            e.put("verified", now())
            e.put("verified_note", note)
            save()
        }
    }

    private fun save() = store.save(data.toString(2))
}

class SafetyPolicy(
    val ledger: SecurityLedger,
    var allowReadMemory: Boolean = false,
    var allowSecurityAccess: Boolean = false,
) {
    /** Throws [SafetyViolation] unless [payload] (SID + data) is permitted. */
    fun check(ecu: Int, payload: ByteArray) {
        if (payload.isEmpty()) throw SafetyViolation("Empty request")
        val sid = payload[0].u
        when {
            sid in Services.READ -> return
            sid == 0x10 -> {
                if (payload.size != 2 || payload[1].u != Services.STANDARD_SESSION) {
                    throw SafetyViolation("StartDiagnosticSession is limited to the standard session (10 81).")
                }
            }
            sid == 0x3E || sid == 0x81 || sid == 0x82 -> return
            sid == Services.READ_MEMORY -> {
                if (!allowReadMemory) throw SafetyViolation("ReadMemoryByAddress (0x23) is disabled until justified.")
            }
            sid == Services.SECURITY_ACCESS -> {
                if (!allowSecurityAccess) throw SafetyViolation("SecurityAccess (0x27) not enabled for this run.")
                if (payload.size < 2) throw SafetyViolation("Malformed SecurityAccess request.")
                ledger.checkAndRecord(ecu, payload[1].u)
            }
            else -> {
                val name = Services.KNOWN_DANGEROUS[sid] ?: "not on the read-only allow-list"
                throw SafetyViolation("Service 0x%02X (%s) is blocked.".format(sid, name))
            }
        }
    }
}
