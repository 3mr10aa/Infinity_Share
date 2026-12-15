/*
 * Copyright 2026 Infinity contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package app.infinity.quickshare.p0

/**
 * موافقة الاستقبال على Quick Share من **جوه التطبيق** بدل الإشعار.
 *
 * ليه ده موجود: التطبيق ما بيطلبش إذن الإشعارات (قرار Amr)، وعلى أندرويد 13+
 * الإشعارات مقفولة افتراضيًا، فالإشعار عمره ما بيظهر، وكل استقبال كان بيترفض
 * فورًا حتى والتطبيق مفتوح. الشيت اللي جوه الشاشة بيسأل نفس السؤال، وما
 * بيحتاجش أي إذن.
 *
 * الموديول ده مش شايف `:app`، فالتطبيق هو اللي بيحط الدالة ([show]) وبيرجّع
 * `true` لما يعرض الشيت. لو رجّع `false` (التطبيق في الخلفية) الخدمة بترجع
 * للإشعار، ولو الإشعار كمان مش ممكن، بترفض وبتسجّل — زي ما اتطلب.
 */
public object QuickShareConsentUi {

    /** الطلب بشكله للمستخدم: مين بيبعت، وبيبعث إيه، وكود التأكيد. */
    public data class Request(
        val id: String,
        val sender: String,
        val summary: String,
        val pin: String,
    )

    /** يعرض الشيت. `true` = اتعرض، `false` = التطبيق مش في المقدمة. */
    @Volatile
    public var show: ((Request) -> Boolean)? = null

    /** الشيت اتقفل من عندنا (مهلة أو إشعار اتحل): التطبيق يشيله من الشاشة. */
    @Volatile
    public var dismiss: ((String) -> Unit)? = null

    /** المستخدم قبل من الشيت. */
    public fun accept(id: String): Boolean = resolve(id, true)

    /** المستخدم رفض من الشيت. */
    public fun reject(id: String): Boolean = resolve(id, false)

    /**
     * يحل الطلب: بيشيله من السجل ويسلّم القرار للاتصال. `false` معناه الطلب
     * اتحل قبل كده (مهلة، أو الخدمة وقفت، أو زرار الإشعار) — مش خطأ.
     */
    internal fun resolve(id: String, accepted: Boolean): Boolean {
        val connection = QuickShareConsentRegistry.take(id) ?: return false
        connection.submitUserConsent(accepted)
        if (!accepted) QuickShareInboxService.noteRefusal(QuickShareInboxService.REASON_DECLINED)
        return true
    }
}
