package local.ambilight

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Display
import dadb.Dadb
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

const val TAG = "Ambilight"

/** Zones read round the picture edge; each LED is interpolated between the two nearest zones. */
const val SEGMENTS = 14

/**
 * Starts with the TV and keeps the strip following the picture:
 * PixelDaemon (shell, over the TV's own ADB) -> smoothing -> WLED on an ESP32 (DDP over UDP).
 * With the TV in standby, with Ambilight switched off, or when the picture can't be read, the strip is switched off.
 */
class AmbilightService : Service() {
    private lateinit var config: Config
    private lateinit var adb: AdbBridge
    @Volatile private lateinit var settings: Settings

    private val ddp = Ddp { ip, reachable ->
        val s = settings
        if (ip == s.espIp) Status.set {
            it.copy(strip = if (reachable) "${s.espName.ifEmpty { "WLED" }} · $ip · ${s.ledCount} diod" else "WLED nie odpowiada pod $ip")
        }
    }

    @Volatile private var alive = true
    @Volatile private var screenOn = true
    @Volatile private var session: Dadb? = null
    @Volatile private var testUntil = 0L
    @Volatile private var whiteUntil = 0L
    /** Brightness and calibration per channel, from the settings. */
    @Volatile private var gains = floatArrayOf(1f, 1f, 1f)
    /** The last frame sent while following the picture, for the fade-out; null once dark. */
    @Volatile private var lastLeds: IntArray? = null
    private val wake = java.lang.Object()
    /** Asks Wi-Fi not to power-save while the strip follows the picture (see Ddp.KEEPALIVE_MS for the fallback). */
    private var wifiLock: WifiManager.WifiLock? = null

    /** Panel size of the running session, for describing the picture format. */
    @Volatile private var panel = Pair(3840, 2160)
    private var lastFrameLog = 0L
    private var lastSubtitleLog = 0L

    /** Zone colours over time; fed by the session thread, read by the render thread. */
    private val engine = ColourEngine(SEGMENTS)
    @Volatile private var rendering = false

    /** Stalls anywhere from the picture to the strip, logged when they happen. */
    private val timing = Timing()
    /** When the daemon's stats line was last logged (elapsedRealtime). */
    private var statsLoggedAt = 0L
    /** Kept across sessions, so its pause between stops of Settings holds when a session restarts. */
    private val wifiGuard = WifiGuard()
    /** Pings to WLED stalled: the Wi-Fi guard should look for a scanning app soon, not only at its next round. */
    @Volatile private var guardSoon = false
    /** When a ping to WLED last stalled (elapsedRealtime): the guard acts only on scans that hurt the strip. */
    @Volatile private var stalledAt = Long.MIN_VALUE / 2
    /** The guard's last finding and when (elapsedRealtime), shown on the start screen for a while. */
    @Volatile private var guardNote = ""
    @Volatile private var guardNoteAt = 0L

    /** Black frame and WLED off, so the strip doesn't fall back to its own preset when the stream stops. */
    private fun blackout() {
        lastLeds = null
        engine.reset()
        ddp.sendBlack(settings.ledCount)
        ddp.setOff()
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            screenOn = intent.action == Intent.ACTION_SCREEN_ON
            restartSession()
        }
    }

    /** The daemon waits one frame per point, so a new refresh rate (e.g. 50 Hz for 25 fps films) needs a restart. */
    private val displayListener = object : DisplayManager.DisplayListener {
        private var rate = 0f
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            if (displayId != Display.DEFAULT_DISPLAY) return
            val now = getSystemService(DisplayManager::class.java).getDisplay(displayId)?.refreshRate ?: return
            if (rate != 0f && now != rate) restartSession()
            rate = now
        }
    }

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        val old = settings
        val new = config.read()
        settings = new
        engine.setSmoothing(new.smoothing, new.blackFadeMs, new.glide)
        gains = gainsOf(new)
        if (new.espIp != old.espIp) {
            ddp.ip = new.espIp
            if (session != null) ddp.setOn()
        }
        if (new.enabled != old.enabled || new.sides != old.sides || new.sampling != old.sampling || new.speed != old.speed) {
            restartSession()
        }
    }

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        config = Config(this)
        adb = AdbBridge(this)
        settings = config.read()
        engine.setSmoothing(settings.smoothing, settings.blackFadeMs, settings.glide)
        gains = gainsOf(settings)
        ddp.ip = settings.espIp
        startForeground(1, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        screenOn = getSystemService(PowerManager::class.java).isInteractive
        registerReceiver(screenReceiver, IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        })
        config.prefs.registerOnSharedPreferenceChangeListener(prefsListener)
        wifiLock = runCatching {
            getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "Ambilight:ddp")
                .apply { setReferenceCounted(false); acquire() }
        }.onFailure { Log.w(TAG, "no Wi-Fi low-latency lock", it) }.getOrNull()
        getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, null)
        thread(name = "supervisor", isDaemon = true) { supervise() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_TEST) {
            // Starts the segment test, or ends one that is running.
            testUntil = if (testing()) 0 else SystemClock.elapsedRealtime() + 60_000
            // A running session shows the test from onFrame; otherwise wake the supervisor to show it.
            synchronized(wake) { wake.notifyAll() }
        }
        if (intent?.action == ACTION_WHITE) {
            // Calibrated white on the whole strip while a session runs, or off again.
            whiteUntil = if (white()) 0 else SystemClock.elapsedRealtime() + 120_000
            Status.set { it.copy(white = white()) }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        alive = false
        config.prefs.unregisterOnSharedPreferenceChangeListener(prefsListener)
        getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener)
        unregisterReceiver(screenReceiver)
        runCatching { wifiLock?.release() }
        restartSession()
        // Network calls are not allowed on the main thread.
        thread(name = "shutdown") {
            ddp.sendBlack(settings.ledCount)
            ddp.setOff()
            ddp.close()
        }
        super.onDestroy()
    }

    private fun supervise() {
        // This thread also reads the daemon's stream: it must not wait behind the UI or background work.
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
        var backoff = 2_000L
        while (alive) {
            when {
                !settings.enabled -> {
                    fadeOut()
                    blackout()
                    Status.set { it.copy(mode = "wyłączony") }
                    while (alive && !settings.enabled) {
                        idle(60_000)
                    }
                    continue
                }
                !screenOn -> {
                    fadeOut()
                    blackout()
                    Status.set { it.copy(mode = "TV w czuwaniu") }
                    while (alive && !screenOn) {
                        idle(60_000)
                    }
                    continue
                }
            }
            try {
                runSession()
                backoff = 2_000L
            } catch (e: Exception) {
                Log.w(TAG, "session ended", e)
                Status.set { it.copy(problem = describe(e)) }
            }
            session = null
            if (!alive) break
            if (settings.enabled && screenOn) {
                // Wait before reconnecting. The test pattern is resent every second, because WLED leaves
                // realtime mode a few seconds after the last packet.
                val retryAt = SystemClock.elapsedRealtime() + backoff
                var dark = false
                var testShown = false
                while (alive && settings.enabled && screenOn) {
                    val left = retryAt - SystemClock.elapsedRealtime()
                    if (left <= 0) break
                    if (testing()) {
                        if (!testShown) ddp.setOn()
                        val s = settings
                        ddp.sendTest(s.ledCount, s.reverse, s.offset)
                        Status.set { it.copy(mode = "test segmentów", testing = true) }
                        testShown = true
                        dark = false
                        idle(minOf(left, 200))
                    } else {
                        if (!dark) blackout()
                        dark = true
                        testShown = false
                        Status.set { it.copy(mode = "brak odczytu obrazu, taśma wyłączona", testing = false) }
                        idle(left)
                    }
                }
                backoff = (backoff * 2).coerceAtMost(30_000)
            }
        }
    }

    /** Runs until the daemon stream ends or is closed (standby, settings change). */
    private fun runSession() {
        Status.set { it.copy(adb = "łączenie… Gdy TV zapyta o debugowanie: „Zawsze zezwalaj” i OK") }
        val connection = adb.connect()
        session = connection
        connection.use { d ->
            // The handshake; the first time this waits for the TV's authorisation dialog. If the dialog is
            // dismissed or times out, adbd never answers: give up after a while, so the retry asks again.
            var authorised = false
            thread(name = "adb-auth-timeout", isDaemon = true) {
                Thread.sleep(AUTH_TIMEOUT_MS)
                if (!authorised) runCatching { d.close() }
            }
            d.shell("true")
            authorised = true
            Status.set { it.copy(adb = "połączono", problem = "") }
            adb.grantPermissions(d)
            // The render HAL logs "GetPixelInfo is called" for every read: 120 lines a second of work for the
            // TV's logger (and a log that holds barely a minute). Its warnings and errors still get through; the
            // property is not kept across a reboot, so it is set again for every session.
            runCatching { d.shell("setprop log.tag.RenderHal W") }
            ddp.setOn()
            val display = getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
            val mode = display.mode
            // One displayed frame plus a margin: the HAL latches the position once per vsync, and asking again
            // before the next vsync returns the previous point (measured; without the margin colours flicker).
            // The session restarts when the refresh rate changes.
            val frameMs = kotlin.math.ceil(1000.0 / display.refreshRate).toInt() + 2
            panel = Pair(mode.physicalWidth, mode.physicalHeight)
            val command = adb.daemonCommand(
                mode.physicalWidth, mode.physicalHeight, settings.sides, frameMs, settings.sampling.points, settings.speed,
            )
            d.open(command).use { stream ->
                // While the app is open, read only its demo video. Writes go to a local socket: not on the UI thread.
                val sendRegion = { r: IntArray? ->
                    thread(name = "region") {
                        runCatching {
                            synchronized(stream) {
                                stream.sink.writeUtf8(if (r == null) "R\n" else "R ${r.joinToString(" ")}\n").flush()
                            }
                        }
                    }
                    Unit
                }
                Demo.listener = sendRegion
                Demo.region?.let(sendRegion)
                Status.set { it.copy(picture = "uruchamianie odczytu…") }
                engine.reset()
                timing.reset()
                rendering = true
                /** This session's helper threads run while it is set; a later session has its own. */
                val session = AtomicBoolean(true)
                val renderer = thread(name = "render") { render() }
                thread(name = "wifi-guard", isDaemon = true) { guardWifi(session) }
                val probe = thread(name = "wifi-probe", isDaemon = true) { probeWifi(session) }
                try {
                    while (alive && screenOn && settings.enabled) {
                        val line = stream.source.readUtf8Line() ?: break
                        when {
                            line.startsWith("F ") -> onFrame(line)
                            line.startsWith("S ") -> {
                                Status.set { it.copy(picture = describeStats(line)) }
                                val now = SystemClock.elapsedRealtime()
                                if (now - statsLoggedAt >= STATS_LOG_MS) {
                                    statsLoggedAt = now
                                    Log.i(TAG, "reader: ${line.substring(2)}")
                                }
                                for (l in timing.second(line, System.nanoTime())) {
                                    if (l.startsWith("stall")) Log.w(TAG, l) else Log.i(TAG, l)
                                }
                            }
                            line.startsWith("E ") -> Status.set { it.copy(problem = line.substring(2)) }
                        }
                    }
                } finally {
                    Demo.listener = null
                    session.set(false)
                    rendering = false
                    renderer.join(500)
                    probe.join(PROBE_TIMEOUT_MS + 500L) // so its last summary can't land after this
                    Status.set { it.copy(testing = false, wifi = "", wifiOk = true, note = "") }
                }
            }
        }
    }

    /**
     * "F z c0 c1 … @µs": zone z was just read (-1: the read failed); c0… are the latest colours of all zones; µs is
     * when the daemon wrote the line (System.nanoTime / 1000).
     */
    private fun onFrame(line: String) {
        val parts = line.split(' ')
        if (parts.size != SEGMENTS + 2 && parts.size != SEGMENTS + 3) return
        val written = parts.getOrNull(SEGMENTS + 2)?.takeIf { it.startsWith("@") }?.substring(1)?.toLongOrNull() ?: 0L
        timing.line(System.nanoTime(), written)
        val zone = parts[1].toIntOrNull() ?: return
        val raw = IntArray(SEGMENTS) { p -> parts[p + 2].toInt(16) }
        LatencyProbe.onRead(raw)
        if (zone !in 0 until SEGMENTS) return
        val now = SystemClock.elapsedRealtime()
        val s = settings
        if (s.filterSubtitles && s.sides == 4 && Picture.filterSubtitles(raw) && now - lastSubtitleLog > 5_000) {
            lastSubtitleLog = now
            Log.d(TAG, "subtitles suppressed")
        }
        engine.onReading(zone, Picture.enhance(raw[zone]), now)

        if (now - lastFrameLog > 10_000) {
            lastFrameLog = now
            Log.d(TAG, "frame in=${line.substring(2)}")
        }
    }

    /**
     * Sends the strip a frame every 1/120 s while a session runs: zone colours at this moment, interpolated for
     * every LED, through the LED curve. Runs on its own clock, so transitions keep an even pace whatever the
     * rhythm of the readings. Ddp drops frames that repeat the last one.
     */
    private fun render() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY) }
        val zoneColours = Array(SEGMENTS) { FloatArray(3) }
        var leds = IntArray(0)
        val levels = Picture.Levels()
        val white = Array(SEGMENTS) { FloatArray(3) { 255f } }
        val frameGains = FloatArray(3)
        val startedAt = SystemClock.elapsedRealtime()
        var lastPreview = 0L
        var next = System.nanoTime()
        while (rendering) {
            val frameStart = System.nanoTime()
            val now = SystemClock.elapsedRealtime()
            val s = settings
            val testing = testing()
            if (testing) {
                ddp.sendTest(s.ledCount, s.reverse, s.offset)
            } else {
                if (leds.size != s.ledCount) leds = IntArray(s.ledCount)
                engine.current(now, zoneColours)
                // The strip comes up softly when a session starts (TV on, Ambilight switched on).
                val fadeIn = if (s.fadeInMs <= 0) 1f else ((now - startedAt).toFloat() / s.fadeInMs).coerceIn(0f, 1f)
                val g = gains
                for (c in 0 until 3) frameGains[c] = g[c] * fadeIn * fadeIn
                val showWhite = white()
                // Steady levels: a still picture gives identical frames, which Ddp drops.
                Picture.leds(
                    if (showWhite) white else zoneColours, leds, s.reverse, s.offset.mod(s.ledCount), frameGains,
                    levels.takeIf { !showWhite }, s.sensitivity.gamma,
                )
                ddp.sendFrame(leds)
                if (!showWhite) lastLeds = leds.copyOf()
                LatencyProbe.onOutput(
                    zoneColours.sumOf { maxOf(it[0], it[1], it[2]).toDouble() }.toFloat() / SEGMENTS / 255f,
                )
            }
            timing.frame(frameStart, System.nanoTime())
            if (now - lastPreview > PREVIEW_MS) {
                lastPreview = now
                val mode = if (testing) "test segmentów" else "ambilight"
                val old = Status.state.value
                // The preview colours matter only while the screen is open.
                if (Status.state.subscriptionCount.value > 0) {
                    val edges = zoneColours.map { c ->
                        (Math.round(c[0]) shl 16) or (Math.round(c[1]) shl 8) or Math.round(c[2])
                    }
                    Status.set { it.copy(segments = edges, mode = mode, testing = testing, white = white()) }
                } else if (old.mode != mode || old.testing != testing || old.white != white()) {
                    Status.set { it.copy(mode = mode, testing = testing, white = white()) }
                }
            }
            next += FRAME_NS
            val wait = next - System.nanoTime()
            if (wait > 0) java.util.concurrent.locks.LockSupport.parkNanos(wait) else next = System.nanoTime()
        }
    }

    /**
     * While [session] runs: every [GUARD_MS], and within [GUARD_SOON_MS] after a ping to WLED stalls, looks for an
     * app that keeps the TV's radio scanning, and ends the known case (see [WifiGuard]), as the shell user.
     */
    private fun guardWifi(session: AtomicBoolean) {
        var last = SystemClock.elapsedRealtime()
        var next = last + GUARD_FIRST_MS
        try {
            while (session.get()) {
                Thread.sleep(250)
                val now = SystemClock.elapsedRealtime()
                // After a stall: soon while Settings runs a Wi-Fi tracker, otherwise there's little to find.
                val soon = if (wifiGuard.watching) GUARD_SOON_MS else GUARD_IDLE_SOON_MS
                if (now < next && !(guardSoon && now - last >= soon)) continue
                guardSoon = false
                last = now
                next = now + GUARD_MS
                val found = try {
                    // A connection of its own for each look: the session's carries the daemon's readings, which
                    // would wait on this thread while it reads, and dadb quietly reconnects when used after closing.
                    adb.connect().use { c ->
                        wifiGuard.check({ command -> c.shell(command).output }, stalled = now - stalledAt < STALL_RECENT_MS)
                    }
                } catch (e: Exception) {
                    if (session.get()) Log.w(TAG, "Wi-Fi guard: ${e.message}")
                    null
                } ?: continue
                Log.i(TAG, "Wi-Fi: $found")
                guardNote = found
                guardNoteAt = SystemClock.elapsedRealtime()
            }
        } catch (_: InterruptedException) {
        }
    }

    /**
     * While [session] runs: pings WLED 4 times a second. The round trip is ~1-10 ms on a quiet radio and 50-300 ms
     * while the TV scans; that goes to the stall log and to the strip's card, and a slow one wakes the guard.
     */
    private fun probeWifi(session: AtomicBoolean) {
        var address: java.net.InetAddress? = null
        var addressIp = ""
        var windowMax = 0L
        var windowAnswered = 0
        var windowStart = SystemClock.elapsedRealtime()
        try {
            while (session.get()) {
                val ip = settings.espIp
                if (ip != addressIp) {
                    addressIp = ip
                    address = runCatching { java.net.InetAddress.getByName(ip) }.getOrNull()
                }
                val target = address
                val t0 = System.nanoTime()
                val answered = target != null && knock(target)
                val ns = System.nanoTime() - t0
                if (target != null) {
                    timing.ping(ns, answered)
                    if (answered) {
                        windowMax = maxOf(windowMax, ns)
                        windowAnswered++
                    }
                    // A lost ping alone may be one lost packet; a slow answer is the radio away from its channel.
                    if (answered && ns > PROBE_STALL_NS) {
                        stalledAt = SystemClock.elapsedRealtime()
                        guardSoon = true
                    }
                }
                val now = SystemClock.elapsedRealtime()
                if (now - windowStart >= PROBE_SHOW_MS) {
                    val ms = windowMax / 1_000_000
                    val stalling = windowAnswered == 0 || ms > PROBE_STALL_NS / 1_000_000
                    // Short: one line of the strip's card.
                    val text = when {
                        target == null -> ""
                        windowAnswered == 0 -> "Wi-Fi: brak odpowiedzi WLED"
                        stalling -> "Wi-Fi: skoki do $ms ms"
                        else -> "Wi-Fi: do $ms ms"
                    }
                    val note = guardNote.takeIf { now - guardNoteAt < GUARD_NOTE_MS }.orEmpty()
                    if (session.get()) Status.set { it.copy(wifi = text, wifiOk = target == null || !stalling, note = note) }
                    windowMax = 0
                    windowAnswered = 0
                    windowStart = now
                }
                Thread.sleep((PROBE_MS - ns / 1_000_000).coerceAtLeast(20))
            }
        } catch (_: InterruptedException) {
        }
    }

    /**
     * One ping to WLED as a TCP connection attempt to a port it doesn't listen on, which it answers at once with a
     * reset. (InetAddress.isReachable waits out its whole timeout whenever an ICMP echo goes unanswered, so it gave
     * 1 s "round trips".) Returns whether WLED answered within [PROBE_TIMEOUT_MS].
     */
    private fun knock(address: java.net.InetAddress): Boolean = try {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress(address, PROBE_PORT), PROBE_TIMEOUT_MS) }
        true // something listens there after all: an answer too
    } catch (e: java.net.ConnectException) {
        (e.cause as? android.system.ErrnoException)?.errno == android.system.OsConstants.ECONNREFUSED
    } catch (e: java.io.IOException) {
        false
    }

    private fun testing() = SystemClock.elapsedRealtime() < testUntil

    private fun white() = SystemClock.elapsedRealtime() < whiteUntil

    private fun gainsOf(s: Settings): FloatArray {
        val c = Calibration.gains(s)
        return FloatArray(3) { c[it] * s.brightness / 100f }
    }

    /** Dims the last frame to black over the fade-out time (standby, Ambilight switched off), instead of at once. */
    private fun fadeOut() {
        val from = lastLeds ?: return
        lastLeds = null
        val ms = settings.fadeOutMs
        if (ms <= 0) return
        val out = IntArray(from.size)
        val levels = Picture.Levels().apply { seed(from) }
        val start = SystemClock.elapsedRealtime()
        while (true) {
            val x = (SystemClock.elapsedRealtime() - start).toFloat() / ms
            if (x >= 1f) break
            val k = (1f - x) * (1f - x)
            for (i in from.indices) {
                var rgb = 0
                for (c in 0 until 3) rgb = (rgb shl 8) or levels.level(i * 3 + c, i, (from[i] shr (16 - 8 * c) and 0xff) * k)
                out[i] = rgb
            }
            ddp.sendFrame(out)
            Thread.sleep(FRAME_NS / 1_000_000)
        }
    }

    /** "S reads=117.5 failed=0 bars=0,276" -> "odczyt sprzętowy, 118 punktów/s, obraz 2.39:1, pasy pominięte" */
    private fun describeStats(line: String): String {
        val fields = line.substring(2).split(' ').associate { it.substringBefore('=') to it.substringAfter('=') }
        val reads = fields["reads"]?.toFloatOrNull()?.let { Math.round(it) } ?: 0
        val bars = fields["bars"]?.split(',')?.mapNotNull { it.toIntOrNull() }?.takeIf { it.size == 2 && it.any { b -> b != 0 } }
        val failed = fields["failed"]?.toIntOrNull() ?: 0
        return buildString {
            append("odczyt sprzętowy, $reads punktów/s")
            if (bars != null) {
                val (w, h) = panel
                val ratio = (w - 2f * bars[0]) / (h - 2f * bars[1]).coerceAtLeast(1f)
                append(String.format(java.util.Locale.ROOT, ", obraz %.2f:1, pasy pominięte", ratio))
            }
            if (failed > 0) append(", $failed nieudanych odczytów")
        }
    }

    private fun restartSession() {
        runCatching { session?.close() }
        synchronized(wake) { wake.notifyAll() }
    }

    private fun idle(ms: Long) = synchronized(wake) { wake.wait(ms) }

    private fun describe(e: Exception): String {
        val msg = e.message ?: e.javaClass.simpleName
        return when {
            msg.contains("ECONNREFUSED") || msg.contains("Connection refused") ->
                "Debugowanie sieciowe (ADB na porcie 5555) jest wyłączone"
            else -> msg
        }
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("ambilight", "Ambilight", NotificationManager.IMPORTANCE_MIN))
        return Notification.Builder(this, "ambilight")
            .setContentTitle("Ambilight")
            .setContentText("Taśma LED podąża za obrazem")
            .setSmallIcon(R.drawable.icon)
            .build()
    }

    companion object {
        const val ACTION_TEST = "local.ambilight.TEST"
        const val ACTION_WHITE = "local.ambilight.WHITE"
        /** How often the preview on the screen gets new colours. */
        private const val PREVIEW_MS = 100L
        /** A little longer than the TV keeps its debugging dialog up (30 s). */
        private const val AUTH_TIMEOUT_MS = 35_000L

        /** The strip gets a frame every 1/120 s: a new reading waits 4 ms on average for the next packet. */
        private const val FRAME_NS = 8_333_333L

        /**
         * The Wi-Fi guard looks this soon after a session starts, then this often (the scan log is a few hundred kB
         * of work for system_server)...
         */
        private const val GUARD_FIRST_MS = 5_000L
        private const val GUARD_MS = 60_000L
        /**
         * ...and after a stalled ping (every scan stalls them), once this long has passed since its last look: Settings
         * scanning every 10 s is seen at its second scan and stopped at its third, ~20-30 s after it started.
         */
        private const val GUARD_SOON_MS = 5_000L
        /** ...or this long when Settings had no Wi-Fi tracker at the last look (a slow WLED stalls every ping). */
        private const val GUARD_IDLE_SOON_MS = 10_000L
        /** A stalled ping this recent means scans are hurting the strip now (a scan lasts ~5 s, Settings' every 10 s). */
        private const val STALL_RECENT_MS = 30_000L
        /** How long the guard's last finding stays on the start screen. */
        private const val GUARD_NOTE_MS = 10 * 60_000L
        /** Pings to WLED: this often, waiting this long for an answer; slower than this counts as a stall. */
        private const val PROBE_MS = 250L
        private const val PROBE_TIMEOUT_MS = 1_000
        /** The discard port: WLED doesn't listen on it. */
        private const val PROBE_PORT = 9
        private const val PROBE_STALL_NS = 50_000_000L
        /** The ping summary under the strip's status is renewed this often. */
        private const val PROBE_SHOW_MS = 5_000L
        /** The daemon's stats line (readings per segment and more) goes to the log this often. */
        private const val STATS_LOG_MS = 30_000L
    }
}
