package app.continuum.share

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.IBinder
import android.os.PowerManager

/**
 * Foreground service keeping the Rust node (receiving + discovery) alive.
 *
 * الإشعار الوحيد اللي بتعمله الخدمة غير مرئي على أندرويد 13+ (مفيش إذن
 * إشعارات مطلوب)، ومفيش نص «بنستقبل» ولا أي إشعار تاني.
 */
class TransferService : Service() {
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // إعادة تشغيل تلقائية (START_STICKY) بتحصل والتطبيق في الخلفية، وأندرويد
        // ممكن يرفض ترقية الخدمة للمقدمة في الحالة دي. رفض الترقية مايكسرش
        // التطبيق: الخدمة تفضل شغالة كخدمة خلفية والنود بيفضل سامع لحد ما النظام
        // يقرر يوقفها — وده أهون من إن العملية كلها تقع.
        runCatching { Notifications.startForeground(this, foregroundType(), NOTIF_ID) }
            .onFailure { android.util.Log.w("TransferService", "foreground promotion refused: ${it.message}") }
        // القفل قبل المحرك (R2): المحرك بيفتح سوكيتات الاكتشاف، ومن غير القفل
        // الحزم المتعددة مش بتوصل.
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("infinity-discovery").apply {
            setReferenceCounted(false)
            // القفل ده شرط للاكتشاف المحلي؛ فشله مايتوهش في صمت
            runCatching { acquire() }.onFailure {
                android.util.Log.w("TransferService", "multicast lock not acquired: ${it.message}")
            }
        }
        LinkGate.install(applicationContext)
        Thread {
            val started = runCatching { NodeHolder.init(applicationContext) }
                .onFailure { android.util.Log.e("TransferService", "core init failed", it) }
                .isSuccess
            // مفيش نواة = مفيش استقبال: الخدمة بتقف.
            if (!started) runCatching { stopSelf() }
            // مسار الواي فاي مباشر ملك الخدمة مش الشاشة: مجموعة P2P لازم تتفتح
            // والاستقبال لازم يشتغل والتطبيق في الخلفية. قبل كده المستمع كان
            // بيتسجّل من الـActivity وبيتفك في onPause، فمجموعة بتتكوّن والتطبيق
            // مقفول مكانش حد سامعها.
            if (started) runCatching { WifiDirectLink.startFromService(applicationContext, NodeHolder.handle) }
        }.start()
    }

    /**
     * START_STICKY: لو النظام قتل العملية، بيرجّع الخدمة لوحدها لما يقدر. مش ضمان
     * (ضغط الذاكرة ممكن يقتلها تاني)، لكنه أحسن من إن الاستقبال يفضل واقف لحد ما
     * المستخدم يفتح التطبيق.
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    /**
     * التاسك اتشال من الريكوتس. القرار: الاستقبال بيكمل — `stopWithTask="false"`
     * في المانيفست، وهنا بنسيب الخدمة شغالة عن قصد. مفيش stopSelf هنا.
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        android.util.Log.i("TransferService", "task removed — keeping the receiver alive")
        super.onTaskRemoved(rootIntent)
    }

    /**
     * النظام بيقول لنا إن وقت الخدمة خلص (أندرويد 15 بحدد أنواع الخدمات
     * الطويلة). بنقفل النواة بنضافة وبنسيب ملاحظة تظهر للمستخدم في الإعدادات.
     */
    override fun onTimeout(startId: Int, fgsType: Int) {
        runCatching { NodeHolder.handle?.shutdown() }
        NodeHolder.handle = null
        Prefs.setReceiveStoppedBySystem(this, true)
        stopSelf()
    }

    /* التنضيف كله هنا وبس. الخدمة بتموت بثلاث طرق: المستخدم وقّفها، أو IdleShutdown
       (سكون والاستقبال في الخلفية مقفول)، أو النظام وقّفها (onTimeout/ضغط ذاكرة).
       إزالة التاسك من الريكوتس مش من الطرق دي. */
    override fun onDestroy() {
        runCatching { WifiDirectLink.stopFromService() }
        runCatching { NodeHolder.handle?.shutdown() }
        NodeHolder.handle = null
        runCatching { multicastLock?.release() }
        multicastLock = null
        dropWake()
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    /**
     * نوع الخدمة: `dataSync` للاستقبال المحدود، و`connectedDevice` للاستقبال
     * الدايم (المفتاح مفتوح) لأن `dataSync` ليها حد ٦ ساعات في اليوم على أندرويد 15.
     */
    private fun foregroundType(): Int =
        if (Prefs.receiveBg(this)) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC

    /** WakeLock أثناء النقل (R1): الشاشة مطفية والنقل بيكمل. */
    fun holdWake() {
        if (wake?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java)
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "infinity:transfer").apply {
            setReferenceCounted(false)
            acquire(30 * 60 * 1000L)   // سقف أمان، بيتفك بعد النقل
        }
    }

    fun dropWake() {
        runCatching { wake?.release() }
        wake = null
    }

    companion object {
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
