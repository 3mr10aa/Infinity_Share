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
 * مقفول افتراضيًا. الخدمة مش بتشتغل غير لما المفتاح يبقى مفتوح، والمفتاح
 * بيتقفل من إعدادات Infinity أو من زرار «إيقاف» في الإشعار.
 */
public object QuickSharePrefs {
    private const val PREFS_NAME = "quickshare_p0"
    private const val KEY_ENABLED = "receive_enabled"

    public fun enabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ENABLED, false)

    public fun setEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
}
