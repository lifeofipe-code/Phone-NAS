package app.phonenas.connect

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.phonenas.MainActivity
import app.phonenas.R

/**
 * While another app (MX Player, VLC...) streams from the NAS through our loopback relay (hotspot route),
 * this keeps Phone NAS running. Without it, Samsung/HiOS freeze the app once the player is in front and
 * the stream stalls - buffering forever and seeks going nowhere.
 */
class StreamService : Service() {
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel(CHANNEL, "Streaming to other apps", NotificationManager.IMPORTANCE_LOW))
        val app = intent?.getStringExtra("app") ?: "another app"
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, StreamService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val n = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_nas)
            .setContentTitle("Streaming to $app")
            .setContentText("Keeping the NAS hotspot connection open for smooth playback and seeking")
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .setOngoing(true)
            .build()
        ServiceCompat.startForeground(this, NOTIF, n, if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0)
        if (wake == null) wake = (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneNAS:stream").apply { setReferenceCounted(false); acquire(4 * 3600_000L) }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        wake?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "stream"
        private const val NOTIF = 7
        private const val ACTION_STOP = "app.phonenas.STREAM_STOP"

        fun start(ctx: Context, appLabel: String) = try {
            ContextCompat.startForegroundService(ctx, Intent(ctx, StreamService::class.java).putExtra("app", appLabel))
        } catch (_: Exception) { null }

        fun stop(ctx: Context) { ctx.stopService(Intent(ctx, StreamService::class.java)) }
    }
}
