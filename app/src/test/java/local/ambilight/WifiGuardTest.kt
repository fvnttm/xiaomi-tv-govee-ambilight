package local.ambilight

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WifiGuardTest {
    /** A request line as `dumpsys wifiscanner` printed it on the TV while Settings kept scanning. */
    private fun request(time: String, pkg: String = WifiGuard.SETTINGS, uid: Int = 1000) =
        "2026-12-23T$time - addSingleScanRequest: ClientInfo[uid=$uid, package=$pkg, " +
            "com.android.server.wifi.scanner.WifiScannerInternal\$ScanListener@261b126],WorkSource{$uid $pkg}, " +
            "ScanSettings {  type:HIGH ACCURACY band:24Ghz & 5Ghz (DFS incl) & 6Ghz & 60Ghz ignoreLocationSettings:false " +
            "period:0 reportEvents:3 numBssidsPerScan:0 maxScansToCache:0 rnrSetting:0 6GhzPscOnlyEnabled:false channels:[  ]  } "

    private fun requests(vararg times: String, pkg: String = WifiGuard.SETTINGS) =
        times.joinToString("\n") { request(it, pkg) }

    private val settingsEvery10s = requests("00:32:02.217119", "00:32:12.246207", "00:32:22.272748", "00:32:32.299715")

    /** What the TV answered while a film played in another app with Settings scanning in the background. */
    private fun safety(
        top: String = "com.nuvio.tv/.launcher.AppIconDefault",
        focus: String = "com.nuvio.tv/com.nuvio.tv.launcher.AppIconDefault",
        extraActivity: String? = null,
        services: List<String> = listOf(".accessories.BluetoothDevicesService"),
        setup: String = "1",
    ) = buildString {
        appendLine("== activities")
        appendLine("    topResumedActivity=ActivityRecord{70f4e8 u0 $top t743}")
        extraActivity?.let { appendLine("    * Hist  #0: ActivityRecord{1b2c3d u0 $it t12}") }
        appendLine("== focus")
        appendLine("  mCurrentFocus=Window{610e401 u0 $focus}")
        appendLine("  mFocusedApp=ActivityRecord{70f4e8 u0 $top t743}")
        appendLine("== home")
        appendLine("priority=0 preferredOrder=0 match=0x108000 specificIndex=-1 isDefault=true")
        appendLine("com.gathin.tvhome/.MainActivity")
        appendLine("== services")
        for (s in services) appendLine("  * ServiceRecord{9c04433 u0 com.android.tv.settings/$s}")
        appendLine("== setup")
        appendLine(setup)
    }

    /** A shell that answers like the TV and records the commands it was given. */
    private class FakeTv(var clock: String, var scans: String, var safety: String, var trackers: Int? = 1) {
        val commands = ArrayList<String>()
        var survivesStopApp = false
        var date = "2026-12-23"
        fun run(command: String): String {
            commands += command
            return when (command) {
                WifiGuard.STATE_COMMAND -> "${date}T$clock\n" + (trackers?.let { "trackers $it\n" } ?: "")
                WifiGuard.SCANS_COMMAND -> scans
                WifiGuard.SAFETY_COMMAND -> safety
                WifiGuard.stopCommand(WifiGuard.SETTINGS) -> if (survivesStopApp) "4321\n" else ""
                else -> ""
            }
        }
        fun stops() = commands.filter { it.contains("am stop-app") || it.contains("am force-stop") }
    }

    private fun scanningTv() = FakeTv("00:32:40", settingsEvery10s, safety())

    /** The Settings scan that comes 10 s after the last one in [settingsEvery10s], looked at 10 s later. */
    private fun FakeTv.nextScan() {
        clock = "00:32:50"
        scans = settingsEvery10s + "\n" + request("00:32:42.326001")
    }

    @Test
    fun parsesTheScanLogAndClockOfTheTv() {
        val r = WifiGuard.requestsOf(settingsEvery10s)
        assertEquals(4, r.size)
        assertEquals(WifiGuard.SETTINGS, r[0].pkg)
        assertEquals(1000, r[0].uid)
        assertEquals(10_029, r[1].at - r[0].at) // 00:32:02.217 -> 00:32:12.246
        assertEquals(WifiGuard.clockOf("2026-12-23T00:32:40\ntrackers 1")!! - 38_000, r[0].at / 1000 * 1000)
        assertEquals(1, WifiGuard.trackersOf("2026-12-23T00:32:40\ntrackers 1"))
        assertEquals(0, WifiGuard.trackersOf("2026-12-23T00:32:40\n"))
    }

    @Test
    fun theSecondScanWithin30sCountsAndASingleScanDoesNot() {
        val r = WifiGuard.requestsOf(settingsEvery10s + "\n" + request("00:32:30.000000", "android"))
        val now = WifiGuard.clockOf("2026-12-23T00:32:40")!!
        assertEquals(mapOf(WifiGuard.SETTINGS to 3), WifiGuard.scanners(r, now)) // :12, :22, :32 (:02 is older)
        assertEquals(mapOf(WifiGuard.SETTINGS to 2), WifiGuard.scanners(r.take(2), WifiGuard.clockOf("2026-12-23T00:32:13")!!))
        assertTrue(WifiGuard.scanners(r.take(1), WifiGuard.clockOf("2026-12-23T00:32:03")!!).isEmpty())
        assertTrue(WifiGuard.scanners(r, now + 60_000).isEmpty())
    }

    @Test
    fun stopsSettingsWhenItKeepsScanningWithNothingOfItInUse() {
        val tv = scanningTv()
        val guard = WifiGuard()
        assertNull(guard.check(tv::run, stalled = true)) // first seen idle: wait for its next scan
        assertTrue(tv.stops().isEmpty())
        tv.nextScan()
        assertTrue(guard.check(tv::run, stalled = true)!!.contains("zatrzymane"))
        assertEquals(listOf(WifiGuard.stopCommand(WifiGuard.SETTINGS)), tv.stops())
        // The old requests stay in the log, but they are from before the stop.
        tv.commands.clear()
        tv.clock = "00:33:00"
        assertNull(guard.check(tv::run, stalled = true))
        assertTrue(tv.stops().isEmpty())
    }

    @Test
    fun leavesSettingsAloneWhenItStopsScanningAfterTheUserLeftIt() {
        // The user browsed the network page (scans every 10 s) and went back to the film: the scans stop.
        val tv = scanningTv()
        val guard = WifiGuard()
        assertNull(guard.check(tv::run, stalled = true))
        tv.clock = "00:32:55" // no scan since
        assertNull(guard.check(tv::run, stalled = true))
        assertTrue(tv.stops().isEmpty())
    }

    @Test
    fun leavesSettingsAloneWhenTheStripIsFine() {
        val tv = scanningTv() // e.g. the TV is on Ethernet: the scans don't stall anything
        val guard = WifiGuard()
        assertNull(guard.check(tv::run, stalled = false))
        tv.nextScan()
        assertNull(guard.check(tv::run, stalled = false))
        assertTrue(tv.stops().isEmpty())
    }

    @Test
    fun readsTheScanLogOnlyWhenThereIsSomethingToLookFor() {
        val tv = FakeTv("00:32:40", settingsEvery10s, safety(), trackers = null) // Settings not running
        assertNull(WifiGuard().check(tv::run, stalled = false))
        assertEquals(listOf(WifiGuard.STATE_COMMAND), tv.commands)
    }

    @Test
    fun neverStopsSettingsWhileAnyOfItIsInUse() {
        val inUse = listOf(
            safety(top = "com.android.tv.settings/.MainSettings", focus = "com.android.tv.settings/.MainSettings"),
            safety(extraActivity = "com.android.tv.settings/.accessories.BluetoothPairingDialog"), // in another task
            safety(focus = "com.android.tv.settings"), // a panel over the film has focus
            safety(top = "com.gathin.tvhome/.MainActivity", focus = "com.gathin.tvhome/.MainActivity"), // home screen
            safety(services = listOf(".accessories.BluetoothDevicesService", ".device.storage.SettingsStorageService\$Impl")),
            safety(setup = "0"),
            "", // the screen can't be told
        )
        for (s in inUse) {
            val tv = FakeTv("00:32:40", settingsEvery10s, s)
            val guard = WifiGuard()
            assertNull(s, guard.check(tv::run, stalled = true))
            tv.nextScan()
            tv.clock = "00:33:20" // past the pause after finding it in use
            assertNull(s, guard.check(tv::run, stalled = true))
            assertTrue(s, tv.stops().isEmpty())
        }
    }

    @Test
    fun idleServicesOfSettingsDoNotCountAsUse() {
        assertTrue(WifiGuard.safeToStop(safety(services = listOf(".accessories.BluetoothDevicesService",
            "com.xiaomi.gtv.settings.slice.service.MainSliceService", "androidx.room.MultiInstanceInvalidationService"))))
        assertTrue(WifiGuard.safeToStop(safety(services = emptyList())))
    }

    @Test
    fun forceStopsOnlyWhenTheProcessOutlivesStopApp() {
        val tv = scanningTv().apply { survivesStopApp = true }
        val guard = WifiGuard()
        guard.check(tv::run, stalled = true)
        tv.nextScan()
        assertTrue(guard.check(tv::run, stalled = true)!!.contains("zatrzymane"))
        assertEquals(listOf(WifiGuard.stopCommand(WifiGuard.SETTINGS), "am force-stop ${WifiGuard.SETTINGS}"), tv.stops())
    }

    @Test
    fun backsOffAndGivesUpWhenSettingsKeepsComingBack() {
        val tv = scanningTv()
        val guard = WifiGuard()
        /** Settings scanning again in minute [minute] after the first stop: seen idle, then its next scan. */
        fun scanningAt(minute: Int): String? {
            val hm = "%02d:%02d".format((32 + minute) / 60, (32 + minute) % 60)
            tv.clock = "$hm:35"
            tv.scans = requests("$hm:12.1", "$hm:22.1", "$hm:32.1")
            guard.check(tv::run, stalled = true)?.let { return it }
            tv.clock = "$hm:45"
            tv.scans = requests("$hm:12.1", "$hm:22.1", "$hm:32.1", "$hm:42.1")
            return guard.check(tv::run, stalled = true)
        }
        assertTrue(scanningAt(0)!!.contains("zatrzymane"))
        assertNull(scanningAt(2)) // within 5 min of the last stop: wait
        assertTrue(scanningAt(6)!!.contains("zatrzymane"))
        assertTrue(scanningAt(12)!!.contains("zatrzymane"))
        assertTrue(scanningAt(18)!!.contains("otwórz raz")) // a 4th time within the hour: give up, and say so
        assertNull(scanningAt(30))
        assertEquals(3, tv.stops().size)
    }

    @Test
    fun otherScanningAppsAreReportedOnceAndNeverStopped() {
        val other = requests("00:32:02.1", "00:32:12.1", "00:32:22.1", pkg = "com.example.scanner")
        val tv = FakeTv("00:32:30", other, safety(), trackers = null)
        val guard = WifiGuard()
        assertTrue(guard.check(tv::run, stalled = true)!!.contains("com.example.scanner"))
        assertNull(guard.check(tv::run, stalled = true))
        assertTrue(tv.stops().isEmpty())
    }

    @Test
    fun aClockThatWentBackDoesNotBlindTheGuard() {
        val tv = scanningTv()
        val guard = WifiGuard()
        guard.check(tv::run, stalled = true)
        tv.nextScan()
        assertTrue(guard.check(tv::run, stalled = true)!!.contains("zatrzymane")) // at 2026-12-23T00:32:50
        // The clock is corrected back to the evening before, and Settings scans again (after a reboot, say).
        fun yesterday(vararg times: String) = times.joinToString("\n") { request(it).replace("2026-12-23T", "2026-12-22T") }
        tv.date = "2026-12-22"
        tv.clock = "23:40:35"
        tv.scans = yesterday("23:40:12.1", "23:40:22.1", "23:40:32.1")
        assertNull(guard.check(tv::run, stalled = true)) // seen idle: not blinded by a stop time "in the future"
        tv.clock = "23:40:45"
        tv.scans = yesterday("23:40:12.1", "23:40:22.1", "23:40:32.1", "23:40:42.1")
        assertTrue(guard.check(tv::run, stalled = true)!!.contains("zatrzymane"))
    }

    @Test
    fun withoutTheClockLineNothingIsJudged() {
        val commands = ArrayList<String>()
        val shell: (String) -> String = { command -> commands += command; "trackers 1" }
        assertNull(WifiGuard().check(shell, stalled = true))
        assertEquals(listOf(WifiGuard.STATE_COMMAND), commands)
        assertFalse(commands.any { it.contains("am stop-app") || it.contains("am force-stop") })
    }

    @Test
    fun namesOtherScannersAtMostOnceAMinuteWhenSettingsIsQuiet() {
        val other = requests("00:32:02.1", "00:32:12.1", "00:32:22.1", pkg = "com.example.scanner")
        val tv = FakeTv("00:32:30", other, safety(), trackers = null)
        val guard = WifiGuard()
        guard.check(tv::run, stalled = true)
        tv.commands.clear()
        tv.clock = "00:32:50" // still stalling (a slow WLED): the scan log isn't read again so soon
        assertNull(guard.check(tv::run, stalled = true))
        assertEquals(listOf(WifiGuard.STATE_COMMAND), tv.commands)
        assertFalse(guard.watching)
    }
}
