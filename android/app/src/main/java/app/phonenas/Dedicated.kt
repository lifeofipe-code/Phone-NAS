package app.phonenas

import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager

/** Device-admin receiver: lets Phone NAS be the phone's "device owner" on a dedicated NAS phone. */
class NasAdmin : DeviceAdminReceiver()

/**
 * "Basic phone mode": on a freshly reset phone where Phone NAS is the device owner, every app except
 * Phone, Messages, Contacts, Clock and Settings is hidden - hidden apps are stopped and can't run, so
 * the NAS gets the CPU, RAM, battery and network. Fully reversible.
 */
object Dedicated {
    private fun dpm(ctx: Context) = ctx.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
    private fun admin(ctx: Context) = ComponentName(ctx, NasAdmin::class.java)
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("dedicated", Context.MODE_PRIVATE)

    const val SETUP_COMMAND = "adb shell dpm set-device-owner app.phonenas/.NasAdmin"

    fun isOwner(ctx: Context) = dpm(ctx).isDeviceOwnerApp(ctx.packageName)
    fun isOn(ctx: Context) = prefs(ctx).getBoolean("on", false)
    fun hiddenCount(ctx: Context) = prefs(ctx).getStringSet("hidden", emptySet())!!.size

    /** Apps a basic phone keeps: calls, texts, contacts, alarms, settings, the keyboard, and us. */
    fun essentials(ctx: Context): Set<String> {
        val pm = ctx.packageManager
        val keep = mutableSetOf(ctx.packageName, "com.android.systemui", "com.android.phone", "com.android.settings")
        try { (ctx.getSystemService(Context.TELECOM_SERVICE) as TelecomManager).defaultDialerPackage?.let { keep += it } } catch (_: Exception) {}
        Telephony.Sms.getDefaultSmsPackage(ctx)?.let { keep += it }
        Settings.Secure.getString(ctx.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)?.substringBefore('/')?.let { keep += it }
        for (i in listOf(
            Intent(Settings.ACTION_SETTINGS),
            Intent(Intent.ACTION_VIEW, android.provider.ContactsContract.Contacts.CONTENT_URI),
            Intent(android.provider.AlarmClock.ACTION_SHOW_ALARMS),
        )) pm.resolveActivity(i, 0)?.activityInfo?.packageName?.let { keep += it }
        return keep
    }

    /** Every app with a home-screen icon that isn't essential. */
    fun candidates(ctx: Context): List<String> {
        val pm = ctx.packageManager
        val keep = essentials(ctx)
        return pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            .map { it.activityInfo.packageName }.distinct().filter { it !in keep }
    }

    /** Hide (freeze) all non-essential apps and make Phone NAS the home screen. */
    fun turnOn(ctx: Context): Int {
        if (!isOwner(ctx)) return 0
        val d = dpm(ctx); val a = admin(ctx)
        val hidden = prefs(ctx).getStringSet("hidden", emptySet())!!.toMutableSet()
        for (pkg in candidates(ctx)) {
            try { if (d.setApplicationHidden(a, pkg, true)) hidden += pkg } catch (_: Exception) {}
        }
        // Phone NAS is the home screen while basic mode is on.
        setHomeAlias(ctx, true)
        val home = IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_HOME); addCategory(Intent.CATEGORY_DEFAULT) }
        try { d.addPersistentPreferredActivity(a, home, ComponentName(ctx.packageName, "app.phonenas.NasHome")) } catch (_: Exception) {}
        prefs(ctx).edit().putBoolean("on", true).putStringSet("hidden", hidden).apply()
        NasState.log("Basic phone mode on: ${hidden.size} apps frozen")
        return hidden.size
    }

    /** Bring every hidden app back and restore the normal home screen. */
    fun turnOff(ctx: Context) {
        val hidden = prefs(ctx).getStringSet("hidden", emptySet())!!
        if (isOwner(ctx)) {
            val d = dpm(ctx); val a = admin(ctx)
            for (pkg in hidden) try { d.setApplicationHidden(a, pkg, false) } catch (_: Exception) {}
            try { d.clearPackagePersistentPreferredActivities(a, ctx.packageName) } catch (_: Exception) {}
        }
        setHomeAlias(ctx, false)
        prefs(ctx).edit().putBoolean("on", false).putStringSet("hidden", emptySet()).apply()
        NasState.log("Basic phone mode off: all apps restored")
    }

    private fun setHomeAlias(ctx: Context, on: Boolean) {
        ctx.packageManager.setComponentEnabledSetting(
            ComponentName(ctx.packageName, "app.phonenas.NasHome"),
            if (on) android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_ENABLED else android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            android.content.pm.PackageManager.DONT_KILL_APP,
        )
    }

    /** Give up device-owner rights (restores everything first). The phone becomes a normal phone again. */
    @Suppress("DEPRECATION")
    fun removeOwner(ctx: Context) {
        turnOff(ctx)
        if (isOwner(ctx)) dpm(ctx).clearDeviceOwnerApp(ctx.packageName)
    }
}
