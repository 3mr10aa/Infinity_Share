package app.continuum.share

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.io.File

/**
 * حالة تنزيل التحديث — **برّه أي composition**.
 *
 * قبل كده التنزيل كان جوه `SettingsScreen` على `rememberCoroutineScope`، فأي قفل
 * للشاشة (تقليب تاب، خروج من التطبيق، إعادة إنشاء الشاشة) كان بيلغي الكوروتين
 * والتنزيل يقطع في نصه. دلوقتي التنزيل شغال في [UpdateService]، والحالة هنا في
 * object على مستوى العملية: أي شاشة تقراها، والتنزيل مكمل سواء الشاشة موجودة أو لا.
 */
object UpdateState {
    enum class Phase { IDLE, DOWNLOADING, READY, FAILED }

    var phase by mutableStateOf(Phase.IDLE)
        private set

    var pct by mutableStateOf<Int?>(null)
        private set

    var doneBytes by mutableStateOf(0L)
        private set

    var totalBytes by mutableStateOf(0L)
        private set

    /** نص جاهز للعرض — من السترينجات الموجودة، مفيش نص جديد. */
    var message by mutableStateOf("")
        private set

    var file by mutableStateOf<File?>(null)
        private set

    /** التنزيل خلص والملف جاهز للتثبيت، والواجهة لسه ما استهلكتش الطلب. */
    var installPending by mutableStateOf(false)

    val running: Boolean get() = phase == Phase.DOWNLOADING

    fun begin() {
        phase = Phase.DOWNLOADING
        pct = null
        doneBytes = 0L
        totalBytes = 0L
        message = ""
        file = null
        installPending = false
    }

    fun progress(done: Long, total: Long) {
        doneBytes = done
        totalBytes = total
        pct = if (total > 0) ((done * 100) / total).toInt() else null
    }

    fun ready(apk: File) {
        phase = Phase.READY
        pct = 100
        file = apk
        message = ""
        installPending = true
    }

    fun failed(why: String) {
        phase = Phase.FAILED
        pct = null
        message = why
        file = null
        installPending = false
    }

    fun clear() {
        phase = Phase.IDLE
        pct = null
        doneBytes = 0L
        totalBytes = 0L
        message = ""
        file = null
        installPending = false
    }
}
