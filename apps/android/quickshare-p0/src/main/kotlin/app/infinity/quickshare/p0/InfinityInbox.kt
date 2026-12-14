/*
 * Copyright 2026 Infinity contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package app.infinity.quickshare.p0

import android.content.Context
import android.os.Environment
import java.io.File

/**
 * قراءة إعدادات Infinity الموجودة (inbox) من غير أي تعديل في كودها.
 *
 * نفس القواعد اللي في `Prefs`/`NodeHolder` بتاع :app: مفتاح `inbox` في
 * SharedPreferences اسمه `infinity`، ولو مش متسجل بنستخدم
 * `getExternalFilesDir(DIRECTORY_DOWNLOADS)/inbox` وإلا `filesDir/inbox`.
 */
public object InfinityInbox {
    private const val PREFS_NAME = "infinity"
    private const val KEY_INBOX = "inbox"

    public fun dir(context: Context): File {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val configured = prefs.getString(KEY_INBOX, null)
        val base =
            if (!configured.isNullOrBlank()) {
                File(configured)
            } else {
                val external = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                File(external ?: context.filesDir, "inbox")
            }
        base.mkdirs()
        return base
    }
}
