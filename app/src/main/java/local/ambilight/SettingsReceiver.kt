package local.ambilight

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Changes settings from a computer, for trying them out without the remote:
 *   adb shell am broadcast -n local.ambilight/.SettingsReceiver --es read_speed MAX
 *   adb shell am broadcast -n local.ambilight/.SettingsReceiver --es sampling PRECISE
 * Only the shell user (and the system) may send it: it needs android.permission.DUMP. The service picks the change up
 * like one made on the TV.
 */
class SettingsReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val config = Config(context)
        var s = config.read()
        intent.getStringExtra("read_speed")?.let { v -> ReadSpeed.entries.firstOrNull { it.name == v }?.let { s = s.copy(speed = it) } }
        intent.getStringExtra("sampling")?.let { v -> Sampling.entries.firstOrNull { it.name == v }?.let { s = s.copy(sampling = it) } }
        config.write(s)
        resultData = "read_speed=${s.speed.name} sampling=${s.sampling.name}"
    }
}
