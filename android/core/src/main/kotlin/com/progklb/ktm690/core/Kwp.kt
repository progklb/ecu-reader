package com.progklb.ktm690.core

/**
 * KWP2000 (ISO 14230) framing and a small read-only client. A port of
 * ecureader/kwp.py and ecureader/security.py. No I/O here.
 */

val Byte.u: Int get() = toInt() and 0xFF

fun bytesOf(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

fun ByteArray.hex(sep: String = " "): String = joinToString(sep) { "%02X".format(it.u) }

fun hexToBytes(s: String): ByteArray {
    val clean = s.replace(" ", "")
    require(clean.length % 2 == 0) { "odd hex: $s" }
    return ByteArray(clean.length / 2) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}

val NRC_NAMES = mapOf(
    0x10 to "generalReject",
    0x11 to "serviceNotSupported",
    0x12 to "subFunctionNotSupported-invalidFormat",
    0x21 to "busy-repeatRequest",
    0x22 to "conditionsNotCorrect",
    0x31 to "requestOutOfRange",
    0x33 to "securityAccessDenied",
    0x35 to "invalidKey",
    0x36 to "exceedNumberOfAttempts",
    0x37 to "requiredTimeDelayNotExpired",
    0x78 to "requestCorrectlyReceived-responsePending",
    0x80 to "serviceNotSupportedInActiveDiagnosticSession",
)

open class KwpError(message: String) : Exception(message)

class NegativeResponse(val sid: Int, val nrc: Int) :
    KwpError("7F %02X %02X (%s)".format(sid, nrc, NRC_NAMES[nrc] ?: "unknown"))

class Frame(
    val fmt: Int,
    val target: Int?,
    val source: Int?,
    val data: ByteArray,
    /** null when the adapter did not show a checksum */
    val checksumOk: Boolean?,
) {
    val isNegative get() = data.size >= 3 && data[0].u == 0x7F
}

fun checksum(b: ByteArray): Int = b.sumOf { it.u } and 0xFF

/** Full on-the-wire frame. Used by the simulator; the real adapter builds its own from ATSH. */
fun buildFrame(target: Int, source: Int, payload: ByteArray, longForm: Boolean = false): ByteArray {
    val head = if (payload.size <= 0x3F && !longForm) {
        bytesOf(0x80 or payload.size, target, source)
    } else {
        bytesOf(0x80, target, source, payload.size)
    }
    val body = head + payload
    return body + byteArrayOf(checksum(body).toByte())
}

/** Parse one KWP frame as shown by an ELM/STN with headers on (ATH1). */
fun parseFrame(raw: ByteArray): Frame {
    if (raw.size < 2) throw KwpError("Frame too short: ${raw.hex()}")
    val fmt = raw[0].u
    var length = fmt and 0x3F
    val hasAddr = fmt and 0x80 != 0
    var i = 1
    var target: Int? = null
    var source: Int? = null
    if (hasAddr) {
        if (raw.size < 3) throw KwpError("Frame too short for addresses: ${raw.hex()}")
        target = raw[1].u
        source = raw[2].u
        i = 3
    }
    var hiddenLen = false
    if (length == 0) {
        if (i < raw.size && raw[i].u == raw.size - i - 2) {
            length = raw[i].u; i++ // separate length byte, data, checksum
        } else if (i < raw.size && raw[i].u == raw.size - i - 1) {
            length = raw[i].u; i++ // length byte, data, no checksum shown
        } else {
            length = raw.size - i - 1 // adapter hid the length byte; last byte = checksum
            hiddenLen = true
        }
    }
    if (length < 0 || i + length > raw.size) throw KwpError("Frame length mismatch (want $length): ${raw.hex()}")
    val data = raw.copyOfRange(i, i + length)
    val rest = raw.copyOfRange(i + length, raw.size)
    val ok = if (rest.isNotEmpty() && !hiddenLen) rest[0].u == checksum(raw.copyOfRange(0, i + length)) else null
    return Frame(fmt, target, source, data, ok)
}

/** Returns the payload after the positive SID, or throws [NegativeResponse]. */
fun checkPositive(req: ByteArray, frame: Frame): ByteArray {
    if (frame.isNegative) throw NegativeResponse(frame.data[1].u, frame.data[2].u)
    if (frame.data.isEmpty() || frame.data[0].u != (req[0].u or 0x40)) {
        throw KwpError("Unexpected response to ${req.hex()}: ${frame.data.hex()}")
    }
    return frame.data.copyOfRange(1, frame.data.size)
}

/** Anything that sends one KWP request and returns the ECU's frames. */
interface KwpRequester {
    /** [expectOne]: tell the adapter one reply is expected so it returns as soon as it arrives. */
    fun request(payload: ByteArray, expectOne: Boolean = false): List<Frame>
}

class KwpClient(val adapter: KwpRequester) {
    fun send(payload: ByteArray, retries: Int = 3, expectOne: Boolean = false): ByteArray {
        var last: Exception? = null
        repeat(retries) {
            val frames = adapter.request(payload, expectOne)
            if (frames.isEmpty()) throw KwpError("No response to ${payload.hex()}")
            // Skip 'response pending' / 'busy' frames; take the last meaningful one.
            val final = frames.filter { !(it.isNegative && it.data[2].u in setOf(0x78, 0x21)) }
            if (final.isEmpty()) {
                last = NegativeResponse(frames.last().data[1].u, frames.last().data[2].u)
            } else {
                return checkPositive(payload, final.last())
            }
        }
        throw last ?: KwpError("No final response")
    }

    /** 0x22 ReadDataByCommonIdentifier. Returns the data after the echoed ID. */
    fun readCommonId(ident: Int, expectOne: Boolean = false): ByteArray {
        val req = bytesOf(0x22, (ident shr 8) and 0xFF, ident and 0xFF)
        val rsp = send(req, expectOne = expectOne)
        if (rsp.size < 2 || rsp[0] != req[1] || rsp[1] != req[2]) {
            throw KwpError("ID echo mismatch: asked ${req.copyOfRange(1, 3).hex("")}, got ${rsp.hex("")}")
        }
        return rsp.copyOfRange(2, rsp.size)
    }

    fun readLocalId(ident: Int): ByteArray = send(bytesOf(0x21, ident and 0xFF)).let { it.copyOfRange(1, it.size) }
    fun readEcuId(option: Int = 0x80): ByteArray = send(bytesOf(0x1A, option and 0xFF)).let { it.copyOfRange(1, it.size) }
    fun startStandardSession() { send(bytesOf(0x10, 0x81)) }
    fun testerPresent() { send(bytesOf(0x3E, 0x01)) }
    fun stopCommunication() { send(bytesOf(0x82), retries = 1) }
}

/**
 * SecurityAccess key for the KTM 690 Keihin ECU (level 03/04):
 * key = (XX * 0x4E00 + YY * 0x4D4E) & 0xFFFF for seed `67 03 XX YY`.
 * Proven on Kev's 2008 690 on 2026-12-03 (seed 23 9C -> key C5 88, granted).
 */
fun ktmKeihinKey(seed: ByteArray): ByteArray {
    require(seed.size == 2) { "expected a 2-byte seed, got ${seed.hex()}" }
    val k = (seed[0].u * 0x4E00 + seed[1].u * 0x4D4E) and 0xFFFF
    return bytesOf(k shr 8, k and 0xFF)
}
