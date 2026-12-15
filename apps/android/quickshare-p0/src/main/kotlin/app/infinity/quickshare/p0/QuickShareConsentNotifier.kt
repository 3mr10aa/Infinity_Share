/*
 * Copyright 2026 Infinity contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package app.infinity.quickshare.p0

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import dev.bluehouse.bada.protocol.connection.TransferItem
import dev.bluehouse.bada.protocol.connection.TransferMetadata
import java.util.Locale

/**
 * إشعار الموافقة: بيقول مين بيبعت وإيه الملف وحجمه، وفيه «قبول» و«رفض».
 *
 * مفيش أي مسار بيقبل لوحده. لو المستخدم ما ردّش خلال المهلة، الخدمة بترفض.
 */
internal object QuickShareConsentNotifier {
    private const val CHANNEL_ID = "quickshare-consent"
    private const val CHANNEL_NAME = "طلبات استقبال Quick Share"
    private const val NOTIFICATION_ID = 7711

    fun post(context: Context, requestId: String, metadata: TransferMetadata) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH),
        )
        val sender = metadata.sourceDeviceName?.takeIf { it.isNotBlank() } ?: "جهاز قريب"
        val body = describe(metadata)
        val notification =
            NotificationCompat.Builder(context, CHANNEL_ID)
                .setContentTitle("طلب استقبال من $sender")
                .setContentText(body)
                .setStyle(NotificationCompat.BigTextStyle().bigText(body))
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setAutoCancel(true)
                .setOnlyAlertOnce(false)
                .setTimeoutAfter(QuickShareInboxService.CONSENT_TIMEOUT_MS)
                .addAction(
                    NotificationCompat.Action.Builder(
                        0,
                        "قبول",
                        action(context, requestId, QuickShareConsentReceiver.ACTION_ACCEPT, 1),
                    ).build(),
                )
                .addAction(
                    NotificationCompat.Action.Builder(
                        0,
                        "رفض",
                        action(context, requestId, QuickShareConsentReceiver.ACTION_REJECT, 2),
                    ).build(),
                )
                .build()
        manager.notify(NOTIFICATION_ID, notification)
    }

    /**
     * هل الإشعار ده ممكن يوصل للمستخدم فعلًا؟ الإذن ممكن يكون مرفوض، أو القناة
     * مقفولة من إعدادات النظام. لو لأ، السؤال مالوش وجود والرفض هو الصح.
     */
    fun canPost(context: Context): Boolean = runCatching {
        val nm = androidx.core.app.NotificationManagerCompat.from(context)
        if (!nm.areNotificationsEnabled()) return@runCatching false
        val channel = nm.getNotificationChannel(CHANNEL_ID)
        channel == null || channel.importance != NotificationManager.IMPORTANCE_NONE
    }.getOrDefault(false)

    fun cancel(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID)
    }

    private fun action(
        context: Context,
        requestId: String,
        actionName: String,
        requestCode: Int,
    ): PendingIntent {
        val intent =
            Intent(context, QuickShareConsentReceiver::class.java)
                .setAction(actionName)
                .putExtra(QuickShareConsentReceiver.EXTRA_REQUEST_ID, requestId)
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    /** ملخص الطلب اللي بيتعرض للمستخدم — نفس النص في الإشعار وفي الشيت. */
    internal fun describe(metadata: TransferMetadata): String {
        val files = metadata.items.filterIsInstance<TransferItem.File>()
        val first = files.firstOrNull()
        val count = metadata.items.size
        val name = first?.name ?: if (count == 1) "عنصر واحد" else "$count عناصر"
        val size = formatSize(first?.size ?: metadata.totalSize)
        val extra = if (count > 1) " · إجمالي $count عنصر" else ""
        return "$name · $size$extra"
    }

    private fun formatSize(bytes: Long): String {
        if (bytes < 1024L) return "$bytes بايت"
        val units = arrayOf("كيلو", "ميجا", "جيجا")
        var value = bytes.toDouble()
        var unitIndex = -1
        while (value >= 1024.0 && unitIndex < units.lastIndex) {
            value /= 1024.0
            unitIndex += 1
        }
        return String.format(Locale.US, "%.1f %s", value, units[unitIndex])
    }
}
