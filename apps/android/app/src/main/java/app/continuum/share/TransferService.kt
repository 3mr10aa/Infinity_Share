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
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "∞", NotificationManager.IMPORTANCE_LOW)
        )
        // الإشعار لازم يتعرض فورًا — النظام بيقتل الخدمة لو اتأخر — فبيتعرض بالعنوان
        // بس. جملة «بنستقبل» بتتحط بعد ما النواة تقوم فعلًا: قبل كده كانت الخدمة
        // بتقول إنها بتستقبل ونواة مش موجودة أصلًا.
        startForeground(NOTIF_ID, buildNotification(receiving = false))
        Thread {
            val started = runCatching { NodeHolder.init(applicationContext) }
                .onFailure { android.util.Log.e("TransferService", "core init failed", it) }
                .isSuccess
            if (!started) {
                // مفيش نواة = مفيش استقبال: الخدمة بتقف والإشعار بيتشال.
                runCatching { stopSelf() }
                return@Thread
            }
            runCatching {
                getSystemService(NotificationManager::class.java)
                    ?.notify(NOTIF_ID, buildNotification(receiving = true))
            }
        }.start()
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("infinity-discovery").apply {
            setReferenceCounted(false)
            // القفل ده شرط للاكتشاف المحلي؛ فشله مايتوهش في صمت
            runCatching { acquire() }.onFailure {
                android.util.Log.w("TransferService", "multicast lock not acquired: ${it.message}")
            }
        }
    }

    /** إشعار الخدمة: العنوان دايمًا، وجملة الاستقبال بعد ما النواة تقوم بس. */
    private fun buildNotification(receiving: Boolean): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val builder = Notification.Builder(this, CHANNEL)
            .setContentTitle("∞")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(open)
            .setOngoing(true)
        if (receiving) builder.setContentText(Strings.t(Prefs.lang(this), "receivingOn"))
        return builder.build()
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
        private const val NOTIF_ID = 1
        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, TransferService::class.java))
        }

        /** إيقاف الخدمة — onDestroy بينضّف النود والقفل والإنذار. */
        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, TransferService::class.java))
        }
    }
}
