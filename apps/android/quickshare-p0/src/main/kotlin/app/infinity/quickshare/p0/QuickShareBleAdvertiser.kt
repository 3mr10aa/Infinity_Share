/*
 * Copyright 2026 Infinity contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package app.infinity.quickshare.p0

import android.bluetooth.le.AdvertiseSettings
import android.content.Context
import android.util.Log
import dev.bluehouse.bada.discovery.ble.BleQuickShareAdvertiser

/**
 * إعلان Quick Share على البلوتوث من ناحية المستقبل — الواجهة اللي `:app` بينادي عليها.
 *
 * ليه الواجهة دي موجودة أصلًا: `BleQuickShareAdvertiser` في `:discovery-android`
 * عنده الطريقة الصح اللي اتجربت على أجهزة حقيقية (إعلان أساسي مختصر + إعلان
 * ممتد ظاهر بالاسم على نفس الـUUID، ومن غير DCT لأنه لو اتفتح بيتفسّر غلط كـGATT
 * بعد أول نقل ويوجّه الدوسة الجاية لمكان غلط). و`:app` مش شايف `:discovery-android`
 * (الاعتمادية `implementation` جوه الموديول ده)، فبدل ما نكرر المنطق أو نلمس ملف
 * بناء، بنعرّض هنا الواجهة الصغيرة اللي محتاجينها.
 *
 * الهوية كلها من [QuickShareIdentity]: نفس معرّف الـendpoint ونفس الـmetadata
 * اللي mDNS بيعلنهم، والاسم ظاهر عشان الإعلان الممتد يشيله.
 *
 * الإعلان مش بيتكرر: [start] لو شغال بالفعل بيرجع `true` من غير ما يلمس
 * البلوتوث. ده مقصود لأن المحرك بينادي كل تكة، و`BleQuickShareAdvertiser`
 * بيقارن الهوية بالمرجع فكان هيعيد التسجيل كل مرة لو اندعى من غير حارس هنا.
 */
public class QuickShareBleAdvertiser(context: Context) {
    private val appContext: Context = context.applicationContext
    private val advertiser: BleQuickShareAdvertiser = BleQuickShareAdvertiser(appContext)

    private var advertising: Boolean = false
    private var advertisedName: String? = null

    /**
     * يبدأ الإعلان. `false` معناها إن البلوتوث مش متاح (مقفول، مفيش صلاحية
     * `BLUETOOTH_ADVERTISE`، أو الجهاز مش بيدعم وضع الـperipheral) — مش خطأ
     * بيتكرر، والاستقبال على الواي فاي بيفضل شغال زي ما هو.
     */
    public fun start(foreground: Boolean): Boolean {
        // ملاحظة مقصودة: مفيش حاجز «فيه شبكة محلية» هنا. الإعلان على 0xFEF3
        // لازم يشتغل حتى والواي فاي متصل، لأن شيت Quick Share الرسمي بيطابق
        // جهاز الواي فاي مع النبضة اللي سمعها على البلوتوث، ويرمي أي جهاز
        // شافه على mDNS لوحده. الحاجز ده كان بيخلّي الجهاز مختفي عن الشيت.
        val info = QuickShareIdentity.endpointInfo(appContext)
        if (advertising) {
            if (advertisedName == info.deviceName) {
                setForeground(foreground)
                return true
            }
            // الاسم اتغيّر: الإعلان القديم بيشيل اسم قديم، فبنعيد التسجيل مرة.
            stop()
        }
        val endpointId = QuickShareIdentity.endpointId(appContext)
        val started =
            runCatching { advertiser.start(info, endpointId) }
                .onFailure { Log.w(TAG, "تعذّر بدء إعلان البلوتوث", it) }
                .getOrDefault(false)
        advertising = started
        advertisedName = if (started) info.deviceName else null
        if (started) {
            setForeground(foreground)
            Log.i(TAG, "إعلان البلوتوث شغال — ظاهر بالاسم مع إعلان ممتد على 0xFEF3")
        } else {
            Log.i(TAG, "إعلان البلوتوث مش متاح — الاستقبال على الواي فاي زي ما هو")
        }
        return started
    }

    /** المقدمة/الخلفية بتغيّر معدل الإعلان بس، مش وجوده. */
    public fun setForeground(foreground: Boolean) {
        if (!advertising) return
        val mode =
            if (foreground) {
                AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY
            } else {
                AdvertiseSettings.ADVERTISE_MODE_BALANCED
            }
        runCatching { advertiser.setAdvertiseMode(mode) }
    }

    /** يوقف الإعلان. آمن لو اتندى أكتر من مرة أو قبل [start]. */
    public fun stop() {
        if (!advertising) return
        advertising = false
        advertisedName = null
        runCatching { advertiser.stop() }
        Log.i(TAG, "إعلان البلوتوث اتوقف")
    }

    private companion object {
        private const val TAG = "QuickShareP0"
    }
}
