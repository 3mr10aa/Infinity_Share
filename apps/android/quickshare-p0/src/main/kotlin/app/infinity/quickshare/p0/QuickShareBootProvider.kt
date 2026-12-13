/*
 * Copyright 2026 Infinity contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package app.infinity.quickshare.p0

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.util.Log

/**
 * مشغّل تلقائي لمستقبل Quick Share عند بدء عملية التطبيق.
 *
 * موجود عشان الفرع P0 يشتغل من غير أي تعديل في `MainActivity` أو
 * `TransferService`: ContentProvider بيتعمل له إنشاء أثناء بدء العملية، فبنستخدمه
 * كخطاف. لو النظام رفض تشغيل foreground service (أندرويد 12+ من الخلفية)
 * بنكتفي بلوج ونكمل.
 */
public class QuickShareBootProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        val appContext = context ?: return false
        if (!QuickSharePrefs.enabled(appContext)) {
            Log.i(TAG, "boot provider: استقبال Quick Share مقفول، مش هنشغل حاجة")
            return true
        }
        Log.i(TAG, "boot provider: تشغيل مستقبل Quick Share")
        QuickShareInboxService.start(appContext)
        return true
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    private companion object {
        private const val TAG = "QuickShareP0"
    }
}
