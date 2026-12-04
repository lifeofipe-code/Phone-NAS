package app.phonenas

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Restarts NAS mode after a reboot or app update if it was running and "Start on boot" is on. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val cfg = NasConfig(ctx)
        if (cfg.autostart && cfg.wantRunning && (cfg.rootUri != null || cfg.storageMode == "all")) {
            try { NasService.start(ctx) } catch (_: Exception) {}
        }
    }
}
