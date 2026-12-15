package app.continuum.share

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * سجل التحويلات: بيتحفظ على الجهاز، الأحدث فوق، محدود بـ٥٠ صف، وكل صف
 * بيتمسح لوحده لما المستخدم يمسحه.
 *
 * الاسم المعروض هو اللي المستخدم شافه وقت الإرسال، مش معرّف الملف المؤقت:
 * ملفات التجيهز بتتسمى `<millis>_<الاسم الأصلي>`، فبنشيل البادئة الرقمية.
 */
object TransferLog {
    private const val KEY = "transferLog"
    private const val MAX = 50

    data class Entry(
        val id: Long,
        val name: String,
        val size: Long,
        val sent: Boolean,
        val ok: Boolean,
        val at: Long,
        /** سبب الفشل بالعربي زي ما اتقال على الشاشة. فاضي = مفيش فشل. */
        val why: String = "",
    )

    /** الحالة اللي الواجهة بتقراها — بتتحدّث فورًا مع أي إضافة أو مسح. */
    var entries by mutableStateOf<List<Entry>>(emptyList())
        private set

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("infinity", Context.MODE_PRIVATE)

    fun load(ctx: Context) {
        val raw = prefs(ctx).getString(KEY, "") ?: ""
        entries = decode(raw)
    }

    /** إضافة صف (بترجع بعد تحديث الحالة والحفظ). */
    fun add(
        ctx: Context,
        name: String,
        size: Long,
        sent: Boolean,
        ok: Boolean,
        why: String = "",
    ) {
        val entry = Entry(
            id = System.currentTimeMillis() * 1000 + (entries.size % 1000),
            name = prettyName(name),
            size = size,
            sent = sent,
            ok = ok,
            at = System.currentTimeMillis(),
            why = if (ok) "" else why,
        )
        entries = (listOf(entry) + entries).take(MAX)
        save(ctx)
    }

    fun remove(ctx: Context, id: Long) {
        entries = entries.filterNot { it.id == id }
        save(ctx)
    }

    /**
     * بيضيف الملفات اللي وصلت حديثًا (آخر ١٠ دقايق) من مجلد الاستلام، من غير
     * ما يكرر حاجة موجودة. بيتنادى مع تحديث قايمة الملفات.
     */
    fun syncInbox(ctx: Context, dir: File) {
        val fresh = runCatching {
            // الملفات المخفية = .part لسه بيتكتب. ما تظهرش في السجل كإنها وصلت.
            dir.listFiles()?.filter {
                it.isFile && !it.name.startsWith(".") &&
                    it.lastModified() > System.currentTimeMillis() - 600_000
            }
                ?: emptyList()
        }.getOrDefault(emptyList())
        if (fresh.isEmpty()) return
        val known = entries.map { it.name to it.size }.toSet()
        val added = fresh
            .filter { (prettyName(it.name) to it.length()) !in known }
            .sortedBy { it.lastModified() }
            .map {
                Entry(
                    id = it.lastModified() * 1000 + (it.name.hashCode() and 0x3ff),
                    name = prettyName(it.name),
                    size = it.length(),
                    sent = false,
                    ok = true,
                    at = it.lastModified(),
                    why = "",
                )
            }
        if (added.isEmpty()) return
        entries = (added.reversed() + entries).take(MAX)
        save(ctx)
    }

    /** `<millis>_<الاسم>` ← `<الاسم>` (بس لو البادئة أرقام فعلًا). */
    fun prettyName(name: String): String =
        name.replaceFirst(Regex("^\\d{10,}_"), "").ifEmpty { name }

    private fun save(ctx: Context) {
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(
                JSONObject()
                    .put("id", e.id)
                    .put("name", e.name)
                    .put("size", e.size)
                    .put("sent", e.sent)
                    .put("ok", e.ok)
                    .put("at", e.at)
                    .put("why", e.why)
            )
        }
        prefs(ctx).edit().putString(KEY, arr.toString()).apply()
    }

    private fun decode(raw: String): List<Entry> {
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                Entry(
                    id = o.optLong("id"),
                    name = o.optString("name"),
                    size = o.optLong("size"),
                    sent = o.optBoolean("sent"),
                    ok = o.optBoolean("ok", true),
                    at = o.optLong("at"),
                    why = o.optString("why", ""),
                )
            }
        }.getOrDefault(emptyList())
    }
}

/** صف واحد في السجل: الاسم، الحجم والوقت، الاتجاه والحالة، وزر مسح. */
@Composable
fun TransferLogRow(
    g: Glass,
    lang: String,
    e: TransferLog.Entry,
    onDelete: () -> Unit,
) {
    fun t(k: String) = Strings.t(lang, k)
    Row(
        Modifier.fillMaxWidth().padding(vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(26.dp).clip(CircleShape)
                .background(if (e.ok) g.ok.copy(alpha = 0.16f) else g.rose.copy(alpha = 0.16f)),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                if (e.sent) "↑" else "↓",
                color = if (e.ok) g.ok else g.rose,
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
            )
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                e.name,
                color = g.ink,
                fontSize = 13.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                t(if (e.sent) "sentDir" else "recvDir") + " · " +
                    // الحجم والوقت معزولين: الأرقام ما بتبدّلش ترتيبها جوه سطر عربي
                    ltrRun(fmtSize(e.size, lang) + " · " + fmtStamp(e.at, lang, "dd/MM HH:mm")) +
                    (if (e.ok) "" else " · " + t("failed")),
                color = g.mute,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // السبب: مفيش «فشل» من غير تفسير. السطر ده كان ناقص تمامًا.
            if (!e.ok && e.why.isNotBlank()) {
                Text(
                    e.why,
                    color = g.rose.copy(alpha = 0.85f),
                    fontSize = 11.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Box(
            Modifier.size(34.dp).clip(CircleShape).clickable { onDelete() },
            contentAlignment = Alignment.Center,
        ) {
            Text("✕", color = g.mute, fontSize = 13.sp)
        }
    }
}

/** جسم السجل جوه كارت التحويلات: الأحدث فوق، ومفيش صفوف = مفيش حاجة تتضاف. */
@Composable
fun TransferLogSection(
    g: Glass,
    lang: String,
    entries: List<TransferLog.Entry>,
    onDelete: (Long) -> Unit,
) {
    if (entries.isEmpty()) return
    Spacer(Modifier.height(10.dp))
    Text(
        Strings.t(lang, "history").uppercase(),
        color = g.mute,
        fontSize = 11.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.4.sp,
    )
    Spacer(Modifier.height(2.dp))
    entries.forEach { e ->
        TransferLogRow(g, lang, e) { onDelete(e.id) }
    }
}
