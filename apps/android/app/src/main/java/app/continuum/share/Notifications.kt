package app.continuum.share

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.os.Build

/**
 * إشعار واحد بس في التطبيق كله، ومش بيظهر للمستخدم على أندرويد 13+
 * لأننا مش بنطلب إذن الإشعارات. على أندرويد 8-12 هيظهر في قسم الصامت،
 * وده أقصى حاجة يسمح بيها النظام.
 *
 * الاستثناء الوحيد المقصود: إشعار موافقة استقبال Quick Share والتطبيق مقفول
 * (قرار Amr) — نصه وقناته في `QuickShareConsentNotifier` جوه `:quickshare-p0`،
 * والموديول مش شايف الكلاس ده، فبياخد إشعار الخدمة من هنا عبر
 * `QuickShareForeground.provider`.
 */
object Notifications {
    const val SERVICE_CHANNEL = "infinity-service"
    const val SERVICE_ID = 1

    fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        val lang = Prefs.lang(ctx)
        val ch = NotificationChannel(
            SERVICE_CHANNEL,
            Strings.t(lang, "svcChannelName"),
            NotificationManager.IMPORTANCE_MIN
        ).apply {
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
            description = Strings.t(lang, "svcChannelDesc")
        }
        nm.createNotificationChannel(ch)
        // مسح القنوات القديمة مرة واحدة، عشان تختفي من إعدادات النظام.
        listOf("infinity", "quickshare-p0", "quickshare-failed", "updates").forEach {
            runCatching { nm.deleteNotificationChannel(it) }
        }
    }

    /** الإشعار الوحيد المسموح: مطلوب للخدمة الأمامية، وغير مرئي على 13+. */
    fun service(ctx: Context): Notification {
        ensureChannel(ctx)
        val b = Notification.Builder(ctx, SERVICE_CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setOngoing(true)
            .setShowWhen(false)
            .setSound(null)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            b.setPriority(Notification.PRIORITY_MIN)
        }
        return b.build()
    }

    /**
     * `startForeground` بنوع الخدمة اللي المانيفست بيعلنه. النوع لازم يطابق
     * `android:foregroundServiceType` وإلا النظام بيرمي استثناء.
     */
    fun startForeground(svc: Service, type: Int, id: Int = SERVICE_ID) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            svc.startForeground(id, service(svc), type)
        } else {
            svc.startForeground(id, service(svc))
        }
    }
}
