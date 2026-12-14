/*
 * Copyright 2026 Infinity contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package app.infinity.quickshare.p0

import android.content.Context
import android.util.Log
import dev.bluehouse.bada.discovery.bootstrap.BleGattInitialControlServer
import dev.bluehouse.bada.protocol.endpoint.EndpointInfo
import dev.bluehouse.bada.protocol.transport.ConnectedTransport

/**
 * مضيف GATT للبلوتوث: الجزء اللي كان ناقص ورا إعلان `0xFEF3`.
 *
 * الإعلان لوحده بيقول «في جهاز هنا» وبس. الـ`setConnectable(true)` في
 * `QuickShareBle` بيوعد الطرف التاني بجلسة GATT، فلما يدوس على الصف بيوصل
 * للجهاز، يفتح الخدمات، يلاقي ولا حاجة، ويمشي. النتيجة: جهاز بيبان وما ينفعش
 * يتبعتله.
 *
 * المضيف ده بيحوّل الوعد لحقيقة: نفس شكل الخدمة اللي بيعلنه Quick Share الرسمي —
 * خدمة `0xFEF3` واحدة فيها خانات الإعلان (slot 0 فيها وصف الجهاز بالاسم) وزوج
 * الكتابة/الإشعار بتاع Weave. أي اتصال بيتحوّل لـ[ConnectedTransport] وبيدخل نفس
 * مسار الاستقبال اللي بيستقبل على الواي فاي، فمفيش مسار بروتوكول تاني بيتفتح.
 *
 * الملكية: الخدمة الأمامية (`QuickShareInboxService`) هي اللي بتملكه، لأن
 * البلوتوث بيموت مع العملية. مفيش أي حالة ساكنة هنا: كائن واحد لكل خدمة،
 * والإيقاف idempotent.
 */
internal class QuickShareBleHost(context: Context) {
    private val appContext: Context = context.applicationContext

    private val server: BleGattInitialControlServer =
        BleGattInitialControlServer(
            context = appContext,
            endpointIdProvider = { QuickShareIdentity.endpointId(appContext) },
        )

    /** هل الخدمات مضافة فعلًا والجهاز قابل للاتصال دلوقتي؟ */
    val isActive: Boolean
        get() = server.isActive

    /**
     * يفتح المضيف. `false` معناها إن البلوتوث مش متاح (مقفول، مفيش صلاحية، أو
     * الجهاز مش بيدعم GATT) — مش خطأ بيتكرر: الاستقبال على الواي فاي بيفضل شغال
     * زي ما هو، والسبب بيتكتب في اللوج.
     */
    fun start(endpointInfo: EndpointInfo, acceptTransport: (ConnectedTransport) -> Unit): Boolean {
        if (server.isActive) return true
        val started =
            runCatching { server.start(endpointInfo, acceptTransport) }
                .onFailure { Log.w(TAG, "تعذّر تشغيل مضيف GATT للبلوتوث", it) }
                .getOrDefault(false)
        if (started) {
            Log.i(TAG, "مضيف GATT للبلوتوث شغال — إعلان 0xFEF3 بقى ليه خدمات فعلًا")
        } else {
            Log.i(TAG, "مضيف GATT للبلوتوث مش متاح على الجهاز ده — الإعلان بيفضل زي ما هو")
        }
        return started
    }

    /** يقفل المضيف ويشيل الخدمات. آمن لو اتندى أكتر من مرة أو قبل [start]. */
    fun stop() {
        if (!server.isActive) return
        runCatching { server.stop() }.onFailure { Log.w(TAG, "تعذّر إيقاف مضيف GATT", it) }
        Log.i(TAG, "مضيف GATT للبلوتوث اتقفل")
    }

    private companion object {
        private const val TAG = "QuickShareP0"
    }
}
