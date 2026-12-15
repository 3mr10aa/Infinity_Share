/*
 * Copyright 2026 Infinity contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package app.infinity.quickshare.p0

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/** أزرار «قبول» و«رفض» في إشعار الموافقة. */
public class QuickShareConsentReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val accepted =
            when (action) {
                ACTION_ACCEPT -> true
                ACTION_REJECT -> false
                else -> return
            }
        val requestId = intent.getStringExtra(EXTRA_REQUEST_ID) ?: return
        val connection = QuickShareConsentRegistry.take(requestId) ?: return
        Log.i(TAG, if (accepted) "المستخدم قبل الاستقبال" else "المستخدم رفض الاستقبال")
        connection.submitUserConsent(accepted)
        if (!accepted) QuickShareInboxService.noteRefusal(QuickShareInboxService.REASON_DECLINED)
        runCatching { QuickShareConsentUi.dismiss?.invoke(requestId) }
        QuickShareConsentNotifier.cancel(context)
    }

    public companion object {
        public const val ACTION_ACCEPT: String = "app.infinity.quickshare.p0.CONSENT_ACCEPT"
        public const val ACTION_REJECT: String = "app.infinity.quickshare.p0.CONSENT_REJECT"
        public const val EXTRA_REQUEST_ID: String = "request_id"
        private const val TAG = "QuickShareP0"
    }
}
