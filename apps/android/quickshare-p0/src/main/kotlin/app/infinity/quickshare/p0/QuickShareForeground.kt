/*
 * Copyright 2026 Infinity contributors.
 *
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package app.infinity.quickshare.p0

import android.app.Service

/**
 * جسر إشعار الخدمة: الموديول ده مش شايف `:app`، فالتطبيق بيحط هنا دالة تبني
 * إشعار الخدمة الوحيد (المخفي على أندرويد 13+). لو مش محطوطة — الموديول بيتجرّب
 * لوحده — بنستخدم إشعار صامت محلي على قناة بأقل أهمية.
 */
public object QuickShareForeground {
    @Volatile
    public var provider: ((Service, Int) -> Unit)? = null
}

/** بوّابة الشبكة المحلية: البلوتوث بيعلن بس لما مفيش شبكة محلية (R3). */
public object QuickShareLinkGate {
    @Volatile
    public var hasLocalLink: (() -> Boolean)? = null
}
