package app.continuum.share

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import uniffi.continuum_share_ffi.NodeHandle

/* استقبال الويب (WebDrop): الحالة **مش مربوطة بأي تبويب**.
   السيرفر نفسه عايش جوه النود بمؤقّت ١٥ دقيقة، والكائن ده بيخلي الواجهة كلها
   (أي تبويب) تقرا نفس الحالة، وبيحفظ وقت الانتهاء في التفضيلات عشان لو العملية
   اتقتلت الجلسة تكمّل لوحدها لما التطبيق يرجع — طالما المؤقّت ما خلصش. */
object WebDropState {

    var info by mutableStateOf<JSONObject?>(null)
        private set

    private fun expiryOf(o: JSONObject?): Long {
        if (o == null) return 0L
        val a = o.optLong("expires_at_unix")
        return if (a > 0) a else o.optLong("expiresAtUnix")
    }

    /** بيقرا الحالة من النود ويحدّث الواجهة + وقت الانتهاء المحفوظ. */
    suspend fun refresh(ctx: Context, node: NodeHandle) {
        val st = withContext(Dispatchers.IO) { node.webdropStatusJson() }
        val o = if (st.isBlank() || st == "null") null
        else runCatching { JSONObject(st) }.getOrNull()
        info = o
        val exp = expiryOf(o)
        if (exp > 0) Prefs.setWebdropExpiresAt(ctx, exp)
    }

    /** تشغيل جلسة جديدة. */
    suspend fun start(ctx: Context, node: NodeHandle, ttlSecs: ULong) {
        val raw = withContext(Dispatchers.IO) { node.webdropStart(ttlSecs) }
        val o = runCatching { JSONObject(raw) }.getOrNull()
        info = o
        Prefs.setWebdropExpiresAt(ctx, expiryOf(o))
    }

    /** إيقاف يدوي: الجلسة والوقت المحفوظ بيتشالوا. */
    suspend fun stop(ctx: Context, node: NodeHandle) {
        withContext(Dispatchers.IO) { node.webdropStop() }
        info = null
        Prefs.setWebdropExpiresAt(ctx, 0L)
    }

    /**
     * استكمال بعد موت العملية: لو فيه وقت انتهاء محفوظ ولسه ما خلصش،
     * نعيد تشغيل الجلسة بالمتبقي بس. لو خلص، نمسحه.
     */
    suspend fun resumeIfNeeded(ctx: Context, node: NodeHandle) {
        if (info != null) return
        val exp = Prefs.webdropExpiresAt(ctx)
        if (exp <= 0L) return
        val now = System.currentTimeMillis() / 1000L
        if (exp <= now) { Prefs.setWebdropExpiresAt(ctx, 0L); return }
        runCatching { start(ctx, node, (exp - now).toULong()) }
    }
}
