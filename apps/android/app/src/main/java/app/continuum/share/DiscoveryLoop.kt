package app.continuum.share

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * بحث تلقائي عن الأجهزة طول ما التطبيق في المقدمة.
 *
 * النواة بتعلن عن نفسها مرة واحدة وقت التشغيل، فلو الجهاز التاني فتح بعدها مفيش
 * حاجة بتعيد الإعلان، والقائمة بتفضل فاضية لحد ما المستخدم يدوس «تحديث».
 * هنا بنعمل نبضة كل ١٠ ثواني وفحص كامل كل دقيقة. في الخلفية مفيش أي حاجة بتشتغل.
 */
object DiscoveryLoop {
    private const val PULSE_MS = 10_000L
    private const val FULL_EVERY_MS = 60_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null

    /** آخر خطأ من البحث — بيتعرض تحت قائمة الأجهزة بدل ما يضيع في صمت. */
    var lastError by mutableStateOf("")
        private set

    fun start() {
        if (job?.isActive == true) return
        job = scope.launch {
            lastError = ""
            pass(2500L)
            var sinceFull = 0L
            while (isActive) {
                delay(PULSE_MS)
                sinceFull += PULSE_MS
                if (sinceFull >= FULL_EVERY_MS) {
                    sinceFull = 0L
                    pass(2500L)
                } else {
                    pass(700L)
                }
            }
        }
    }

    fun stop() {
        job?.cancel()
        job = null
    }

    private suspend fun pass(waitMs: Long) {
        val node = NodeHolder.handle ?: return
        runCatching {
            val json = withContext(Dispatchers.IO) { node.refreshJson(waitMs.toULong()) }
            lastError = JSONObject(json).optString("error")
        }.onFailure { lastError = it.message ?: it.toString() }
    }
}
