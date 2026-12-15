/*
 * Copyright 2026 Infinity contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package app.infinity.quickshare.p0

import android.content.Context
import android.content.SharedPreferences

/**
 * مفتاح تشغيل/إيقاف استقبال Quick Share — **مفتاح واحد في المكان كله**.
 *
 * قبل كده كان فيه مفتاحين: `bleQuickShare` في تفضيلات `infinity` (اللي
 * `ShareEngine` و`QuickShareBle` و`QuickShareMdns` بيقروا منه)، و
 * `receive_enabled` في تفضيلات `quickshare_p0` (اللي الخدمة والـboot provider
 * بيقروا منه). زرار «إيقاف» في الإشعار كان بيقفل التاني بس، فالمحرك يفضل فاكر
 * إن الاستقبال مفتوح، يعيد تشغيل الخدمة كل ١.٥ ثانية، والخدمة تلاقي مفتاحها
 * مقفول وتقف — حلقة إعادة تشغيل وإشعار بيتكرر.
 *
 * دلوقتي الحقيقة واحدة: `infinity` / `bleQuickShare`، وهو نفس المفتاح اللي
 * المحرك بيقرا ويكتب منه. كل قارئ في الموديول ده بيمر على [keyOn]، وكل كاتب
 * على [setKeyOn]. مفيش نافذة زمنية ومفيش انتهاء صلاحية: المفتاح بيفضل زي ما
 * المستخدم سيبه، وده اللي بيقفل الاستقبال الوحيد.
 */
public object QuickSharePrefs {
    /** تفضيلات التطبيق — مصدر الحقيقة الوحيد للمفتاح. */
    private const val APP_PREFS_NAME = "infinity"
    private const val KEY_SWITCH = "bleQuickShare"

    /** تفضيلات قديمة: بتتقري مرة واحدة للترقية وبعدها بتتقفل. */
    private const val LEGACY_PREFS_NAME = "quickshare_p0"
    private const val KEY_LEGACY_ENABLED = "receive_enabled"
    private const val KEY_LEGACY_EXPIRES_AT = "receive_expires_at_ms"

    /**
     * أسماء الملفات اللي وصلت عن طريق Quick Share.
     *
     * الملفات بتنزل في نفس مجلد استلام التطبيق (زي النواة)، فالسجل ده هو الطريقة
     * الوحيدة نعرف بيها الملف جه من أنهي بروتوكول. محدود بآخر ١٠٠ اسم.
     */
    private const val KEY_RECEIVED = "qsReceivedNames"

    public fun recordReceived(context: Context, name: String) {
        val app = appPrefs(context)
        val list = (app.getString(KEY_RECEIVED, "") ?: "").split("\n").filter { it.isNotBlank() }
        val next = (listOf(name) + list.filter { it != name }).take(100)
        app.edit().putString(KEY_RECEIVED, next.joinToString("\n")).apply()
    }

    private const val KEY_LAST_ATTEMPT = "qsLastAttempt"

    /** علامة «قفلناه مرة واحدة» عند إزالة Quick Share — بتمنع أي ترقية من رجوعه. */
    private const val KEY_FORCED_OFF = "qsForcedOff_0_4_13"

    /**
     * آخر طلب استقبال وصل فعلًا، وأي فرع اتنفّذ. بيتكتب من الخدمة نفسها — مش
     * من التطبيق — عشان يفضل موجود حتى لو التطبيق كان مقفول أو في الخلفية.
     */
    public fun recordAttempt(context: Context, line: String) {
        appPrefs(context).edit().putString(KEY_LAST_ATTEMPT, line).apply()
    }

    public fun lastAttempt(context: Context): String? =
        appPrefs(context).getString(KEY_LAST_ATTEMPT, null)

    public fun receivedNames(context: Context): Set<String> =
        (appPrefs(context).getString(KEY_RECEIVED, "") ?: "")
            .split("\n").filter { it.isNotBlank() }.toSet()

    /**
     * المفتاح لوحده. مفيش أي اعتبار للوقت: مفتوح = إحنا بنستقبل.
     *
     * **مقفول افتراضيًا.** Quick Share اتشال من التطبيق بأمر Amr، ومفيش واجهة
     * بتفتحه، فمستقبل شغال في الخلفية من غير أي وسيلة لإقفاله حاجة مرفوضة.
     */
    public fun keyOn(context: Context): Boolean {
        val app = appPrefs(context)
        migrateLegacyKey(context, app)
        // إقفال لمرة واحدة لكل نسخة موجودة (تثبيت جديد أو ترقية): أي قيمة «مفتوح»
        // محفوظة من نسخة قديمة بتتحوّل مقفولة مرة واحدة بالعلامة دي. من غيرها،
        // جهاز كان المفتاح مفتوح فيه بيفضل مستقبل بعد الترقية. بعد أول قراءة
        // القيمة المحفوظة هي الحقيقة، والعلامة بتمنع التكرار.
        if (!app.contains(KEY_FORCED_OFF)) {
            app.edit()
                .putBoolean(KEY_SWITCH, false)
                .putBoolean(KEY_FORCED_OFF, true)
                .apply()
            clearLegacy(context)
            return false
        }
        return app.getBoolean(KEY_SWITCH, false)
    }

    public fun setKeyOn(context: Context, on: Boolean) {
        appPrefs(context).edit().putBoolean(KEY_SWITCH, on).apply()
        if (!on) clearLegacy(context)
    }

    /** اسم قديم لنفس الحاجة — بيوصل لنفس المفتاح الواحد. */
    public fun setEnabled(context: Context, enabled: Boolean) {
        setKeyOn(context, enabled)
    }

    /**
     * ترقية مرة واحدة: لو المفتاح الجديد ما اتكتبش قبل كده والمفتاح القديم كان
     * مفتوح، بننقل اختيار المستخدم بدل ما نسيبه يضيع في صمت. لو الجديد اتكتب
     * (حتى لو false) مفيش أي تدخّل — الجديد هو الحقيقة.
     */
    private fun migrateLegacyKey(context: Context, app: SharedPreferences) {
        if (app.contains(KEY_SWITCH)) return
        val legacy = legacyPrefs(context).getBoolean(KEY_LEGACY_ENABLED, false)
        // بنكتب القيمة اللي اتقررت مرة واحدة — حتى لو false. الكتابة نفسها هي اللي
        // بتخلّي الترقية تخلص: بعدها `contains` بيرجع true والمفتاح القديم ما
        // بيتقراش تاني، مهما كان اللي فيه. من غير الكتابة دي كان كل نداء قراءة
        // بيعيد الترقية من الأول.
        // الترقية ما بترجّعش Quick Share للشغل: بتتنقل مرة واحدة **مقفولة**،
        // حتى لو المفتاح القديم كان مفتوح. الأمر بإزالة Quick Share أحدث من
        // أي اختيار قديم، ومفيش واجهة تفتحه تاني.
        app.edit().putBoolean(KEY_SWITCH, false).apply()
        clearLegacy(context)
    }

    /** مسح المفتاح القديم ونافذته — النافذة دي بقت ميتة ومش بتقرر حاجة. */
    private fun clearLegacy(context: Context) {
        runCatching {
            legacyPrefs(context).edit()
                .putBoolean(KEY_LEGACY_ENABLED, false)
                .putLong(KEY_LEGACY_EXPIRES_AT, 0L)
                .apply()
        }
    }

    private fun appPrefs(context: Context): SharedPreferences =
        context.getSharedPreferences(APP_PREFS_NAME, Context.MODE_PRIVATE)

    private fun legacyPrefs(context: Context): SharedPreferences =
        context.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
}
