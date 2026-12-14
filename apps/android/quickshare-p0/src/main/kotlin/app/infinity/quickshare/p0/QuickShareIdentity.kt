/*
 * Copyright 2026 Infinity contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package app.infinity.quickshare.p0

import android.content.Context
import android.content.SharedPreferences
import dev.bluehouse.bada.protocol.endpoint.DeviceType
import dev.bluehouse.bada.protocol.endpoint.EndpointInfo
import java.security.SecureRandom

/**
 * هوية الجهاز الواحدة التي تشاركها كل أسطح إعلان Quick Share.
 *
 * قبل الملف ده كانت الهوية متولّدة ومقروءة في `QuickShareBle` داخل `:app` فقط،
 * وأي سطح إعلان تاني كان لازم يعيد نفس القواعد أو يخترع هوية تانية — وده معناه
 * جهاز واحد بمعرّفين، والطرف التاني ما يقدرش يربط الإعلانين.
 *
 * هنا المصدر الواحد:
 *  - **معرّف الـendpoint**: ٤ حروف/أرقام، بيتولّد مرة ويفضل. نفس المعرّف في
 *    إطار البلوتوث، وفي اسم سجل mDNS، وفي `ConnectionRequestFrame.endpoint_id`.
 *  - **الـmetadata**: ١٦ بايت (salt + مفتاح) بنفس التخطيط اللي mDNS بيعلنه.
 *  - **الاسم**: نفس alias بتاع التطبيق، مقصوص على حد حرف كامل (الطول بالبايت).
 *
 * المفاتيح نفسها اللي `QuickShareBle` بيكتبها في تفضيلات `infinity`
 * (`qsEndpointId` و`qsMetadata`)، فمفيش هجرة ولا فقدان هوية لأي تثبيت موجود:
 * التطبيق يقرا اللي اتولّد قبل كده، وأول سطح إعلان يشتغل على تثبيت جديد هو اللي
 * بيولّدها، والباقي بيقراها.
 *
 * كل النداءات `@Synchronized`: سطحان (mDNS وGATT) بيقروا في نفس اللحظة، ومش
 * مقبول يتولّد معرّفين في نفس الوقت.
 */
public object QuickShareIdentity {
    private const val PREFS_NAME = "infinity"
    private const val KEY_ENDPOINT_ID = "qsEndpointId"
    private const val KEY_METADATA = "qsMetadata"
    private const val KEY_ALIAS = "alias"

    private const val ENDPOINT_ID_LEN = 4
    private const val METADATA_LEN = 16
    private const val MAX_NAME_BYTES = 0xFF
    private const val DEFAULT_NAME = "Infinity"
    private const val HEX_RADIX = 16
    private const val BYTE_MASK = 0xFF
    private const val HEX_PAD = 2

    /** نفس مجموعة الحروف اللي البروتوكول بيستخدمها في معرّف الـendpoint. */
    private const val ALNUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"

    private val random = SecureRandom()

    /**
     * معرّف الـendpoint (٤ بايت ASCII). يتولّد مرة واحدة ويفضل، ومش بيتغيّر
     * لو المستخدم غيّر اسم الجهاز: الاسم بيربط بالإعلان، والمعرّف بيربط الأسطح.
     */
    @Synchronized
    public fun endpointId(context: Context): ByteArray {
        val prefs = prefs(context)
        val stored = prefs.getString(KEY_ENDPOINT_ID, null)
        if (stored != null && stored.length == ENDPOINT_ID_LEN) {
            return stored.toByteArray(Charsets.US_ASCII)
        }
        val id = String(CharArray(ENDPOINT_ID_LEN) { ALNUM[random.nextInt(ALNUM.length)] })
        prefs.edit().putString(KEY_ENDPOINT_ID, id).apply()
        return id.toByteArray(Charsets.US_ASCII)
    }

    /**
     * الـ١٦ بايت (salt + مفتاح) اللي بتظهر في إعلان البلوتوث وفي TXT بتاع mDNS.
     * متخزنة hex (٣٢ حرف) عشان تفضل نص في التفضيلات زي ما كانت.
     */
    @Synchronized
    public fun metadata(context: Context): ByteArray {
        val prefs = prefs(context)
        val stored = prefs.getString(KEY_METADATA, null)
        if (stored != null && stored.length == METADATA_LEN * 2) {
            val parsed = runCatching {
                ByteArray(METADATA_LEN) { index ->
                    stored.substring(index * 2, index * 2 + 2).toInt(HEX_RADIX).toByte()
                }
            }.getOrNull()
            if (parsed != null) return parsed
        }
        val bytes = ByteArray(METADATA_LEN).also { random.nextBytes(it) }
        prefs.edit().putString(KEY_METADATA, hexOf(bytes)).apply()
        return bytes
    }

    /** اسم الجهاز المعلن: alias بتاع التطبيق، أو الاسم الافتراضي لو لسه ما اتحددش. */
    public fun deviceName(context: Context): String =
        prefs(context).getString(KEY_ALIAS, null)?.takeIf { it.isNotBlank() } ?: DEFAULT_NAME

    /**
     * وصف الجهاز بشكله على السلك: ظاهر (مش مخفي) وباسمه، لأنه هو اللي بيتقرا من
     * خانة الإعلان في GATT. الإعلان المختصر على البلوتوث مابيشيلش اسم (٢٧ بايت
     * مالهمش مكان)، فالاسم بيجي من هنا.
     */
    public fun endpointInfo(context: Context): EndpointInfo =
        EndpointInfo(
            version = 1,
            hidden = false,
            deviceType = DeviceType.PHONE,
            reserved = false,
            metadata = metadata(context),
            deviceName = truncateName(deviceName(context)),
        )

    /**
     * القص على حد حرف كامل مش على حد بايت: الطول في الإعلان بالبايت، والقص
     * الأعمى في نص UTF-8 بيكسر آخر حرف ويخلّي الطرف التاني يرمي الوصف كله.
     */
    private fun truncateName(name: String): String {
        if (name.toByteArray(Charsets.UTF_8).size <= MAX_NAME_BYTES) return name
        var end = name.length
        while (end > 0 && name.substring(0, end).toByteArray(Charsets.UTF_8).size > MAX_NAME_BYTES) {
            end--
        }
        return name.substring(0, end)
    }

    private fun hexOf(bytes: ByteArray): String =
        bytes.joinToString(separator = "") { byte ->
            (byte.toInt() and BYTE_MASK).toString(HEX_RADIX).padStart(HEX_PAD, '0')
        }

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
