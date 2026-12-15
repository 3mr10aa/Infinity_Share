package app.continuum.share

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * عقد دورة حياة خدمة الاستقبال: بيفضل شغال بعد ما التاسك يتشال من الريكوتس،
 * والنظام بيرجّعه لو قتل العملية.
 *
 * ده اختبار نصي على المانيفست والمصدر عن قصد: الحاجتين دول مش سلوك ممكن نختبره
 * على JVM، وأي تراجع فيهما (زي `stopWithTask="true"` أو `START_NOT_STICKY`)
 * معناه إن الاستقبال بيقف والتطبيق مقفول — وده كان عيب حقيقي في 0.4.12.
 */
class ServiceLifecycleContractTest {
    private fun moduleFile(vararg candidates: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (relative in candidates) {
                val f = File(dir, relative)
                if (f.exists()) return f
            }
            dir = dir.parentFile
        }
        throw AssertionError("not found: ${candidates.joinToString()}")
    }

    @Test
    fun transferServiceKeepsRunningAfterTaskRemoval() {
        val manifest = moduleFile(
            "src/main/AndroidManifest.xml",
            "apps/android/app/src/main/AndroidManifest.xml"
        ).readText()
        val service = manifest
            .substringAfter("android:name=\".TransferService\"")
            .substringBefore("/>")
        assertTrue(
            "TransferService must set android:stopWithTask=\"false\", got: $service",
            service.contains("android:stopWithTask=\"false\"")
        )
    }

    @Test
    fun transferServiceIsRestartedAndSurvivesOnTaskRemoved() {
        val source = moduleFile(
            "src/main/java/app/continuum/share/TransferService.kt",
            "apps/android/app/src/main/java/app/continuum/share/TransferService.kt"
        ).readText()
        assertTrue("onStartCommand must return START_STICKY", source.contains("START_STICKY"))
        assertTrue("onTaskRemoved must be overridden", source.contains("override fun onTaskRemoved"))
    }
}
