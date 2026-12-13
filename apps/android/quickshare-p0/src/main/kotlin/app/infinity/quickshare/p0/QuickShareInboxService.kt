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
import dev.bluehouse.bada.discovery.AdvertiseHandle
import dev.bluehouse.bada.discovery.Discovery
import dev.bluehouse.bada.protocol.connection.InboundConnection
import dev.bluehouse.bada.protocol.connection.InboundConnectionState
import dev.bluehouse.bada.protocol.connection.TransferMetadata
import dev.bluehouse.bada.protocol.endpoint.DeviceType
import dev.bluehouse.bada.protocol.endpoint.EndpointInfo
import dev.bluehouse.bada.protocol.server.TcpReceiverServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.security.SecureRandom
import java.util.UUID

/**
 * مستقبل Quick Share للتجربة (P0).
 *
 * بيفتح [TcpReceiverServer] على منفذ عابر، بيعلن نفسه كجهاز Quick Share عبر
 * mDNS ([Discovery.advertise]) باسم Infinity نفسه، وبيستقبل الملفات في inbox
 * بتاع Infinity عبر [InboxDestinationFactory].
 *
 * كل استقبال محتاج موافقة صريحة: إشعار عالي الأهمية فيه اسم المرسل والملف والحجم
 * وزرارَي «قبول» و«رفض»، ومهلة [CONSENT_TIMEOUT_MS] وبعدها رفض. الخدمة نفسها
 * مش بتشتغل غير لما مفتاح «استقبال Quick Share (تجريبي)» يبقى مفتوح (مقفول افتراضيًا).
 */
public class QuickShareInboxService : Service() {
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var server: TcpReceiverServer? = null

    @Volatile
    private var advertiseHandle: AdvertiseHandle? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        startForegroundNow()
        if (!QuickSharePrefs.enabled(this)) {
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
        // قفل المفتاح أثناء انتظار موافقة = رفض، مش قبول ولا تعليق.
        val rejected = QuickShareConsentRegistry.rejectAll()
        if (rejected > 0) Log.i(TAG, "رفض $rejected طلب استقبال معلّق بسبب إيقاف الخدمة")
        runCatching { QuickShareConsentNotifier.cancel(this) }
        runCatching { advertiseHandle?.close() }
        advertiseHandle = null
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
        val port = receiver.start()
        server = receiver
        val discovery = Discovery(this)
        val handle = discovery.advertise(endpointInfo(), port)
        advertiseHandle = handle
        Log.i(TAG, "Quick Share receiver listening on port $port as ${handle.instanceName}")
        watchConnections(receiver)
        watchReceiveWindow()
    }

    private fun watchConnections(receiver: TcpReceiverServer) {
        scope.launch {
            receiver.activeConnections.collect { connection ->
                scope.launch {
                    connection.state.collect { state ->
                        if (state is InboundConnectionState.WaitingForUserConsent) {
                            requestConsent(connection, state.metadata)
                        }
                    }
                }
            }
        }
    }

    /**
     * موافقة صريحة لكل استقبال: إشعار فيه المرسل والملف والحجم وزرارين.
     * لو المستخدم ما ردّش خلال [CONSENT_TIMEOUT_MS] بنرفض. لو المفتاح مقفول
     * وقت الطلب بنرفض فورًا.
     */
    private fun requestConsent(connection: InboundConnection, metadata: TransferMetadata) {
        if (!QuickSharePrefs.enabled(this)) {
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

    /**
     * نافذة الاستقبال محدودة: لما الوقت يخلص بنقفل المفتاح ونوقف الخدمة،
     * فالإشعار بيختفي والاستقبال التلقائي بيقف لوحده.
     */
    private fun watchReceiveWindow() {
        scope.launch {
            val remaining = QuickSharePrefs.remainingMillis(this@QuickShareInboxService)
            if (remaining <= 0L) {
                Log.i(TAG, "نافذة الاستقبال خلصت قبل ما نبدأ — بنوقف")
                QuickSharePrefs.setEnabled(this@QuickShareInboxService, false)
                stopSelf()
                return@launch
            }
            delay(remaining)
            Log.i(
                TAG,
                "نافذة الاستقبال خلصت (${QuickSharePrefs.RECEIVE_WINDOW_MINUTES} دقيقة) — بنقفل المفتاح ونوقف الخدمة",
            )
            QuickSharePrefs.setEnabled(this@QuickShareInboxService, false)
            stopSelf()
        }
    }

    private fun endpointInfo(): EndpointInfo {
        val metadata = ByteArray(16)
        SecureRandom().nextBytes(metadata)
        return EndpointInfo(
            version = 1,
            hidden = false,
            deviceType = DeviceType.PHONE,
            reserved = false,
            metadata = metadata,
            deviceName = InfinityInbox.deviceName(this),
        )
    }

    public companion object {
        private const val TAG = "QuickShareP0"
        private const val CHANNEL_ID = "quickshare-p0"
        private const val CHANNEL_NAME = "Quick Share (تجربة)"
        // مش const: النص بيتبني من مدة النافذة عشان ما يتكررش الرقم في مكانين.
        private val NOTIFICATION_TEXT =
            "مستقبل Quick Share شغال — بيقفل لوحده بعد " + QuickSharePrefs.RECEIVE_WINDOW_MINUTES + " دقيقة"
        private const val NOTIFICATION_ID = 7710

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
