/*
 * Copyright 2026 Infinity contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package app.infinity.quickshare.p0

import android.content.Context

/**
 * مفتاح تشغيل/إيقاف استقبال Quick Share (تجريبي).
 *
 * المفتاح هو اللي بيقرر، مش الوقت: لما يتفتح بيفضل مفتوح لحد ما المستخدم يقفله.
 * [enabled] و[RECEIVE_WINDOW_MINUTES] فضلوا موجودين للتوافق، بس مفيش حاجة في
 * التطبيق بتقفل الاستقبال على الوقت — القرار في `ShareEngine` عند التطبيق.
 */
public object QuickSharePrefs {
    private const val PREFS_NAME = "quickshare_p0"
    private const val KEY_ENABLED = "receive_enabled"
    private const val KEY_EXPIRES_AT = "receive_expires_at_ms"

    /** مدة تاريخية بقت للمعلومة بس — مفيش إقفال تلقائي بيحصل بعدها. */
    public const val RECEIVE_WINDOW_MINUTES: Long = 15

    public fun enabled(context: Context): Boolean {
        val prefs = prefs(context)
        if (!prefs.getBoolean(KEY_ENABLED, false)) return false
        val expiresAt = prefs.getLong(KEY_EXPIRES_AT, 0L)
        if (expiresAt <= System.currentTimeMillis()) {
            // النافذة خلصت: نقفل المفتاح بهدوء بدل ما نرجّع true.
            disable(prefs)
            return false
        }
        return true
    }

    public fun setEnabled(context: Context, enabled: Boolean) {
        val prefs = prefs(context)
        if (enabled) {
            val expiresAt = System.currentTimeMillis() + RECEIVE_WINDOW_MINUTES * 60_000L
            prefs.edit().putBoolean(KEY_ENABLED, true).putLong(KEY_EXPIRES_AT, expiresAt).apply()
        } else {
            disable(prefs)
        }
    }

    /** الوقت الباقي في النافذة بالمللي ثانية (صفر لو المفتاح مقفول أو خلص). */
    public fun remainingMillis(context: Context): Long {
        if (!enabled(context)) return 0L
        val expiresAt = prefs(context).getLong(KEY_EXPIRES_AT, 0L)
        return (expiresAt - System.currentTimeMillis()).coerceAtLeast(0L)
    }

    /**
     * المفتاح لوحده، من غير أي اعتبار للنافذة الزمنية.
     *
     * النافذة ([enabled]) كانت بتقفل كل حاجة بعد ١٥ دقيقة، والجهاز كان بيختفي
     * من الشبكة والشاشة لسه بتقول «مفتوح». اللي بيقرر دلوقتي هو ShareEngine
     * في التطبيق، والخدمة والـboot provider بيقروا المفتاح ده.
     */
    public fun keyOn(context: Context): Boolean =
        prefs(context).getBoolean(KEY_ENABLED, false)

    /** بيكتب المفتاح من غير ما يفتح نافذة — النافذة بقت مش مستخدمة في القرار. */
    public fun setKeyOn(context: Context, on: Boolean) {
        val prefs = prefs(context)
        if (on) {
            prefs.edit().putBoolean(KEY_ENABLED, true).apply()
        } else {
            disable(prefs)
        }
    }

    private fun disable(prefs: android.content.SharedPreferences) {
        prefs.edit().putBoolean(KEY_ENABLED, false).putLong(KEY_EXPIRES_AT, 0L).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
