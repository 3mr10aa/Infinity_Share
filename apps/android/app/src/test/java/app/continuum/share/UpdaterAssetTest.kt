package app.continuum.share

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * اختيار ملف التحديث: الترتيب على معمارية الجهاز، مش على أول ملف في الريبو.
 *
 * الدالة [Updater.assetRank] بتاخد قايمة المعماريات كوسيط عشان تتختبر من غير جهاز.
 */
class UpdaterAssetTest {

    private val arm = listOf("arm64-v8a", "armeabi-v7a", "armeabi")

    @Test
    fun preferredAbiBeatsUniversal() {
        val exact = Updater.assetRank("Infinity-0.4.5-arm64-v8a.apk", arm)!!
        val universal = Updater.assetRank("Infinity-0.4.5.apk", arm)!!
        assertEquals(0, exact)
        assertTrue("الشامل لازم يبقى آخر الاختيارات", exact < universal)
        assertEquals(arm.size, universal)
    }

    @Test
    fun nameVariantsOfTheSameAbi() {
        assertEquals(0, Updater.assetRank("app-arm64.apk", arm))
        assertEquals(0, Updater.assetRank("app-aarch64.apk", arm))
        assertEquals(1, Updater.assetRank("app-armv7.apk", arm))
        assertEquals(1, Updater.assetRank("app-armeabi-v7a.apk", arm))
    }

    @Test
    fun foreignAbiIsRejectedNotDowngraded() {
        // ملف x86 على جهاز arm ما ينفعش يبقى «اختيار أسوأ»، لازم يترفض خالص
        assertNull(Updater.assetRank("app-x86_64.apk", arm))
        assertNull(Updater.assetRank("app-x86.apk", arm))
        val x86Device = listOf("x86_64", "x86")
        assertNull(Updater.assetRank("app-arm64-v8a.apk", x86Device))
        assertEquals(0, Updater.assetRank("app-x86_64.apk", x86Device))
        // x86 على جهاز 64 بت: معمارية تانية مدعومة، مش ملف أجنبي
        assertEquals(1, Updater.assetRank("app-x86.apk", x86Device))
    }

    @Test
    fun universalOnlyWhenNoAbiMarker() {
        assertEquals(arm.size, Updater.assetRank("Infinity Share.apk", arm))
        assertEquals(arm.size, Updater.assetRank("app-universal.apk", arm))
    }
}
