package app.continuum.share

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.IBinder

/** Foreground service keeping the Rust node (receiving + discovery) alive. */
class TransferService : Service() {
    private var multicastLock: WifiManager.MulticastLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Thread { runCatching { NodeHolder.init(applicationContext) } }.start()
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("infinity-discovery").apply {
            setReferenceCounted(false)
            // القفل ده شرط للاكتشاف المحلي؛ فشله مايتوهش في صمت
            runCatching { acquire() }.onFailure {
                android.util.Log.w("TransferService", "multicast lock not acquired: ${it.message}")
            }
        }
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "∞", NotificationManager.IMPORTANCE_LOW)
        )
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notification: Notification = Notification.Builder(this, CHANNEL)
            .setContentTitle("∞")
            .setContentText(Strings.t(Prefs.lang(this), "receivingOn"))
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        startForeground(1, notification)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    /* التنضيف كله هنا وبس: النظام بيوقف الخدمة لما التاسك يتشال (stopWithTask=true)،
       وonDestroy بيتنادى في الحالتين — فمفيش مسارين ومفيش تنضيف ممكن يتخطّى. */
    override fun onDestroy() {
        runCatching { NodeHolder.handle?.shutdown() }
        NodeHolder.handle = null
        runCatching { multicastLock?.release() }
        multicastLock = null
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "infinity"
        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, TransferService::class.java))
        }

        /** إيقاف الخدمة — onDestroy بينضّف النود والقفل والإنذار. */
        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, TransferService::class.java))
        }
    }
}
