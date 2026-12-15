package app.continuum.share

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * شيت موافقة Quick Share بيتعرض بس والتطبيق قدام المستخدم، والقرار ده بيتكتب من
 * [ShareEngine.setForeground] ومن دورة حياة الشاشة.
 *
 * الحارس ده موجود لسبب محدد: الكتابة كانت **بعد** شرط خروج بيرجع بدري لما القيمة
 * متساوية (`foreground` بيبدأ `true`)، فالشيت ما كانش بيظهر أبدًا. عشان كده
 * الاختبار بيستدعي `setForeground(true)` **مرتين**: المرة التانية هي بالظبط
 * الحالة اللي كانت بتفشل، ومستقلة عن ترتيب تنفيذ الاختبارات.
 */
class ShareEngineConsentTest {
    @Test
    fun setForegroundTrueMarksTheAppVisibleEvenWhenAlreadyForeground() {
        ShareEngine.setForeground(true)
        QuickShareConsentState.appVisible = false
        ShareEngine.setForeground(true)
        assertTrue(
            "setForeground(true) must mark the app visible even when it was already foreground",
            QuickShareConsentState.appVisible
        )
    }

    @Test
    fun setForegroundFalseMarksTheAppHidden() {
        ShareEngine.setForeground(true)
        ShareEngine.setForeground(false)
        assertFalse(QuickShareConsentState.appVisible)
    }
}
