/*
 * Copyright 2026 Infinity contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package app.infinity.quickshare.p0

import dev.bluehouse.bada.protocol.connection.InboundConnection
import java.util.concurrent.ConcurrentHashMap

/**
 * الطلبات اللي مستنية موافقة المستخدم.
 *
 * الخدمة بتسجّل الاتصال هنا، وزرار الإشعار بيلاقيه بالـrequestId ويحلّه.
 */
internal object QuickShareConsentRegistry {
    private val pending = ConcurrentHashMap<String, InboundConnection>()

    fun register(requestId: String, connection: InboundConnection) {
        pending[requestId] = connection
    }

    /** يشيل الطلب ويرجّع الاتصال بتاعه، أو null لو اتحل قبل كده. */
    fun take(requestId: String): InboundConnection? = pending.remove(requestId)

    /** يرفض كل الطلبات المعلّقة (بيتندّه لما الخدمة تقف). */
    fun rejectAll(): Int {
        val entries = pending.entries.toList()
        pending.clear()
        entries.forEach { entry -> runCatching { entry.value.submitUserConsent(false) } }
        return entries.size
    }
}
