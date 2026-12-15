package app.continuum.share

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.infinity.quickshare.p0.QuickShareConsentUi

/**
 * موافقة استقبال Quick Share **جوه التطبيق**.
 *
 * قبل كده كان فيه طريق واحد للموافقة: إشعار. والتطبيق (بقرار Amr) ما بيطلبش
 * إذن الإشعارات أبدًا، فالإشعار عمره ما بيظهر على أندرويد 13+، وكل استقبال كان
 * بيترفض فورًا — حتى والتطبيق مفتوح قدام المستخدم.
 *
 * دلوقتي: التطبيق في المقدمة ← شيت جوه الشاشة فيه مين بيبعت، وبيبعث إيه، وكود
 * التأكيد، وزرارين. التطبيق في الخلفية ومفيش إشعار ممكن يوصل ← رفض، وبيتسجّل
 * في سجل التحويلات زي ما اتطلب بالحرف. الإذن نفسه ما بيتطلبش ولا مرة.
 */
object QuickShareConsentState {
    /** التطبيق قدام المستخدم دلوقتي؟ بيتظبط من دورة حياة الشاشة. */
    @Volatile
    var appVisible: Boolean = false

    var pending by mutableStateOf<QuickShareConsentUi.Request?>(null)
        private set

    /**
     * الطلب بييجي من كوروتين الخدمة على IO، وحالة Compose بتتكتب من الـmain.
     * النداء بيرجّع `true` على طول (الشيت اتعرض)، والكتابة نفسها بتتصفّ على
     * الـmain thread عشان ما تفشلش من بره.
     */
    private val main = android.os.Handler(android.os.Looper.getMainLooper())

    /** بتتنادى من طبقة الاستقبال. false = مفيش شاشة، كمّل على الإشعار. */
    fun offer(request: QuickShareConsentUi.Request): Boolean {
        if (!appVisible) return false
        main.post { pending = request }
        return true
    }

    fun clear(id: String) {
        main.post { if (pending?.id == id) pending = null }
    }

    fun accept() {
        val request = pending ?: return
        pending = null
        QuickShareConsentUi.accept(request.id)
    }

    fun decline() {
        val request = pending ?: return
        pending = null
        QuickShareConsentUi.reject(request.id)
    }
}

/** الشيت نفسه. بيتعرض من تاب الإرسال وتاب الأجهزة — نفس النافذة في المكانين. */
@Composable
fun QuickShareConsentSheet(g: Glass, lang: String) {
    val request = QuickShareConsentState.pending ?: return
    fun t(k: String) = Strings.t(lang, k)
    AlertDialog(
        onDismissRequest = { QuickShareConsentState.decline() },
        title = { Text(t("qsAskTitle")) },
        text = {
            Column {
                Text(request.sender, fontSize = 15.sp)
                Spacer(Modifier.height(6.dp))
                Text(request.summary, color = g.mute, fontSize = 13.sp)
                Spacer(Modifier.height(6.dp))
                Text(t("qsAskPin") + " " + request.pin, color = g.teal, fontSize = 13.sp)
            }
        },
        confirmButton = {
            Button(onClick = { QuickShareConsentState.accept() }) { Text(t("qsAskAccept")) }
        },
        dismissButton = {
            TextButton(onClick = { QuickShareConsentState.decline() }) { Text(t("qsAskDecline")) }
        },
    )
}
