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
import dev.bluehouse.bada.protocol.connection.InboundConnectionState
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

/**
 * مستقبل Quick Share للتجربة (P0).
 *
 * بيفتح [TcpReceiverServer] على منفذ عابر، بيعلن نفسه كجهاز Quick Share عبر
 * mDNS ([Discovery.advertise]) باسم Infinity نفسه، وبيستقبل الملفات في inbox
 * بتاع Infinity عبر [InboxDestinationFactory].
 *
 * **تحذير P0**: الموافقة تلقائية (مفيش شاشة). أي جهاز قريب على نفس الواي فاي
 * يقدر يبعت ملفات. عشان كده الخدمة مش بتشتغل غير لما مفتاح «استقبال Quick Share
 * (تجريبي)» في الإعدادات يبقى مفتوح (مقفول افتراضيًا).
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
                            Log.w(TAG, "P0: قبول تلقائي لعملية واردة (مفيش شاشة موافقة بعد)")
                            connection.submitUserConsent(true)
                        }
                    }
                }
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
