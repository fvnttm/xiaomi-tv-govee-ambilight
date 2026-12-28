package local.ambilight

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow

/** What the screen shows; written by the service threads. */
object Status {
    data class State(
        val adb: String = "—",
        val picture: String = "—",
        val strip: String = "—",
        /** Wi-Fi to WLED while a session runs: the slowest ping of the last few seconds; empty otherwise. */
        val wifi: String = "",
        /** False while pings to WLED stall (the strip stutters). */
        val wifiOk: Boolean = true,
        /** What the Wi-Fi guard did lately (it stopped Settings scanning in the background...); empty: nothing. */
        val note: String = "",
        val mode: String = "—",
        val problem: String = "",
        val segments: List<Int> = List(SEGMENTS) { 0 },
        /** The segment test is lighting the strip. */
        val testing: Boolean = false,
        /** The white test is lighting the strip (calibration). */
        val white: Boolean = false,
    )

    val state = MutableStateFlow(State())

    /** Updates the state and logs text changes (adb logcat -s Ambilight) so problems can be read without the screen. */
    fun set(change: (State) -> State) = synchronized(this) {
        val old = state.value
        val new = change(old)
        state.value = new
        if (new.copy(segments = old.segments) != old) {
            Log.i(TAG, "mode=${new.mode} | picture=${new.picture} | strip=${new.strip} | wifi=${new.wifi} | adb=${new.adb} | problem=${new.problem} | note=${new.note}")
        }
    }
}
