package com.progklb.ktm690

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothSocket
import com.progklb.ktm690.core.Transport
import java.io.IOException
import java.util.UUID

/**
 * Bluetooth Classic serial (SPP) link to the OBDLink MX+. A reader thread
 * collects incoming bytes; [readUntilPrompt] waits for the ELM `>` prompt.
 * If the link drops, reads and writes throw [IOException] and the logging
 * loop reconnects.
 */
class BtTransport private constructor(private val socket: BluetoothSocket) : Transport {
    private val input = socket.inputStream
    private val output = socket.outputStream
    private val buf = StringBuilder()
    private val lock = Object()
    @Volatile private var dead: String? = null

    private val reader = Thread({
        val b = ByteArray(512)
        try {
            while (true) {
                val n = input.read(b)
                if (n < 0) break
                synchronized(lock) {
                    for (i in 0 until n) buf.append((b[i].toInt() and 0x7F).toChar())
                    lock.notifyAll()
                }
            }
            dead = "Bluetooth link closed"
        } catch (e: IOException) {
            dead = "Bluetooth link lost (${e.message})"
        }
        synchronized(lock) { lock.notifyAll() }
    }, "bt-reader").apply { isDaemon = true; start() }

    override fun write(data: ByteArray) {
        dead?.let { throw IOException(it) }
        synchronized(lock) { buf.setLength(0) }
        output.write(data)
        output.flush()
    }

    override fun readUntilPrompt(timeoutMs: Long): String {
        val end = System.nanoTime() + timeoutMs * 1_000_000
        synchronized(lock) {
            while (true) {
                if (buf.trimEnd().endsWith(">")) break
                dead?.let { throw IOException(it) }
                val left = (end - System.nanoTime()) / 1_000_000
                if (left <= 0) break
                lock.wait(left)
            }
            val out = buf.toString()
            buf.setLength(0)
            return out
        }
    }

    override fun close() {
        runCatching { socket.close() }
    }

    companion object {
        val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        /** Opens the link. Needs BLUETOOTH_CONNECT on Android 12+. */
        @SuppressLint("MissingPermission")
        fun open(adapter: BluetoothAdapter, address: String, log: (String) -> Unit): BtTransport {
            if (!adapter.isEnabled) throw IOException("Bluetooth is off")
            val device = adapter.getRemoteDevice(address)
            runCatching { adapter.cancelDiscovery() }
            val socket = try {
                device.createRfcommSocketToServiceRecord(SPP).also { it.connect() }
            } catch (e: IOException) {
                log("## secure SPP connect failed (${e.message}); trying insecure")
                device.createInsecureRfcommSocketToServiceRecord(SPP).also { it.connect() }
            }
            val t = BtTransport(socket)
            // Wait until the adapter answers ATI, like the Python tools. Never send
            // a bare CR: an ELM repeats its last command on CR.
            for (i in 0 until 6) {
                t.write("ATI\r".toByteArray())
                if (t.readUntilPrompt(800).contains(">")) return t
                Thread.sleep(400)
            }
            t.close()
            throw IOException("The adapter connected but isn't answering")
        }
    }
}
