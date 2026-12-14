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

    /** المفتاح لوحده. مفيش أي اعتبار للوقت: مفتوح = إحنا بنستقبل. */
    public fun keyOn(context: Context): Boolean {
        val app = appPrefs(context)
        migrateLegacyKey(context, app)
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
        app.edit().putBoolean(KEY_SWITCH, legacy).apply()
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
