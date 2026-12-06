package com.progklb.ktm690

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.progklb.ktm690.core.EcuSession
import com.progklb.ktm690.core.EventType
import com.progklb.ktm690.core.Flag
import com.progklb.ktm690.core.FlagDetector
import com.progklb.ktm690.core.LinkStatus
import com.progklb.ktm690.core.PollEngine
import com.progklb.ktm690.core.PollListener
import com.progklb.ktm690.core.PollPlan
import com.progklb.ktm690.core.SensorDef
import com.progklb.ktm690.core.SessionEvent
import com.progklb.ktm690.core.SessionMeta
import com.progklb.ktm690.core.SessionWriter
import com.progklb.ktm690.core.SimEcu
import com.progklb.ktm690.core.Transport
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Runs the logging loop as a foreground service, so it keeps reading the
 * bike with the screen off or the phone in a pocket. A partial wake lock keeps
 * the CPU awake while it runs. The notification has Marker and Stop buttons.
 */
class LoggerService : Service() {
    private val graph get() = KtmApp.graph
    private var thread: Thread? = null
    private var engine: PollEngine? = null
    private var writer: SessionWriter? = null
    private var busLog: BufferedWriter? = null
    @Volatile private var transport: Transport? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var t0 = 0L
    private var lastNotify = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> if (thread == null) begin() else Unit
            ACTION_STOP -> finish()
            ACTION_MARKER -> marker()
        }
        return START_NOT_STICKY
    }

    private fun now() = SystemClock.elapsedRealtime() - t0

    private fun begin() {
        val settings = graph.prefs.value
        val stamp = Date()
        val id = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(stamp)
        t0 = SystemClock.elapsedRealtime()
        graph.live.reset(settings.demo, id, t0)
        graph.lab.reset()

        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification("Starting..."), type)

        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ktm690:logging").apply { acquire(12 * 60 * 60 * 1000L) }

        val meta = SessionMeta(id, SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(stamp), stamp.time, settings.demo)
        val w = SessionWriter(graph.sessionsDir, meta)
        writer = w
        val bl = File(graph.sessionsDir, "$id.log").bufferedWriter()
        busLog = bl
        val log: (String) -> Unit = { m -> synchronized(bl) { runCatching { bl.write("%10.3f %s\n".format(Locale.US, now() / 1000.0, m)) } } }
        val say: (String) -> Unit = { m ->
            log("## $m")
            graph.live.message(m)
            w.note(now(), m)
        }
        val detector = if (settings.flagsOn) FlagDetector(settings.flags) else null
        graph.lab.noteSink = { m -> w.note(now(), m); graph.live.message(m) }

        val listener = object : PollListener {
            override fun onStatus(status: LinkStatus, message: String) {
                log("## [$status] $message")
                graph.live.setLink { it.copy(status = status, message = message) }
                if (status == LinkStatus.RECONNECTING || status == LinkStatus.BLOCKED) w.note(now(), message)
                notifyNow()
            }

            override fun onConnected(session: EcuSession) {
                graph.live.setLink { it.copy(quick = session.quickActive, adapter = session.info["stn"].orEmpty()) }
                meta.adapter = session.info["stn"].orEmpty()
                meta.reconnects = session.reconnects
            }

            override fun onReading(def: SensorDef, tMs: Long, value: Double, raw: ByteArray) {
                w.reading(tMs, def, value, raw)
                graph.lab.onReading(def, raw)
                graph.live.reading(def.key, tMs, value)
                if (SystemClock.elapsedRealtime() - lastNotify > 3000) notifyNow()
            }

            override fun onFlag(flag: Flag) {
                w.flag(flag)
                graph.live.event(SessionEvent(flag.tMs / 1000.0, EventType.FLAG, flag.kind.name, "${flag.kind.title}: ${flag.message}"))
            }

            override fun onMessage(message: String) = say(message)
        }

        val e = PollEngine(
            open = { openSession(settings.demo, log, say) },
            // The Sensors screen can take over what is read (all IDs, a routine, a scan).
            plan = { graph.lab.plan() ?: graph.prefs.value.let { s -> PollPlan.of(graph.sensors, s.rates, s.slowEvery) } },
            nowMs = ::now,
            listener = listener,
            detector = { detector },
        )
        engine = e
        thread = Thread({
            try {
                e.run()
            } finally {
                w.close()
                synchronized(bl) { runCatching { bl.close() } }
                val blocked = graph.live.link.value.status == LinkStatus.BLOCKED
                graph.live.setLink { it.copy(running = false, status = if (blocked) LinkStatus.BLOCKED else LinkStatus.STOPPED) }
                ContextCompat.getMainExecutor(this).execute { shutDown() }
            }
        }, "poll").apply { start() }
    }

    private fun openSession(demo: Boolean, log: (String) -> Unit, say: (String) -> Unit): EcuSession {
        val settings = graph.prefs.value
        val t: Transport = if (demo) {
            say("Demo mode: simulated ECU, with throttle faults every 40 s.")
            SimEcu(
                clock = { SystemClock.elapsedRealtime() },
                // Roughly the adapter's timing on the bike: ~0.22 s per plain read.
                replyDelay = { quick -> if (quick) 60 else 210 },
                faults = true,
            ).also { sim ->
                // Answer every ID the bike answered in its scan, so scans and routines work in demo.
                graph.scanFound.forEach { (id, hex) ->
                    sim.fallback[id] = hex.split(" ").map { it.toInt(16).toByte() }.toByteArray()
                }
                graph.lab.demoSim = sim
            }
        } else {
            val address = settings.deviceAddress ?: throw IllegalStateException("No adapter chosen. Pick the OBDLink in Settings.")
            val bt = getSystemService(BluetoothManager::class.java).adapter
                ?: throw IllegalStateException("This phone has no Bluetooth")
            BtTransport.open(bt, address, log)
        }
        transport = t
        val session = EcuSession(
            t, if (demo) graph.simLedger else graph.ledger,
            log = log, say = say, quickReplies = settings.quickReplies,
        )
        try {
            session.setup()
            session.connect()
        } catch (e: Exception) {
            runCatching { t.close() }
            throw e
        }
        return session
    }

    private fun marker() {
        val w = writer ?: return
        val t = now()
        val n = graph.live.markerCount + 1
        val text = "Marker $n"
        w.marker(t, text)
        graph.live.event(SessionEvent(t / 1000.0, EventType.MARKER, "MARKER", text))
        notifyNow()
    }

    private fun finish() {
        val e = engine
        if (e == null) { shutDown(); return }
        e.stopRequested = true
        // Unblock a read that's waiting on Bluetooth.
        Thread { Thread.sleep(1500); if (thread?.isAlive == true) transport?.close() }.start()
    }

    private fun shutDown() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        thread = null
        engine = null
        writer = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        engine?.stopRequested = true
        transport?.close()
        wakeLock?.let { if (it.isHeld) it.release() }
        super.onDestroy()
    }

    private fun notifyNow() {
        lastNotify = SystemClock.elapsedRealtime()
        val l = graph.live.link.value
        val secs = now() / 1000
        val text = "%s · %d:%02d · %.1f reads/s · %d markers".format(
            l.message.take(60), secs / 60, secs % 60, graph.live.readsPerSec, graph.live.markerCount)
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))
    }

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        fun action(a: String, code: Int) = PendingIntent.getService(this, code,
            Intent(this, LoggerService::class.java).setAction(a), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_logging)
            .setContentTitle(if (graph.prefs.value.demo) "690 Logger (demo)" else "690 Logger")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setContentIntent(open)
            .addAction(0, "Marker", action(ACTION_MARKER, 1))
            .addAction(0, "Stop", action(ACTION_STOP, 2))
            .build()
    }

    companion object {
        const val CHANNEL = "logging"
        const val NOTIFICATION_ID = 690
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val ACTION_MARKER = "marker"

        fun send(ctx: Context, action: String) {
            val i = Intent(ctx, LoggerService::class.java).setAction(action)
            if (action == ACTION_START) ContextCompat.startForegroundService(ctx, i) else ctx.startService(i)
        }
    }
}
