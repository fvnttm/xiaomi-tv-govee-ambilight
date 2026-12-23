package local.ambilight

import java.time.LocalDateTime
import java.time.ZoneOffset

/**
 * Keeps other apps' Wi-Fi scans from making the strip stutter.
 *
 * A scan takes the TV's radio off its channel for ~250 ms at a time over ~5 s. Frames for the strip wait meanwhile
 * and then arrive together, so the strip stands still and jumps. Measured on the TV: the system settings app
 * ([SETTINGS]) asked for a full scan every 10 s with no Settings screen open, for hours, and the strip stuttered
 * 5 s out of every 10 (pings to the router p90 260 ms instead of 1 ms). The cause, found in its code: whenever its
 * process starts (at boot, or when Android restarts it after freeing memory), Xiaomi's preload resumes the main
 * Settings page with no screen, and that page runs a Wi-Fi tracker scanning every 10 s. Its own "app not visible"
 * check doesn't stop it, because a foreground service keeps the process important; it ends only when a Settings
 * screen is opened, or with the process.
 *
 * So when Settings keeps scanning with nothing of it in use, and the scans stall the pings to WLED, its process is
 * stopped with `am stop-app`. That ends its services too: until the next boot (or until the Bluetooth accessories
 * page is opened) there are no "<device> connected" toasts for Bluetooth audio and the accessories list may be
 * stale; nothing else of it runs in the background. Settings starts again when it is opened. `am force-stop` is
 * used only if the process outlives stop-app: it also cancels the app's alarms and jobs and marks the package
 * stopped, so its boot receiver stays off until Settings is opened.
 *
 * Android itself doesn't scan while the strip streams (connected scans are skipped for a strong signal and for
 * traffic above 16 packets/s). Other apps rarely do (Google Play services, for the Assistant's location: one scan
 * about every 30 minutes, ~3 s of stutter); they are only reported.
 *
 * Each [check] gets a shell (one command as the shell user, returning its standard output).
 */
class WifiGuard {
    /** When the guard last stopped Settings (the TV's local time, see [clockOf]): requests before it are history. */
    private var stoppedAt = Long.MIN_VALUE
    /** When it stopped Settings within the last hour. */
    private val stops = ArrayDeque<Long>()
    /** Settings kept coming back: the guard only reports it now. */
    private var gaveUp = false
    /**
     * When Settings was first seen scanning with nothing of it in use (MIN_VALUE: not seen). It is stopped only for
     * a scan that started after that: scans made while the user was in Settings don't count, and once the user
     * leaves Settings its scanning stops by itself.
     */
    private var idleSince = Long.MIN_VALUE
    /** Settings was in use at this time: no need to look again for a while ([NEVER]: not seen in use). */
    private var inUseAt = NEVER
    /** Apps already reported as scanning, so each is reported once. */
    private val reported = HashSet<String>()
    /** When the scan log was last read only to name whoever scanned ([NEVER]: not yet). */
    private var namedAt = NEVER

    /** Settings runs a Wi-Fi tracker (as of the last check): stalls are worth a quick look. */
    @Volatile var watching = false
        private set

    /**
     * One check. [stalled]: a ping to WLED stalled lately, so a scan is hurting the strip right now. Returns what it
     * did or found, for the log and the screen; null when all is well.
     */
    @Synchronized
    fun check(shell: (String) -> String, stalled: Boolean): String? {
        val state = shell(STATE_COMMAND)
        val now = clockOf(state) ?: return null
        if (now < stoppedAt) { // the TV's clock went back: forget times that are now in the future
            stoppedAt = Long.MIN_VALUE
            stops.clear()
            idleSince = Long.MIN_VALUE
            inUseAt = NEVER
            namedAt = NEVER
        }
        val trackers = trackersOf(state)
        watching = trackers > 0
        if (trackers == 0) {
            idleSince = Long.MIN_VALUE
            // The scan log costs system_server a few hundred kB of text: without a tracker in Settings, read it only
            // to name whoever scanned when a ping stalled, at most once a minute (a slow WLED stalls every ping).
            if (!stalled || now - namedAt < NAMING_MS) return null
            namedAt = now
        }
        val requests = requestsOf(shell(SCANS_COMMAND)).filter { it.at > stoppedAt }
        val busy = scanners(requests, now)
        val notes = ArrayList<String>(2)
        val settingsScans = busy[SETTINGS]
        if (settingsScans != null && trackers > 0) {
            val latest = requests.filter { it.pkg == SETTINGS }.maxOf { it.at }
            stopSettings(shell, settingsScans, latest, stalled, now)?.let(notes::add)
        }
        for ((pkg, count) in busy) {
            if (pkg != SETTINGS && reported.add(pkg)) {
                notes += "$pkg skanował Wi-Fi $count razy w ${WINDOW_MS / 1000} s, taśma może wtedy przycinać"
            }
        }
        return notes.joinToString("; ").ifEmpty { null }
    }

    private fun stopSettings(shell: (String) -> String, count: Int, latest: Long, stalled: Boolean, now: Long): String? {
        // Not hurting the strip (e.g. the TV is on Ethernet), or the user was just in Settings: leave it.
        if (!stalled || gaveUp || now - inUseAt < IN_USE_PAUSE_MS) return null
        while (stops.isNotEmpty() && now - stops.first() > HOUR_MS) stops.removeFirst()
        if (stops.isNotEmpty() && now - stops.last() < BACKOFF_MS) return null
        if (!safeToStop(shell(SAFETY_COMMAND))) {
            inUseAt = now
            idleSince = Long.MIN_VALUE
            return null
        }
        if (idleSince == Long.MIN_VALUE || idleSince > now) {
            idleSince = now // first seen idle: stop it at its next scan, if it keeps going
            return null
        }
        if (latest <= idleSince) return null // no scan since: it may have stopped by itself
        if (stops.size >= MAX_STOPS_PER_HOUR) {
            gaveUp = true
            return "Ustawienia TV ciągle wznawiają skanowanie Wi-Fi; otwórz raz dowolny ekran Ustawień, to je wyłączy"
        }
        if (shell(stopCommand(SETTINGS)).isNotBlank()) shell("am force-stop $SETTINGS")
        stoppedAt = now
        stops.addLast(now)
        idleSince = Long.MIN_VALUE
        return "Ustawienia TV skanowały Wi-Fi w tle ($count razy w ${WINDOW_MS / 1000} s), zatrzymane"
    }

    /** A scan request: when ([clockOf]'s time base), by whom. */
    data class Request(val at: Long, val uid: Int, val pkg: String)

    companion object {
        const val SETTINGS = "com.android.tv.settings"

        /**
         * The TV's local time, then how many Wi-Fi trackers Settings runs ("trackers N"; nothing when it isn't
         * running). Thread names are cut to 15 characters: "WifiTracker{1a2".
         */
        const val STATE_COMMAND = "date +%Y-%m-%dT%H:%M:%S; P=\$(pidof $SETTINGS); " +
            "[ -n \"\$P\" ] && echo \"trackers \$(cat /proc/\$P/task/*/comm 2>/dev/null | grep -c '^WifiTracker{')\""

        /**
         * Only the scan requests, newest last. Every command lets grep read the whole dump: a reader that quits
         * early (head, grep -m) makes system_server log a broken-pipe stack trace.
         */
        const val SCANS_COMMAND = "dumpsys wifiscanner | grep ' - addSingleScanRequest: ' | tail -n 60"

        /**
         * What must be checked before stopping Settings, each part under its own heading: every activity record of
         * Settings in any task (a menu, Wi-Fi password entry, remote pairing, a storage format...) and the app on
         * screen, the focused window (a panel over another app), the home app, the services Settings runs, and
         * whether the TV's setup is complete.
         */
        val SAFETY_COMMAND =
            "echo '== activities'; dumpsys activity activities | " +
                "grep -E 'topResumedActivity|ActivityRecord\\{[^}]* ${SETTINGS.replace(".", "\\.")}/'; " +
                "echo '== focus'; dumpsys window displays | grep -E 'mCurrentFocus|mFocusedApp'; " +
                "echo '== home'; cmd package resolve-activity --brief -a android.intent.action.MAIN " +
                "-c android.intent.category.HOME | tail -n 1; " +
                "echo '== services'; dumpsys activity services $SETTINGS | grep 'ServiceRecord{'; " +
                "echo '== setup'; settings get secure user_setup_complete"

        /**
         * Stops [pkg] gently and waits up to 3 s for that process to end; prints its id if it is still there (a new
         * process started meanwhile doesn't count: it is looked at in later checks).
         */
        fun stopCommand(pkg: String) = "P=\$(pidof $pkg); am stop-app $pkg >/dev/null 2>&1; " +
            "for i in 1 2 3 4 5 6; do [ -n \"\$P\" ] && [ -d /proc/\$P ] || break; sleep 0.5; done; " +
            "[ -n \"\$P\" ] && [ -d /proc/\$P ] && echo \$P"

        /** Services of Settings that may run while nothing of it is in use. */
        val IDLE_SERVICES = listOf("BluetoothDevicesService", "MainSliceService", "MultiInstanceInvalidationService")

        /** An app asking for this many scans within [WINDOW_MS] keeps the radio scanning (Settings: every 10 s). */
        const val MIN_SCANS = 2
        const val WINDOW_MS = 30_000L
        /** At most one stop per this long, and [MAX_STOPS_PER_HOUR]; then it is only reported. */
        const val BACKOFF_MS = 5 * 60_000L
        const val MAX_STOPS_PER_HOUR = 3
        /** After finding Settings in use, it isn't looked at again for this long. */
        const val IN_USE_PAUSE_MS = 30_000L
        /** The scan log is read to name other scanners at most this often. */
        const val NAMING_MS = 60_000L
        private const val HOUR_MS = 3_600_000L
        /** Long ago, yet far enough from Long.MIN_VALUE that "now - NEVER" doesn't overflow. */
        private const val NEVER = Long.MIN_VALUE / 4
        /** A request stamped this much after the clock line still counts (the clock is read first). */
        private const val CLOCK_SLACK_MS = 5_000L

        private val CLOCK = Regex("""^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d$""")
        private val TRACKERS = Regex("""^trackers (\d+)$""")
        private val REQUEST = Regex(
            """^(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d+)?) - addSingleScanRequest: ClientInfo\[uid=(\d+), package=([^,\]\s]+)""",
        )
        private val SERVICE = Regex("""ServiceRecord\{\S+ u\d+ ${Regex.escape(SETTINGS)}/(\S+?)\}""")

        /**
         * Local date-times as ms on one time base: the scan log and `date` both use the TV's local time, so they
         * compare without knowing its time zone.
         */
        private fun ms(localDateTime: String): Long? = runCatching {
            LocalDateTime.parse(localDateTime).toInstant(ZoneOffset.UTC).toEpochMilli()
        }.getOrNull()

        /** The TV's local time from the `date` line of a command's output; null if it isn't there. */
        fun clockOf(text: String): Long? =
            text.lineSequence().map { it.trim() }.firstOrNull { CLOCK.matches(it) }?.let(::ms)

        /** Wi-Fi trackers running in Settings, from [STATE_COMMAND]'s output (0: none, or not running). */
        fun trackersOf(text: String): Int =
            text.lineSequence().mapNotNull { TRACKERS.find(it.trim()) }.firstOrNull()?.groupValues?.get(1)?.toInt() ?: 0

        fun requestsOf(text: String): List<Request> = text.lineSequence().mapNotNull { line ->
            val m = REQUEST.find(line.trim()) ?: return@mapNotNull null
            val at = ms(m.groupValues[1]) ?: return@mapNotNull null
            Request(at, m.groupValues[2].toInt(), m.groupValues[3])
        }.toList()

        /** Apps that asked for at least [MIN_SCANS] scans in the [WINDOW_MS] up to [now], with their counts. */
        fun scanners(requests: List<Request>, now: Long): Map<String, Int> =
            requests.filter { now - it.at in -CLOCK_SLACK_MS..WINDOW_MS }
                .groupingBy { it.pkg }.eachCount().filterValues { it >= MIN_SCANS }

        /**
         * From [SAFETY_COMMAND]'s output: whether Settings can be stopped without breaking anything the user is
         * doing. Anything missing or unexpected counts as no.
         */
        fun safeToStop(text: String): Boolean {
            val parts = HashMap<String, MutableList<String>>()
            var part = ""
            for (raw in text.lines()) {
                val line = raw.trim()
                if (line.startsWith("== ")) part = line.removePrefix("== ") else if (line.isNotEmpty()) parts.getOrPut(part) { ArrayList() } += line
            }
            val activities = parts["activities"] ?: return false
            val top = activities.firstOrNull { it.contains("topResumedActivity=") } ?: return false
            // Any record of Settings, in any task: a menu or a flow that is still open (or about to open).
            if (activities.any { owns(it, SETTINGS) }) return false
            val focus = parts["focus"] ?: return false
            if (focus.any { owns(it, SETTINGS) }) return false
            // The home screen may show Settings' panels (slices).
            val home = parts["home"]?.lastOrNull()?.substringBefore('/')?.takeIf { it.isNotEmpty() && !it.contains(' ') } ?: return false
            if (owns(top, home) || focus.any { owns(it, home) }) return false
            val services = parts["services"].orEmpty().mapNotNull { SERVICE.find(it)?.groupValues?.get(1) }
            if (services.any { name -> IDLE_SERVICES.none { name.endsWith(it) } }) return false
            return parts["setup"]?.firstOrNull() == "1"
        }

        /** Whether a dumped record or window line ("… u0 pkg/…" or "… u0 pkg}") belongs to [pkg]. */
        private fun owns(line: String, pkg: String) = line.contains(" $pkg/") || line.contains(" $pkg}")
    }
}
