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

/** زرار «إيقاف» اللي جوه إشعار مستقبل Quick Share: يقفل المفتاح ويوقف الخدمة. */
public class QuickShareStopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_STOP) return
        Log.i(TAG, "إيقاف استقبال Quick Share من الإشعار")
        QuickSharePrefs.setEnabled(context, false)
        QuickShareInboxService.stop(context)
    }

    public companion object {
        public const val ACTION_STOP: String = "app.infinity.quickshare.p0.STOP"
        private const val TAG = "QuickShareP0"
    }
}
