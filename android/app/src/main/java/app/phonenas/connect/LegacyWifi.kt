package app.phonenas.connect

import android.content.Context
import android.net.wifi.WifiConfiguration
import android.net.wifi.WifiManager

/**
 * Android 9 and older (e.g. Android 7 phones): apps may still join a Wi-Fi network themselves, so the phone
 * switches straight to the NAS hotspot or the house Wi-Fi - no Settings screen needed. Newer Android forbids this.
 */
@Suppress("DEPRECATION")
object LegacyWifi {
    private fun wm(ctx: Context) = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager

    /** Join [ssid] (saving it with [pass] if it isn't saved yet). False if Android refused. */
    fun join(ctx: Context, ssid: String, pass: String?): Boolean = try {
        val wm = wm(ctx)
        if (!wm.isWifiEnabled) wm.isWifiEnabled = true
        val quoted = "\"$ssid\""
        val existing = try { wm.configuredNetworks?.firstOrNull { it.SSID == quoted } } catch (_: SecurityException) { null }
        val id = if (existing != null && pass.isNullOrEmpty()) existing.networkId else {
            val c = WifiConfiguration().apply {
                SSID = quoted
                if (pass.isNullOrEmpty()) allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE)
                else preSharedKey = "\"$pass\""
            }
            val added = wm.addNetwork(c)
            if (added == -1) existing?.networkId ?: -1 else added
        }
        id != -1 && wm.enableNetwork(id, true).also { wm.reconnect() }
    } catch (_: Exception) { false }

    /** Remove a network this app saved. */
    fun forget(ctx: Context, ssid: String) {
        try {
            val wm = wm(ctx)
            wm.configuredNetworks?.filter { it.SSID == "\"$ssid\"" }?.forEach { wm.removeNetwork(it.networkId) }
            wm.saveConfiguration()
        } catch (_: Exception) {}
    }
}
