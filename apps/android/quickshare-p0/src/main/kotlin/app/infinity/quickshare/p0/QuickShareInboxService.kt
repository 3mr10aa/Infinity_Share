/*
 * Copyright 2026 Infinity contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package app.infinity.quickshare.p0

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.bluehouse.bada.protocol.connection.InboundConnection
import dev.bluehouse.bada.protocol.connection.InboundConnectionState
import dev.bluehouse.bada.protocol.connection.TransferItem
import dev.bluehouse.bada.protocol.connection.TransferMetadata
import dev.bluehouse.bada.protocol.server.TcpReceiverServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * مستقبل Quick Share للتجربة (P0).
 *
 * بيفتح [TcpReceiverServer] على منفذ عابر، وبيعرّض المنفذ ده للتطبيق عشان
 * يعلنه عبر mDNS (QuickShareMdns) بنفس هوية إعلان البلوتوث، وبيستقبل الملفات
 * في inbox بتاع Infinity عبر [InboxDestinationFactory].
 *
 * كل استقبال محتاج موافقة صريحة: إشعار عالي الأهمية فيه اسم المرسل والملف والحجم
 * وزرارَي «قبول» و«رفض»، ومهلة [CONSENT_TIMEOUT_MS] وبعدها رفض. الخدمة نفسها
 * مش بتشتغل غير لما مفتاح «استقبال Quick Share (تجريبي)» يبقى مفتوح (مقفول افتراضيًا).
 */
public class QuickShareInboxService : Service() {
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var server: TcpReceiverServer? = null

    /**
     * مضيف GATT للبلوتوث. بيملكه الخدمة دي وحدها، وبيتقفل قبل المستقبل في
     * [onDestroy] عشان ما يوصلش نقل جديد لمستقبل بيقفل.
     */
    private var bleHost: QuickShareBleHost? = null

    /**
     * قفل الملكية بين الـIO (فتح المضيف) والـmain (إقفال الخدمة).
     *
     * فتح المضيف بيحصل في كوروتين على الـIO، وممكن يخلص بعد `onDestroy`. من غير
     * القفل ده المضيف بيتفتح بعد ما الخدمة ماتت ويقعد مسك البلوتوث لحد ما العملية
     * تموت، لأن الاتنين بيكتبوا نفس الحقل من خيوط مختلفة.
     */
    private val hostLock = Any()

    /** الخدمة اتقفلت. أي فتح جديد للمضيف بعد كده بيتقفل فورًا. */
    private var destroyed = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNow()
        if (!QuickSharePrefs.keyOn(this)) {
            Log.i(TAG, "استقبال Quick Share مقفول من الإعدادات — الخدمة هتتوقف")
            stopSelf()
            return
        }
        scope.launch {
            runCatching { startStack() }.onFailure {
                Log.e(TAG, "تعذّر تشغيل مستقبل Quick Share", it)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        // الملكية بتتاخد هنا مرة واحدة: بعد السطر ده مفيش فتح جديد بيفضل شغال.
        val hostToStop = synchronized(hostLock) {
            destroyed = true
            hostActive = false
            val current = bleHost
            bleHost = null
            current
        }
        // قفل المفتاح أثناء انتظار موافقة = رفض، مش قبول ولا تعليق.
        val rejected = QuickShareConsentRegistry.rejectAll()
        if (rejected > 0) Log.i(TAG, "رفض $rejected طلب استقبال معلّق بسبب إيقاف الخدمة")
        runCatching { QuickShareConsentNotifier.cancel(this) }
        boundPort = null
        // المضيف الأول، ثم المستقبل: أي اتصال بلوتوث جاي في اللحظة دي بيتقفل
        // من غير ما يدخل على مستقبل بيقفل وراه.
        runCatching { hostToStop?.stop() }
        runCatching { server?.stopBlocking() }
        server = null
        scope.cancel()
        runCatching { ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    private fun startForegroundNow() {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW),
        )
        val stopIntent =
            Intent(this, QuickShareStopReceiver::class.java)
                .setAction(QuickShareStopReceiver.ACTION_STOP)
        val stopPendingIntent =
            PendingIntent.getBroadcast(
                this,
                0,
                stopIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        val notification =
            NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle(CHANNEL_NAME)
                .setContentText(NOTIFICATION_TEXT)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setOngoing(true)
                .addAction(
                    NotificationCompat.Action.Builder(0, "إيقاف", stopPendingIntent).build(),
                )
                .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private suspend fun startStack() {
        val inbox = InfinityInbox.dir(this)
        // التوقيع الحقيقي في :core-protocol: أول معامل scope، والتاني factoryProvider
        // مسمّى. لامبدا في الآخر كانت بتتحسب logger (آخر معامل) فكان البناء بيفشل.
        val receiver =
            TcpReceiverServer(
                parentScope = scope,
                factoryProvider = { InboxDestinationFactory(inbox) },
            )
        val bound = receiver.start()
        server = receiver
        // الإعلان (mDNS + البلوتوث) مصدره واحد وبس: QuickShareMdns/QuickShareBle
        // في التطبيق، بنفس الهوية الثابتة. الخدمة هنا بتفتح المستقبل وتعرّض منفذه،
        // عشان السجل المعلن يشاور على منفذ شغال فعلاً بدل منفذ النواة (TLS).
        boundPort = bound
        Log.i(TAG, "Quick Share receiver listening on port $bound")
        startBleHost(receiver)
        watchConnections(receiver)
    }

    /**
     * يفتح مضيف GATT اللي بيخلّي إعلان `0xFEF3` قابل للاتصال فعلًا.
     *
     * ليه هنا وليس في التطبيق: البلوتوث بيموت مع العملية، والخدمة الأمامية
     * (`connectedDevice`) هي اللي بتخلي العملية عايشة. وكمان الاتصال اللي
     * بيوصل من البلوتوث لازم يدخل نفس مستقبل TCP اللي فتحناه فوق — بنمرّره
     * لـ[acceptConnectedTransport] بالظبط زي أي سوكيت جاي من الشبكة.
     *
     * الفشل هنا مش خطأ: لو البلوتوث مقفول أو الصلاحية مش ممنوحة، الاستقبال
     * على الواي فاي بيفضل شغال زي ما هو، والسبب بيتكتب في اللوج.
     */
    private fun startBleHost(receiver: TcpReceiverServer) {
        val host = QuickShareBleHost(this)
        val started =
            host.start(
                endpointInfo = QuickShareIdentity.endpointInfo(this),
                acceptTransport = { transport -> receiver.acceptConnectedTransport(transport) },
            )
        if (started) {
            val keep = synchronized(hostLock) {
                if (destroyed) {
                    false
                } else {
                    bleHost = host
                    hostActive = true
                    true
                }
            }
            if (!keep) {
                hostActive = false
                host.stop()
            }
        } else {
            host.stop()
        }
    }

    private fun watchConnections(receiver: TcpReceiverServer) {
        scope.launch {
            receiver.activeConnections.collect { connection ->
                scope.launch {
                    // الميتاداتا بتتحفظ من لحظة طلب الموافقة، عشان لو النقل فشل
                    // بعدها يبقى عندنا اسم الملف وحجمه نكتبهم في السجل والإشعار.
                    var metadata: TransferMetadata? = null
                    connection.state.collect { state ->
                        when (state) {
                            is InboundConnectionState.WaitingForUserConsent -> {
                                metadata = state.metadata
                                requestConsent(connection, state.metadata)
                            }
                            is InboundConnectionState.Failed -> reportFailure(metadata, state.reason)
                            else -> Unit
                        }
                    }
                }
            }
        }
    }

    /**
     * استقبال Quick Share فشل بعد الموافقة: قبل كده كان بيسيب أثر صفر — لا إشعار
     * ولا صف في السجل، فالملف يختفي من غير ما حد يعرف ليه. هنا: السبب في اللوج،
     * صف فاشل في سجل التحويلات عبر [onReceiveFailed] (التطبيق بيوصّله)، وإشعار واحد.
     */
    private fun reportFailure(metadata: TransferMetadata?, reason: String?) {
        val name = (metadata?.items?.firstOrNull() as? TransferItem.File)?.name ?: "Quick Share"
        val size = metadata?.totalSize ?: 0L
        Log.w(TAG, "استقبال Quick Share فشل ($name، $size بايت): ${reason ?: "من غير سبب"}")
        runCatching { onReceiveFailed?.invoke(name, size) }
        runCatching { notifyFailure(name) }
    }

    /** إشعار فشل الاستقبال — نص واحد واضح، والضغط بيفتح التطبيق. */
    private fun notifyFailure(name: String) {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(FAILED_CHANNEL_ID, FAILED_CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT),
        )
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let { intent ->
            PendingIntent.getActivity(
                this, 0, intent, PendingIntent.FLAG_IMMUTABLE,
            )
        }
        val builder = NotificationCompat.Builder(this, FAILED_CHANNEL_ID)
            .setContentTitle("Quick Share")
            .setContentText(FAILED_TEXT)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
        if (name.isNotBlank() && name != "Quick Share") builder.setSubText(name)
        if (open != null) builder.setContentIntent(open)
        manager.notify(FAILED_NOTIFICATION_ID, builder.build())
    }

    /**
     * موافقة صريحة لكل استقبال: إشعار فيه المرسل والملف والحجم وزرارين.
     * لو المستخدم ما ردّش خلال [CONSENT_TIMEOUT_MS] بنرفض. لو المفتاح مقفول
     * وقت الطلب بنرفض فورًا.
     */
    private fun requestConsent(connection: InboundConnection, metadata: TransferMetadata) {
        if (!QuickSharePrefs.keyOn(this)) {
            Log.i(TAG, "مفتاح الاستقبال مقفول — رفض الطلب فورًا")
            connection.submitUserConsent(false)
            return
        }
        val requestId = UUID.randomUUID().toString()
        QuickShareConsentRegistry.register(requestId, connection)
        QuickShareConsentNotifier.post(this, requestId, metadata)
        Log.i(TAG, "طلب استقبال معلّق على موافقة المستخدم ($requestId)")
        scope.launch {
            delay(CONSENT_TIMEOUT_MS)
            if (QuickShareConsentRegistry.take(requestId) != null) {
                Log.i(TAG, "مهلة الموافقة خلصت (${CONSENT_TIMEOUT_MS / 1000} ثانية) — رفض")
                connection.submitUserConsent(false)
                QuickShareConsentNotifier.cancel(this@QuickShareInboxService)
            }
        }
    }

    public companion object {
        private const val TAG = "QuickShareP0"
        private const val CHANNEL_ID = "quickshare-p0"
        private const val CHANNEL_NAME = "Quick Share (تجربة)"
        // مفيش أي مدة في النص عن قصد: المستقبل بيفضل شغال لحد ما المستخدم يقفله
        // من زرار «إيقاف» هنا أو من المفتاح في الإعدادات. أي ذكر لمدة كان بيوعد
        // بحاجة الكود مبيعملها.
        private const val NOTIFICATION_TEXT =
            "مستقبل Quick Share شغال — بيفضل شغال لحد ما تقفله من الزرار ده"
        private const val NOTIFICATION_ID = 7710
        private const val FAILED_NOTIFICATION_ID = 7712
        private const val FAILED_CHANNEL_ID = "quickshare-failed"
        private const val FAILED_CHANNEL_NAME = "Quick Share"
        // نص عربي زي باقي إشعارات الموديول ده (مفيش Strings هنا: الموديول مش شايف :app).
        private const val FAILED_TEXT = "الاستقبال فشل — الملف ما وصلش"

        /**
         * جسر للسجل: التطبيق بيحط هنا دالة بتكتب صف فاشل في سجل التحويلات
         * (TransferLog في :app). الموديول مش شايف :app، فالجسر في اتجاه واحد.
         */
        @Volatile
        public var onReceiveFailed: ((name: String, size: Long) -> Unit)? = null

        /**
         * منفذ مستقبل Quick Share الحالي، أو null لو الخدمة مش شغالة.
         * هو المصدر الوحيد لمنفذ الإعلان — لو null مفيش سجل mDNS خالص.
         */
        @Volatile
        private var boundPort: Int? = null

        /**
         * هل مضيف GATT شغال فعلًا؟ الإعلان على البلوتوث مربوط بالحقيقة دي،
         * مش بمنفذ المستقبل لوحده: ممكن المنفذ شغال والبلوتوث مقفول.
         */
        @Volatile
        private var hostActive: Boolean = false

        public fun listeningPort(): Int? = boundPort

        public fun bleHostActive(): Boolean = hostActive

        /** مهلة الموافقة على الاستقبال. بعدها رفض، مش قبول. */
        internal const val CONSENT_TIMEOUT_MS: Long = 60_000L

        public fun stop(context: Context) {
            runCatching { context.stopService(Intent(context, QuickShareInboxService::class.java)) }
        }

        public fun start(context: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, QuickShareInboxService::class.java),
                )
            }.onFailure { Log.w(TAG, "startForegroundService اترفض", it) }
        }
    }
}
