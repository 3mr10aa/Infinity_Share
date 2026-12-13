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
 * قراءة إعدادات Infinity الموجودة (alias + inbox) من غير أي تعديل في كودها.
 *
 * نفس القواعد اللي في `Prefs`/`NodeHolder` بتاع :app: مفتاح `inbox` في
 * SharedPreferences اسمه `infinity`، ولو مش متسجل بنستخدم
 * `getExternalFilesDir(DIRECTORY_DOWNLOADS)/inbox` وإلا `filesDir/inbox`.
 */
public object InfinityInbox {
    private const val PREFS_NAME = "infinity"
    private const val KEY_INBOX = "inbox"
    private const val KEY_ALIAS = "alias"

    /** أقصى طول لاسم الجهاز بالبايت عشان stock Quick Share ما يرفضهوش. */
    private const val MAX_DEVICE_NAME_BYTES = 19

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

    public fun deviceName(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_ALIAS, null)?.takeIf { it.isNotBlank() } ?: "Infinity"
        return clampUtf8(raw, MAX_DEVICE_NAME_BYTES)
    }

    /** قص آمن لحدود البايتات من غير ما نكسر حرف عربي في النص. */
    private fun clampUtf8(value: String, maxBytes: Int): String {
        if (value.toByteArray(Charsets.UTF_8).size <= maxBytes) return value
        var end = value.length
        while (end > 0 && value.substring(0, end).toByteArray(Charsets.UTF_8).size > maxBytes) {
            end -= 1
        }
        return value.substring(0, end)
    }
}
